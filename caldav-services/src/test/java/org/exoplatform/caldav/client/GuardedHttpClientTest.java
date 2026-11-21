/*
 * Copyright (C) 2026 eXo Platform SAS.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.exoplatform.caldav.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.meeds.commons.http.HostResolver;
import io.meeds.commons.http.RefusedAddressException;

/**
 * The address a connection dials is judged when the connection is opened: a
 * name that answers an internal address never yields a socket, whatever the
 * verb, and the server behind it sees nothing.
 */
class GuardedHttpClientTest {

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

  private HttpServer            server;

  private AtomicInteger         requests;

  private List<String>          received;

  private GuardedHttpClient     client;

  /**
   * A loopback server counting the requests that reach it.
   *
   * @throws Exception never
   */
  @BeforeEach
  void setUp() throws Exception {
    requests = new AtomicInteger();
    received = new CopyOnWriteArrayList<>();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/dav/", exchange -> {
      requests.incrementAndGet();
      received.add(exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("Depth") + " "
          + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      byte[] body = "answer".getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("X-Test", "yes");
      exchange.sendResponseHeaders(207, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.createContext("/moved/", exchange -> {
      requests.incrementAndGet();
      exchange.getResponseHeaders().add("Location", "http://169.254.0.1/dav/");
      exchange.sendResponseHeaders(302, -1);
      exchange.close();
    });
    server.start();
  }

  /**
   * Stops the server and the client.
   */
  @AfterEach
  void tearDown() {
    server.stop(0);
    if (client != null) {
      client.close();
    }
  }

  /**
   * A name that resolves to loopback is refused when the connection opens, for
   * the verbs a CalDAV conversation uses, and nothing reaches the server.
   */
  @Test
  void aNameResolvingToLoopbackIsRefusedAtConnection() {
    client = guarded(false, Set.of(), name -> addresses(127, 0, 0, 1));
    for (String method : List.of("PROPFIND", "REPORT", "PUT", "DELETE", "OPTIONS")) {
      HttpRequest request = request(method, "http://example.org:" + port() + "/dav/");
      IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.ofInputStream()), method);
      assertInstanceOf(RefusedAddressException.class, root(refused), method);
    }
    assertEquals(0, requests.get(), "no connection was opened");
  }

  /**
   * A name that resolves to a link-local address is refused the same way.
   */
  @Test
  void aNameResolvingToALinkLocalAddressIsRefusedAtConnection() {
    client = guarded(false, Set.of(), name -> addresses(169, 254, 0, 1));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertInstanceOf(RefusedAddressException.class, root(refused));
  }

  /**
   * A name answering a public and an internal address is refused: the
   * connection could be made to either.
   */
  @Test
  void aNameAnsweringAnInternalAddressAmongOthersIsRefused() {
    client = guarded(false, Set.of(), name -> new InetAddress[] { addresses(93, 184, 216, 34)[0], addresses(127, 0, 0, 1)[0] });
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertEquals(0, requests.get());
  }

  /**
   * An address written as a literal is judged like a resolved one.
   */
  @Test
  void anInternalLiteralAddressIsRefusedAtConnection() {
    client = guarded(false, Set.of(), InetAddress::getAllByName);
    HttpRequest request = request("PROPFIND", "http://127.0.0.1:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertInstanceOf(RefusedAddressException.class, root(refused));
    assertEquals(0, requests.get());
  }

  /**
   * Each connection is judged by a lookup of its own: two sends, two lookups.
   */
  @Test
  void everyConnectionIsJudgedAgain() {
    AtomicInteger lookups = new AtomicInteger();
    client = guarded(false, Set.of(), name -> {
      lookups.incrementAndGet();
      return addresses(127, 0, 0, 1);
    });
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertEquals(2, lookups.get());
  }

  /**
   * With private addresses allowed by the deployment, the same name is dialled
   * and the exchange carries the method, the headers and the body, and brings
   * back the status, the headers and the body.
   *
   * @throws Exception never
   */
  @Test
  void aHostTheDeploymentAllowsIsDialled() throws Exception {
    client = guarded(true, Set.of(), name -> addresses(127, 0, 0, 1));
    HttpRequest request = HttpRequest.newBuilder(URI.create("http://example.org:" + port() + "/dav/"))
                                     .method("PROPFIND", BodyPublishers.ofString("<propfind/>"))
                                     .header("Depth", "1")
                                     .timeout(Duration.ofSeconds(5))
                                     .build();
    HttpResponse<InputStream> response = client.send(request, BodyHandlers.ofInputStream());
    try (InputStream body = response.body()) {
      assertEquals(207, response.statusCode());
      assertEquals("yes", response.headers().firstValue("x-test").orElse(null));
      assertEquals("answer", new String(body.readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals(List.of("PROPFIND 1 <propfind/>"), received);
    assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
  }

  /**
   * A host the administrator listed is dialled without the guard, the way the
   * declaration check lets it through.
   *
   * @throws Exception never
   */
  @Test
  void aListedHostIsDialled() throws Exception {
    client = guarded(false, Set.of("example.org"), name -> addresses(127, 0, 0, 1));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
    assertEquals(1, requests.get());
  }

  /**
   * A redirect is returned to the caller and never followed, so the address it
   * names is never dialled.
   *
   * @throws Exception never
   */
  @Test
  void aRedirectIsNotFollowed() throws Exception {
    client = guarded(true, Set.of(), name -> addresses(127, 0, 0, 1));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/moved/");
    HttpResponse<Void> response = client.send(request, BodyHandlers.discarding());
    assertEquals(302, response.statusCode());
    assertEquals(1, requests.get());
  }

  private GuardedHttpClient guarded(boolean allowPrivate, Set<String> exempt, HostResolver resolver) {
    return new GuardedHttpClient(CONNECT_TIMEOUT, allowPrivate, exempt, resolver);
  }

  private int port() {
    return server.getAddress().getPort();
  }

  private static InetAddress[] addresses(int... octets) throws java.net.UnknownHostException {
    byte[] bytes = new byte[octets.length];
    for (int i = 0; i < octets.length; i++) {
      bytes[i] = (byte) octets[i];
    }
    return new InetAddress[] { InetAddress.getByAddress(bytes) };
  }

  private static HttpRequest request(String method, String url) {
    return HttpRequest.newBuilder(URI.create(url))
                      .method(method, BodyPublishers.ofString("<body/>"))
                      .header("Depth", "0")
                      .timeout(Duration.ofSeconds(5))
                      .build();
  }

  private static Throwable root(Throwable throwable) {
    Throwable current = throwable;
    while (current.getCause() != null && !(current instanceof RefusedAddressException)) {
      current = current.getCause();
    }
    return current;
  }

}
