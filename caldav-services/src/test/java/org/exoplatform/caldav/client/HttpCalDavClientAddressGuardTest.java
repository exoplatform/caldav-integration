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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import org.exoplatform.caldav.model.CaldavServer;
import org.exoplatform.caldav.provider.CaldavCredentialsResolver;
import org.exoplatform.caldav.service.CaldavServerService;
import org.exoplatform.caldav.service.CaldavServerUrlValidator;
import org.exoplatform.services.connector.credentials.ConnectorCredentialsService;
import org.exoplatform.services.connector.credentials.HttpConnectorCredentials;

/**
 * The client the platform builds connects through the guarded transport: a
 * registered server at an internal address is an unreachable server, and the
 * host behind that address is never connected to.
 */
class HttpCalDavClientAddressGuardTest {

  private HttpServer      internal;

  private AtomicInteger   reached;

  private HttpCalDavClient client;

  private CalDavEndpoint  endpoint;

  private CaldavServerService internalRegistry;

  private CaldavCredentialsResolver resolver;

  /**
   * A loopback server counting the connections that reach it, and the client
   * Spring builds, registered against it.
   *
   * @throws Exception never
   */
  @BeforeEach
  void setUp() throws Exception {
    reached = new AtomicInteger();
    internal = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    internal.createContext("/", exchange -> {
      reached.incrementAndGet();
      exchange.sendResponseHeaders(207, -1);
      exchange.close();
    });
    internal.start();
    internalRegistry = mock(CaldavServerService.class);
    when(internalRegistry.resolveServer(1L))
        .thenReturn(new CaldavServer(1L, "agenda.caldavCalendar", "Internal", null,
                                     "http://127.0.0.1:" + internal.getAddress().getPort() + "/dav/", true, null, null,
                                     null, null, true, null, null, null, null, null, null, "personal", null, null));
    ConnectorCredentialsService credentials = mock(ConnectorCredentialsService.class);
    doReturn(new HttpConnectorCredentials("Basic YWxpY2U6c2VjcmV0", null)).when(credentials).produce(any());
    resolver = new CaldavCredentialsResolver(credentials);
    client = new HttpCalDavClient(internalRegistry, resolver, new CaldavServerUrlValidator("https", "80,443", "", false));
    endpoint = client.endpoint(1L, "alice");
  }

  /**
   * Stops the server.
   */
  @AfterEach
  void tearDown() {
    internal.stop(0);
    client.close();
  }

  /**
   * Reading and writing an object at an internal address fail as an unreachable
   * server does, and no connection is made.
   */
  @Test
  void aServerAtAnInternalAddressIsUnreachable() {
    assertThrows(CalDavUnreachableException.class, () -> client.fetchObject(endpoint, "/dav/a.ics"));
    assertThrows(CalDavUnreachableException.class, () -> client.deleteObject(endpoint, "/dav/a.ics", null));
    assertEquals(0, reached.get(), "the internal host was not connected to");
  }

  /**
   * The client Spring builds lets through a host the declaration check
   * exempts: the deployment's {@code allowedHosts} reaches the transport.
   *
   * @throws Exception when the client cannot read the object
   */
  @Test
  void aHostTheDeclarationCheckExemptsIsReached() throws Exception {
    HttpCalDavClient exempting = new HttpCalDavClient(internalRegistry,
                                                      resolver,
                                                      new CaldavServerUrlValidator("https", "80,443", "127.0.0.1", false));
    try {
      try {
        exempting.fetchObject(exempting.endpoint(1L, "alice"), "/dav/a.ics");
      } catch (CalDavException e) {
        // whatever the loopback server answers, it was reached
      }
      assertEquals(1, reached.get());
    } finally {
      exempting.close();
    }
  }

  /**
   * Spring closes the client when the context stops; without the annotation
   * its pooled connections and threads would stay alive.
   *
   * @throws Exception never
   */
  @Test
  void theClientIsClosedWhenTheContextStops() throws Exception {
    assertTrue(HttpCalDavClient.class.getMethod("close").isAnnotationPresent(PreDestroy.class));
  }

  /**
   * An add-on that builds its own client with the two-argument constructor is
   * guarded too: an internal address is refused, and the deployment's
   * {@code allowPrivateAddresses} property, read from the system properties,
   * lifts the refusal.
   */
  @Test
  void aClientBuiltWithTheTwoArgumentConstructorIsGuarded() {
    HttpCalDavClient legacy = new HttpCalDavClient(internalRegistry, resolver);
    try {
      assertThrows(CalDavUnreachableException.class, () -> legacy.fetchObject(legacy.endpoint(1L, "alice"), "/dav/a.ics"));
      assertEquals(0, reached.get());
    } finally {
      legacy.close();
    }
    System.setProperty("exo.agenda.caldav.server.allowPrivateAddresses", "true");
    HttpCalDavClient allowed = new HttpCalDavClient(internalRegistry, resolver);
    try {
      try {
        allowed.fetchObject(allowed.endpoint(1L, "alice"), "/dav/a.ics");
      } catch (CalDavException e) {
        // whatever the loopback server answers, it was reached
      }
      assertEquals(1, reached.get());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    } finally {
      System.clearProperty("exo.agenda.caldav.server.allowPrivateAddresses");
      allowed.close();
    }
  }

  /**
   * The two-argument constructor reads the deployment's {@code allowedHosts}
   * too: a listed host is not checked.
   */
  @Test
  void aClientBuiltWithTheTwoArgumentConstructorLetsAnAllowedHostThrough() {
    assertEquals(1, reachedByALegacyClientWith("exo.agenda.caldav.server.allowedHosts", "example.org, 127.0.0.1"));
  }

  /**
   * The two-argument constructor reads {@code allowPrivateAddresses} as Spring
   * reads it for the declaration check: "yes" lifts the refusal too.
   */
  @Test
  void aClientBuiltWithTheTwoArgumentConstructorReadsAllowPrivateAddressesAsTheDeclarationCheck() {
    assertEquals(1, reachedByALegacyClientWith("exo.agenda.caldav.server.allowPrivateAddresses", " yes "));
  }

  private int reachedByALegacyClientWith(String property, String value) {
    System.setProperty(property, value);
    HttpCalDavClient legacy = new HttpCalDavClient(internalRegistry, resolver);
    try {
      legacy.fetchObject(legacy.endpoint(1L, "alice"), "/dav/a.ics");
    } catch (CalDavException e) {
      // whatever the loopback server answers, it was reached unless refused
    } finally {
      System.clearProperty(property);
      legacy.close();
    }
    return reached.get();
  }
}
