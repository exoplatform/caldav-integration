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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpTimeoutException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.exoplatform.caldav.service.CaldavRelayService;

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

  private ExecutorService       handlers;

  private AtomicInteger         requests;

  private List<String>          received;

  private GuardedHttpClient     client;

  private final Map<String, String> properties = new HashMap<>();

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
    handlers = Executors.newCachedThreadPool();
    server.setExecutor(handlers);
    server.start();
  }

  /**
   * Stops the server and the client, then restores the system properties a
   * test set.
   */
  @AfterEach
  void tearDown() {
    server.stop(0);
    handlers.shutdownNow();
    if (client != null) {
      client.close();
    }
    restoreProperties();
  }

  private void restoreProperties() {
    properties.forEach((key, value) -> {
      if (value == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, value);
      }
    });
    properties.clear();
  }

  /**
   * A name that resolves to loopback is refused when the connection opens, for
   * the verbs a CalDAV conversation uses, and nothing reaches the server.
   */
  @Test
  void aNameResolvingToLoopbackIsRefusedAtConnection() {
    client = guarded(false, Set.of(), name -> addresses(127, 0, 0, 1));
    for (String method : CaldavRelayService.ALLOWED_METHODS) {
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
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertInstanceOf(RefusedAddressException.class, root(refused));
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

  /**
   * The ranges the guard refuses beyond loopback, link-local and RFC 1918 are
   * refused at connection too.
   */
  @Test
  void theRangesBeyondTheCommonOnesAreRefusedAtConnection() throws Exception {
    List<String> literals = List.of("192.0.0.1", "198.18.0.1", "240.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::");
    for (String literal : literals) {
      InetAddress address = InetAddress.getByName(literal);
      client = guarded(false, Set.of(), name -> new InetAddress[] { address });
      HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
      IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()), literal);
      assertInstanceOf(RefusedAddressException.class, root(refused), literal);
      client.close();
    }
    assertEquals(0, requests.get());
  }

  /**
   * More concurrent requests to one server than the HTTP client's default
   * per-server limit all go through at once: none waits for another to end.
   *
   * @throws Exception never
   */
  @Test
  void manyConcurrentRequestsToOneServerAllComplete() throws Exception {
    int callers = 12;
    CountDownLatch together = new CountDownLatch(callers);
    AtomicInteger metTogether = new AtomicInteger();
    server.createContext("/gather/", exchange -> {
      together.countDown();
      try {
        if (together.await(4, TimeUnit.SECONDS)) {
          metTogether.incrementAndGet();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(207, -1);
      exchange.close();
    });
    client = guarded(true, Set.of(), name -> addresses(127, 0, 0, 1));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/gather/");
    ExecutorService senders = Executors.newFixedThreadPool(callers);
    try {
      List<Future<Integer>> answers = new ArrayList<>();
      for (int i = 0; i < callers; i++) {
        answers.add(senders.submit(() -> client.send(request, BodyHandlers.discarding()).statusCode()));
      }
      for (Future<Integer> answer : answers) {
        assertEquals(207, answer.get(20, TimeUnit.SECONDS));
      }
      assertEquals(callers, metTogether.get(), "every request was in flight together");
    } finally {
      senders.shutdownNow();
    }
  }

  /**
   * A request's timeout is one deadline over the wait for a connection, the
   * connection and the headers: a server sending its header one byte at a time
   * does not hold it past the timeout.
   *
   * @throws Exception never
   */
  @Test
  void theRequestTimeoutIsOneDeadlineOverTheHeaders() throws Exception {
    client = guarded(true, Set.of(), name -> addresses(127, 0, 0, 1));
    try (ServerSocket slow = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      Thread acceptor = new Thread(() -> {
        try (Socket connection = slow.accept()) {
          connection.getInputStream().read(new byte[4096]);
          OutputStream out = connection.getOutputStream();
          out.write("HTTP/1.1 200 OK\r\nX-Slow: ".getBytes(StandardCharsets.US_ASCII));
          for (int i = 0; i < 60; i++) {
            out.write('a');
            out.flush();
            Thread.sleep(150);
          }
        } catch (IOException | InterruptedException e) {
          // the client gave up
        }
      });
      acceptor.setDaemon(true);
      acceptor.start();
      HttpRequest request = HttpRequest.newBuilder(URI.create("http://example.org:" + slow.getLocalPort() + "/dav/"))
                                       .method("PROPFIND", BodyPublishers.ofString("<body/>"))
                                       .timeout(Duration.ofMillis(600))
                                       .build();
      long started = System.nanoTime();
      assertThrows(HttpTimeoutException.class, () -> client.send(request, BodyHandlers.discarding()));
      long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      assertTrue(elapsed >= 500 && elapsed < 4000, "ended at the timeout: " + elapsed + " ms");
    }
  }

  /**
   * An exemption is matched the way the declaration check matches it: an
   * IPv6 literal without its brackets, a name in any case, an
   * internationalised name in its ASCII form.
   *
   * @throws Exception never
   */
  @Test
  void exemptedHostsAreMatchedAfterNormalisation() throws Exception {
    HostResolver loopback = name -> addresses(127, 0, 0, 1);
    for (String[] pair : new String[][] { { "[fd00::10]", "[fd00::10]" }, { "Example.ORG", "example.org" },
        { "b\u00fccher.example", "xn--bcher-kva.example" }, { "xn--bcher-kva.example", "xn--bcher-kva.example" } }) {
      client = GuardedHttpClient.fromConfiguration(CONNECT_TIMEOUT, false, List.of(pair[0]), loopback);
      HttpRequest dialled = request("PROPFIND", "http://" + pair[1] + ":" + port() + "/dav/");
      assertEquals(207, client.send(dialled, BodyHandlers.discarding()).statusCode(), pair[0]);
      client.close();
      client = GuardedHttpClient.fromConfiguration(CONNECT_TIMEOUT, false, List.of("other.example"), loopback);
      assertThrows(IOException.class, () -> client.send(dialled, BodyHandlers.discarding()), pair[0]);
      client.close();
    }
  }

  /**
   * A send on a closed transport fails as an {@link IOException}, with or
   * without a request timeout.
   */
  @Test
  void aSendAfterCloseFailsAsAnIoFailure() {
    client = guarded(true, Set.of(), name -> addresses(127, 0, 0, 1));
    client.close();
    HttpRequest timed = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    HttpRequest untimed = HttpRequest.newBuilder(URI.create("http://example.org:" + port() + "/dav/"))
                                     .method("PROPFIND", BodyPublishers.ofString("<body/>"))
                                     .build();
    assertThrows(IOException.class, () -> client.send(timed, BodyHandlers.discarding()));
    assertThrows(IOException.class, () -> client.send(untimed, BodyHandlers.discarding()));
    assertEquals(0, requests.get());
  }

  /**
   * A request whose deadline has already run out when its headers could come
   * in is a timeout, and nothing is answered.
   */
  @Test
  void aRequestWhoseDeadlineRanOutIsATimeout() {
    ScheduledExecutorService immediate = new ScheduledThreadPoolExecutor(1) {
      @Override
      public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        command.run();
        return super.schedule(() -> { }, 0, TimeUnit.NANOSECONDS);
      }
    };
    client = new GuardedHttpClient(CONNECT_TIMEOUT, true, Set.of(), name -> addresses(127, 0, 0, 1), immediate);
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    assertThrows(HttpTimeoutException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertEquals(0, requests.get());
  }

  /**
   * A name lookup that outlasts the request's deadline: the deadline runs out
   * while the lookup waits, the send is a timeout, and the lookup's answer is
   * not dialled.
   *
   * @throws Exception never
   */
  @Test
  void aLookupThatOutlastsTheDeadlineDialsNothing() throws Exception {
    CountDownLatch lookingUp = new CountDownLatch(1);
    CountDownLatch expired = new CountDownLatch(1);
    ScheduledExecutorService deadlines = new ScheduledThreadPoolExecutor(1) {
      @Override
      public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        return super.schedule(() -> {
          try {
            lookingUp.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
          }
          command.run();
          expired.countDown();
        }, delay, unit);
      }
    };
    HostResolver outlastingTheDeadline = name -> {
      lookingUp.countDown();
      try {
        expired.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return addresses(127, 0, 0, 1);
    };
    try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      client = new GuardedHttpClient(CONNECT_TIMEOUT, true, Set.of(), outlastingTheDeadline, deadlines);
      HttpRequest request = HttpRequest.newBuilder(URI.create("http://example.org:" + listener.getLocalPort() + "/dav/"))
                                       .method("PROPFIND", BodyPublishers.ofString("<body/>"))
                                       .timeout(Duration.ofMillis(200))
                                       .build();
      assertThrows(HttpTimeoutException.class, () -> client.send(request, BodyHandlers.discarding()));
      listener.setSoTimeout(500);
      assertThrows(SocketTimeoutException.class, listener::accept, "a connection was opened after the deadline");
    } finally {
      deadlines.shutdownNow();
    }
  }

  /**
   * When the deadline runs out while one address of a host is dialled, the
   * next address the host answers is not dialled: the first address is a
   * server whose queue of connections is full, so dialling it hangs.
   *
   * @throws Exception never
   */
  @Test
  void theNextAddressOfAHostIsNotDialledOnceTheDeadlineRanOut() throws Exception {
    InetAddress hanging = InetAddress.getByName("127.0.0.1");
    InetAddress next = InetAddress.getByName("127.0.0.2");
    List<Socket> queued = new ArrayList<>();
    try (ServerSocket full = new ServerSocket(0, 1, hanging); ServerSocket listener = listenOrSkip(next, full.getLocalPort())) {
      fillTheQueueOrSkip(full, queued);
      client = guarded(true, Set.of(), name -> new InetAddress[] { hanging, next });
      HttpRequest request = HttpRequest.newBuilder(URI.create("http://example.org:" + full.getLocalPort() + "/dav/"))
                                       .method("PROPFIND", BodyPublishers.ofString("<body/>"))
                                       .timeout(Duration.ofMillis(300))
                                       .build();
      assertThrows(HttpTimeoutException.class, () -> client.send(request, BodyHandlers.discarding()));
      listener.setSoTimeout(500);
      assertThrows(SocketTimeoutException.class, listener::accept, "the next address was dialled after the deadline");
    } finally {
      for (Socket socket : queued) {
        socket.close();
      }
    }
  }

  /**
   * Through the proxy the JVM names for a request, the proxy is dialled even at
   * an internal address, since an administrator configured it, and the
   * request reaches the server through it once the server's name is judged.
   *
   * @throws Exception never
   */
  @Test
  void aProxyIsDialledOnceTheServerNameIsJudged() throws Exception {
    client = proxied(name -> "proxy.internal".equals(name) ? addresses(127, 0, 0, 1) : addresses(93, 184, 215, 14));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
    assertEquals(1, requests.get(), "the request reached the server through the proxy");
  }

  /**
   * Through a proxy, a server name that answers an internal address is refused
   * before the request leaves: the proxy sees nothing.
   */
  @Test
  void aServerNameAnsweringAnInternalAddressIsRefusedBeforeTheProxy() {
    client = proxied(name -> "proxy.internal".equals(name) ? addresses(127, 0, 0, 1) : addresses(10, 0, 0, 5));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertInstanceOf(RefusedAddressException.class, root(refused));
    assertTrue(refused.getMessage().contains("points at an address the platform may not reach"), refused.getMessage());
    assertEquals(0, requests.get(), "nothing reached the proxy");
  }

  /**
   * Through a proxy, a server name that does not resolve here is not sent
   * unchecked, and the refusal names the setting that lets it through.
   */
  @Test
  void aServerNameThatDoesNotResolveHereIsNotSentToTheProxyUnchecked() {
    client = proxied(proxyOnly());
    HttpRequest request = request("PROPFIND", "http://calendar.corp:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertTrue(refused.getMessage().contains("exo.agenda.caldav.server.allowedHosts"), refused.getMessage());
    assertEquals(0, requests.get(), "nothing reached the proxy");
  }

  /**
   * An allowed host is not looked up before the proxy either: a name only the
   * proxy resolves reaches the server through it.
   *
   * @throws Exception never
   */
  @Test
  void anAllowedHostOnlyTheProxyResolvesGoesThroughTheProxy() throws Exception {
    client = new GuardedHttpClient(CONNECT_TIMEOUT, false, Set.of("calendar.corp"), proxyOnly(), proxySelector());
    HttpRequest request = request("PROPFIND", "http://calendar.corp:" + port() + "/dav/");
    assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
    assertEquals(1, requests.get(), "the request reached the server through the proxy");
  }

  /**
   * A proxy whose name does not resolve is reported as such.
   */
  @Test
  void aProxyThatDoesNotResolveIsReportedAsSuch() {
    client = proxied(name -> {
      if ("proxy.internal".equals(name)) {
        throw new UnknownHostException(name);
      }
      return addresses(93, 184, 215, 14);
    });
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertTrue(refused.getMessage().contains("The proxy proxy.internal"), refused.getMessage());
    assertEquals(0, requests.get(), "nothing was sent");
  }

  /**
   * A host the proxy selector leaves direct is judged at connection, as with no
   * proxy at all.
   */
  @Test
  void aHostTheProxySelectorLeavesDirectIsJudgedAtConnection() {
    ProxySelector direct = new ProxySelector() {
      @Override
      public List<Proxy> select(URI uri) {
        return List.of(Proxy.NO_PROXY);
      }

      @Override
      public void connectFailed(URI uri, SocketAddress address, IOException failure) {
        // nothing to record
      }
    };
    client = new GuardedHttpClient(CONNECT_TIMEOUT, false, Set.of(), name -> addresses(127, 0, 0, 1), direct);
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertInstanceOf(RefusedAddressException.class, root(refused));
    assertEquals(0, requests.get(), "no connection was opened");
  }

  /**
   * With every address allowed, a server name only the proxy can resolve still
   * reaches the server through it: nothing is looked up before it leaves.
   *
   * @throws Exception never
   */
  @Test
  void aServerNameOnlyTheProxyResolvesGoesThroughWhenEveryAddressIsAllowed() throws Exception {
    client = new GuardedHttpClient(CONNECT_TIMEOUT, true, Set.of(), proxyOnly(), proxySelector());
    HttpRequest request = request("PROPFIND", "http://calendar.corp:" + port() + "/dav/");
    assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
    assertEquals(1, requests.get(), "the request reached the server through the proxy");
  }

  /**
   * A numeric host is a canonical dotted quad or it is refused: every other
   * spelling is one a proxy may read as another address than the JVM does.
   */
  @Test
  void aNumericHostThatIsNotACanonicalDottedQuadIsNonCanonical() {
    for (String host : new String[] { "0177.0.0.1", "127.000.0.1", "0x7f.0.0.1", "127.1", "2130706433", "127.0.0.01",
        "0X7F.0.0.1", "127.0.0.1.", "256.0.0.1", "1.2.3.4.5" }) {
      assertTrue(GuardedHttpClient.isNonCanonicalIpv4Literal(host), host);
    }
    for (String host : new String[] { "127.0.0.1", "10.0.0.1", "0.0.0.0", "255.255.255.255", "caldav.example.org",
        "1example.com", "0xample.com", "", "::1", "[fe80::1]", "2001:db8::1" }) {
      assertFalse(GuardedHttpClient.isNonCanonicalIpv4Literal(host), host);
    }
  }

  /**
   * Through a proxy, a numeric host written in another form than a canonical
   * dotted quad is refused before it is looked up, and the proxy sees nothing.
   */
  @Test
  void aNonCanonicalNumericServerHostIsRefusedBeforeAnyLookupAndTheProxy() {
    AtomicInteger lookups = new AtomicInteger();
    client = proxied(name -> {
      lookups.incrementAndGet();
      return "proxy.internal".equals(name) ? addresses(127, 0, 0, 1) : addresses(93, 184, 215, 14);
    });
    HttpRequest request = request("PROPFIND", "http://0177.0.0.1:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertTrue(refused.getMessage().contains("0177.0.0.1 is a numeric address written in a non-canonical form"),
               refused.getMessage());
    assertEquals(0, lookups.get(), "the host was not looked up");
    assertEquals(0, requests.get(), "nothing reached the proxy");
  }

  /**
   * The refusal of a non-canonical numeric host keeps the scope of the address
   * check: an allowed host, or every address allowed, is not concerned.
   *
   * @throws Exception never
   */
  @Test
  void aNonCanonicalNumericServerHostIsNotRefusedWhereTheAddressCheckIsOff() throws Exception {
    client = new GuardedHttpClient(CONNECT_TIMEOUT, false, Set.of("0177.0.0.1"), proxyOnly(), proxySelector());
    assertEquals(207, client.send(request("PROPFIND", "http://0177.0.0.1:" + port() + "/dav/"),
                                  BodyHandlers.discarding()).statusCode());
    client = new GuardedHttpClient(CONNECT_TIMEOUT, true, Set.of(), proxyOnly(), proxySelector());
    assertEquals(207, client.send(request("PROPFIND", "http://0177.0.0.1:" + port() + "/dav/"),
                                  BodyHandlers.discarding()).statusCode());
  }

  /**
   * The SOCKS proxy the JVM is configured with is dialled for a direct route,
   * and the server is named to it by the address the guard judged, never by
   * its name.
   *
   * @throws Exception never
   */
  @Test
  void aSocksProxySettingIsGivenTheAddressTheGuardJudged() throws Exception {
    try (Socks5Server socks = new Socks5Server()) {
      useSocksProxy(socks);
      client = systemProxied(name -> "example.org".equals(name) ? addresses(93, 184, 215, 14) : refuse(name));
      HttpRequest request = request("PROPFIND", "http://example.org:4567/dav/");
      assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
      assertEquals(1, socks.connects.get());
      assertEquals(0x01, socks.addressType.get());
      assertArrayEquals(new byte[] { 93, (byte) 184, (byte) 215, 14 }, socks.address.get());
      assertEquals(4567, socks.port.get());
    }
  }

  /**
   * The same for an IPv6 address.
   *
   * @throws Exception never
   */
  @Test
  void aSocksProxySettingIsGivenTheIpv6AddressTheGuardJudged() throws Exception {
    byte[] expected = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946").getAddress();
    try (Socks5Server socks = new Socks5Server()) {
      useSocksProxy(socks);
      client = systemProxied(name -> "example.org".equals(name) ? new InetAddress[] { InetAddress.getByAddress(expected) }
                                                               : refuse(name));
      HttpRequest request = request("PROPFIND", "http://example.org:4567/dav/");
      assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
      assertEquals(0x04, socks.addressType.get());
      assertArrayEquals(expected, socks.address.get());
      assertEquals(4567, socks.port.get());
    }
  }

  /**
   * A server name that answers an internal address is refused with a SOCKS
   * proxy configured, and the proxy accepts no connection.
   *
   * @throws Exception never
   */
  @Test
  void aServerNameAnsweringAnInternalAddressIsRefusedBeforeASocksProxy() throws Exception {
    try (Socks5Server socks = new Socks5Server()) {
      useSocksProxy(socks);
      client = systemProxied(name -> addresses(10, 0, 0, 5));
      HttpRequest request = request("PROPFIND", "http://example.org:4567/dav/");
      IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
      assertInstanceOf(RefusedAddressException.class, root(refused));
      assertEquals(0, socks.accepted.get(), "the SOCKS proxy accepted no connection");
    }
  }

  /**
   * A host the settings exempt that does not resolve here is named to the
   * SOCKS proxy, which resolves it, so a name only the proxy resolves is
   * reached; so is any such host when every address is allowed.
   *
   * @throws Exception never
   */
  @Test
  void aHostTheGuardDoesNotJudgeIsNamedToTheSocksProxy() throws Exception {
    try (Socks5Server socks = new Socks5Server()) {
      useSocksProxy(socks);
      client = new GuardedHttpClient(CONNECT_TIMEOUT,
                                     false,
                                     Set.of("calendar.intranet"),
                                     GuardedHttpClientTest::refuse,
                                     ProxySelector.getDefault());
      assertEquals(207, client.send(request("PROPFIND", "http://calendar.intranet:4567/dav/"),
                                    BodyHandlers.discarding()).statusCode());
      assertEquals(0x03, socks.addressType.get());
      assertArrayEquals("calendar.intranet".getBytes(StandardCharsets.US_ASCII), socks.address.get());
      assertEquals(4567, socks.port.get());
      client = new GuardedHttpClient(CONNECT_TIMEOUT, true, Set.of(), GuardedHttpClientTest::refuse, ProxySelector.getDefault());
      assertEquals(207, client.send(request("PROPFIND", "http://agenda.intranet:4567/dav/"),
                                    BodyHandlers.discarding()).statusCode());
      assertArrayEquals("agenda.intranet".getBytes(StandardCharsets.US_ASCII), socks.address.get());
    }
  }

  /**
   * A host the settings exempt that resolves here is given to the SOCKS proxy
   * by the address the lookup answered, as before: only a name the lookup
   * cannot resolve is handed over.
   *
   * @throws Exception never
   */
  @Test
  void anExemptHostThatResolvesHereIsGivenToTheSocksProxyByAddress() throws Exception {
    try (Socks5Server socks = new Socks5Server()) {
      useSocksProxy(socks);
      client = new GuardedHttpClient(CONNECT_TIMEOUT,
                                     false,
                                     Set.of("calendar.intranet"),
                                     name -> "calendar.intranet".equals(name) ? addresses(10, 1, 2, 3) : refuse(name),
                                     ProxySelector.getDefault());
      assertEquals(207, client.send(request("PROPFIND", "http://calendar.intranet:4567/dav/"),
                                    BodyHandlers.discarding()).statusCode());
      assertEquals(0x01, socks.addressType.get());
      assertArrayEquals(new byte[] { 10, 1, 2, 3 }, socks.address.get());
    }
  }

  /**
   * A server name that only the SOCKS proxy resolves, and that the settings do
   * not exempt, is refused before the proxy sees anything.
   *
   * @throws Exception never
   */
  @Test
  void aServerNameOnlyTheSocksProxyResolvesIsRefusedUnlessExempt() throws Exception {
    try (Socks5Server socks = new Socks5Server()) {
      useSocksProxy(socks);
      client = systemProxied(GuardedHttpClientTest::refuse);
      HttpRequest request = request("PROPFIND", "http://calendar.intranet:4567/dav/");
      IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
      assertInstanceOf(UnknownHostException.class, root(refused));
      assertEquals(0, socks.accepted.get(), "the SOCKS proxy accepted no connection");
    }
  }

  /**
   * With an HTTP proxy and a SOCKS proxy both configured, the HTTP proxy is
   * dialled directly, never through the SOCKS proxy. The JDK's default selector
   * always leaves loopback out of SOCKS, so a selector that names the SOCKS
   * proxy for every socket, loopback included, is installed as the default:
   * the loopback HTTP proxy would reach SOCKS through it otherwise.
   *
   * @throws Exception never
   */
  @Test
  void anHttpProxyIsDialledDirectlyWhenASocksProxyIsSet() throws Exception {
    ProxySelector previous = ProxySelector.getDefault();
    try (Socks5Server socks = new Socks5Server()) {
      ProxySelector.setDefault(socksForEverySocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), port()),
                                                   new InetSocketAddress(InetAddress.getLoopbackAddress(), socks.port())));
      client = systemProxied(name -> "example.org".equals(name) ? addresses(93, 184, 215, 14) : refuse(name));
      HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
      assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
      assertEquals(1, requests.get(), "the request reached the server through the HTTP proxy");
      assertEquals(0, socks.accepted.get(), "the SOCKS proxy accepted no connection");
    } finally {
      ProxySelector.setDefault(previous);
    }
  }

  private static ProxySelector socksForEverySocket(InetSocketAddress httpProxy, InetSocketAddress socksProxy) {
    return new ProxySelector() {
      @Override
      public List<Proxy> select(URI uri) {
        return List.of("socket".equals(uri.getScheme()) ? new Proxy(Proxy.Type.SOCKS, socksProxy)
                                                         : new Proxy(Proxy.Type.HTTP, httpProxy));
      }

      @Override
      public void connectFailed(URI uri, SocketAddress address, IOException e) {
        // nothing to remember
      }
    };
  }

  /**
   * The HTTP proxy the JVM is configured with carries the request once the
   * server name is judged.
   *
   * @throws Exception never
   */
  @Test
  void anHttpProxySettingCarriesTheRequestOnceTheServerNameIsJudged() throws Exception {
    useHttpProxy();
    client = systemProxied(name -> "example.org".equals(name) ? addresses(93, 184, 215, 14) : addresses(127, 0, 0, 1));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    assertEquals(207, client.send(request, BodyHandlers.discarding()).statusCode());
    assertEquals(1, requests.get(), "the request reached the server through the proxy");
  }

  /**
   * With an HTTP proxy configured, a server name that answers an internal
   * address is refused before the proxy sees anything.
   */
  @Test
  void aServerNameAnsweringAnInternalAddressIsRefusedBeforeAnHttpProxySetting() {
    useHttpProxy();
    client = systemProxied(name -> "example.org".equals(name) ? addresses(10, 0, 0, 5) : addresses(127, 0, 0, 1));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertTrue(refused.getMessage().contains("points at an address the platform may not reach"), refused.getMessage());
    assertEquals(0, requests.get(), "nothing reached the proxy");
  }

  /**
   * A host the JVM's non-proxy list names goes direct, and the direct route is
   * judged at connection.
   */
  @Test
  void aHostTheNonProxyHostsSettingNamesIsJudgedAtConnection() {
    useHttpProxy();
    setProperty("http.nonProxyHosts", "example.org");
    client = systemProxied(name -> "example.org".equals(name) ? addresses(10, 0, 0, 5) : addresses(127, 0, 0, 1));
    HttpRequest request = request("PROPFIND", "http://example.org:" + port() + "/dav/");
    IOException refused = assertThrows(IOException.class, () -> client.send(request, BodyHandlers.discarding()));
    assertInstanceOf(RefusedAddressException.class, root(refused));
    assertFalse(refused.getMessage().contains("The CalDAV server example.org points at"),
                "refused at connection, not by the proxy route's check: " + refused.getMessage());
    assertEquals(0, requests.get(), "the proxy was not used and nothing was dialled");
  }

  private void useHttpProxy() {
    setProperty("http.proxyHost", "127.0.0.1");
    setProperty("http.proxyPort", String.valueOf(port()));
  }

  private void useSocksProxy(Socks5Server socks) {
    setProperty("socksProxyHost", "127.0.0.1");
    setProperty("socksProxyPort", String.valueOf(socks.port()));
  }

  private void setProperty(String key, String value) {
    if (!properties.containsKey(key)) {
      properties.put(key, System.getProperty(key));
    }
    System.setProperty(key, value);
  }

  private static InetAddress[] refuse(String name) throws UnknownHostException {
    throw new UnknownHostException(name);
  }

  private GuardedHttpClient systemProxied(HostResolver resolver) {
    return new GuardedHttpClient(CONNECT_TIMEOUT, false, Set.of(), resolver, ProxySelector.getDefault());
  }

  /**
   * A SOCKS5 server on loopback that takes the no-authentication method,
   * records what the CONNECT names, accepts it and then answers the request as
   * a CalDAV server.
   */
  private static final class Socks5Server implements AutoCloseable {

    private final ServerSocket             listener    = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());

    private final AtomicInteger            accepted    = new AtomicInteger();

    private final AtomicInteger            connects    = new AtomicInteger();

    private final AtomicInteger            addressType = new AtomicInteger(-1);

    private final AtomicInteger            port        = new AtomicInteger(-1);

    private final AtomicReference<byte[]>  address     = new AtomicReference<>();

    Socks5Server() throws IOException {
      Thread acceptor = new Thread(this::serve, "test-socks5");
      acceptor.setDaemon(true);
      acceptor.start();
    }

    int port() {
      return listener.getLocalPort();
    }

    private void serve() {
      while (!listener.isClosed()) {
        try {
          Socket socket = listener.accept();
          accepted.incrementAndGet();
          Thread handler = new Thread(() -> handle(socket), "test-socks5-connection");
          handler.setDaemon(true);
          handler.start();
        } catch (IOException e) {
          return;
        }
      }
    }

    private void handle(Socket socket) {
      try (socket) {
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        in.read();
        in.readNBytes(in.read());
        out.write(new byte[] { 5, 0 });
        in.readNBytes(3);
        int type = in.read();
        byte[] host = in.readNBytes(switch (type) {
          case 0x01 -> 4;
          case 0x04 -> 16;
          default -> in.read();
        });
        int targetPort = (in.read() << 8) | in.read();
        addressType.set(type);
        address.set(host);
        port.set(targetPort);
        connects.incrementAndGet();
        out.write(new byte[] { 5, 0, 0, 1, 0, 0, 0, 0, 0, 0 });
        out.flush();
        answerAsCalDavServer(in, out);
      } catch (IOException e) {
        // the client went away
      }
    }

    private static void answerAsCalDavServer(InputStream in, OutputStream out) throws IOException {
      StringBuilder head = new StringBuilder();
      while (!head.toString().endsWith("\r\n\r\n")) {
        int next = in.read();
        if (next < 0) {
          return;
        }
        head.append((char) next);
      }
      for (String line : head.toString().split("\r\n")) {
        if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
          in.readNBytes(Integer.parseInt(line.substring(line.indexOf(':') + 1).trim()));
        }
      }
      out.write("HTTP/1.1 207 Multi-Status\r\nContent-Length: 6\r\nConnection: close\r\n\r\nanswer".getBytes(StandardCharsets.UTF_8));
      out.flush();
    }

    @Override
    public void close() throws IOException {
      listener.close();
    }
  }

  private static HostResolver proxyOnly() {
    return name -> {
      if ("proxy.internal".equals(name)) {
        return addresses(127, 0, 0, 1);
      }
      throw new UnknownHostException(name);
    };
  }

  private GuardedHttpClient proxied(HostResolver resolver) {
    return new GuardedHttpClient(CONNECT_TIMEOUT, false, Set.of(), resolver, proxySelector());
  }

  private ProxySelector proxySelector() {
    return new ProxySelector() {
      @Override
      public List<Proxy> select(URI uri) {
        return List.of(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.internal", port())));
      }

      @Override
      public void connectFailed(URI uri, SocketAddress address, IOException failure) {
        // nothing to record
      }
    };
  }

  private GuardedHttpClient guarded(boolean allowPrivate, Set<String> exempt, HostResolver resolver) {
    // no proxy, whatever the JVM running the tests is given
    return new GuardedHttpClient(CONNECT_TIMEOUT, allowPrivate, exempt, resolver, ProxySelector.of(null));
  }

  private int port() {
    return server.getAddress().getPort();
  }

  private static InetAddress[] addresses(int... octets) throws UnknownHostException {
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

  private static ServerSocket listenOrSkip(InetAddress address, int port) {
    try {
      return new ServerSocket(port, 5, address);
    } catch (IOException e) {
      assumeTrue(false, "no second loopback address to listen on here: " + e);
      return null;
    }
  }

  private static void fillTheQueueOrSkip(ServerSocket server, List<Socket> queued) throws IOException {
    for (int i = 0; i < 20; i++) {
      Socket socket = new Socket();
      try {
        socket.connect(server.getLocalSocketAddress(), 200);
        queued.add(socket);
      } catch (SocketTimeoutException e) {
        socket.close();
        return;
      } catch (IOException e) {
        socket.close();
        assumeTrue(false, "a full queue of connections refuses the dial here instead of making it hang: " + e);
      }
    }
    assumeTrue(false, "a full queue of connections does not make dialling hang here");
  }

  private static Throwable root(Throwable throwable) {
    Throwable current = throwable;
    while (current.getCause() != null && !(current instanceof RefusedAddressException)) {
      current = current.getCause();
    }
    return current;
  }

}
