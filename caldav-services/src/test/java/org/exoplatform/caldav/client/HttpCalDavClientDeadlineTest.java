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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import org.exoplatform.caldav.model.CaldavServer;
import org.exoplatform.caldav.provider.CaldavCredentialsResolver;
import org.exoplatform.caldav.service.CaldavServerService;
import org.exoplatform.services.connector.credentials.ConnectorCredentialsService;
import org.exoplatform.services.connector.credentials.HttpConnectorCredentials;

/**
 * A budget open on the thread ({@link CalDavDeadline}) bounds every request
 * the client sends, against a real server on the loopback that is slow in each
 * way a server can be: no answer at all, headers and then a body that never
 * ends. Without a budget, a request keeps the client's own timeout.
 */
class HttpCalDavClientDeadlineTest {

  private static final long BUDGET_MS        = 1000;

  private static final long REFUSAL_DELAY_MS = 800;

  private static final long RETRY_BUDGET_MS  = 3000;

  private HttpServer      server;

  private ExecutorService handlers;

  private CountDownLatch  release;

  private AtomicInteger   requests;

  private ServerSocket trickle;

  private CalDavEndpoint  trickleEndpoint;

  private HttpCalDavClient client;

  private CalDavEndpoint  endpoint;

  private ConnectorCredentialsService credentials;

  /**
   * A loopback server with a handler that never answers (/silent/), one that
   * sends its headers and then one byte of a longer body every 150 ms (/trickle/),
   * and a client registered against it.
   *
   * @throws Exception never
   */
  @BeforeEach
  void setUp() throws Exception {
    release = new CountDownLatch(1);
    requests = new AtomicInteger();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/dav/silent/", exchange -> {
      requests.incrementAndGet();
      awaitRelease();
      exchange.close();
    });
    server.createContext("/dav/trickle/", exchange -> {
      requests.incrementAndGet();
      exchange.sendResponseHeaders(200, 1000);
      try (OutputStream body = exchange.getResponseBody()) {
        // one byte every 150 ms, faster than the request timeout can fire
        for (int i = 0; i < 400 && release.getCount() > 0; i++) {
          body.write('a');
          body.flush();
          pause(150);
        }
      }
    });
    server.createContext("/dav/refuse-late/", exchange -> {
      if (requests.incrementAndGet() == 1) {
        pause(REFUSAL_DELAY_MS);
        exchange.sendResponseHeaders(401, -1);
        exchange.close();
      } else {
        awaitRelease();
        exchange.close();
      }
    });
    handlers = Executors.newCachedThreadPool();
    server.setExecutor(handlers);
    server.start();
    trickle = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    handlers.execute(() -> acceptTrickling());
    CaldavServerService caldavServerService = mock(CaldavServerService.class);
    lenient().when(caldavServerService.resolveServer(1L))
             .thenReturn(new CaldavServer(1L, "agenda.caldavCalendar", "Loopback", null,
                                          "http://127.0.0.1:" + server.getAddress().getPort() + "/dav/", true, null, null,
                                          null, null, true, null, null, null, null, null, null, "personal", null, null));
    credentials = mock(ConnectorCredentialsService.class);
    doReturn(new HttpConnectorCredentials("Basic YWxpY2U6c2VjcmV0", null)).when(credentials).produce(any());
    client = new HttpCalDavClient(new GuardedHttpClient(Duration.ofSeconds(10), true, Set.of(), InetAddress::getAllByName),
                                 caldavServerService,
                                 new CaldavCredentialsResolver(credentials));
    lenient().when(caldavServerService.resolveServer(2L))
             .thenReturn(new CaldavServer(2L, "agenda.caldavCalendar", "Trickle", null,
                                          "http://127.0.0.1:" + trickle.getLocalPort() + "/dav/", true, null, null,
                                          null, null, true, null, null, null, null, null, null, "personal", null, null));
    endpoint = client.endpoint(1L, "alice");
    trickleEndpoint = client.endpoint(2L, "alice");
  }

  /**
   * Lets the handlers go and stops the server.
   */
  @AfterEach
  void tearDown() {
    release.countDown();
    client.close();
    server.stop(0);
    handlers.shutdownNow();
    try {
      trickle.close();
    } catch (IOException e) {
      // closed anyway
    }
  }

  /**
   * Answers every connection with the first bytes of a header, one byte every
   * 150 ms, so that no single read ever waits long.
   */
  private void acceptTrickling() {
    try {
      while (!trickle.isClosed()) {
        Socket connection = trickle.accept();
        handlers.execute(() -> {
          try (connection) {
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
      }
    } catch (IOException e) {
      // the socket was closed
    }
  }

  /**
   * A server that sends the bytes of its headers one at a time never makes a
   * single read wait, yet the request ends with the budget: the request
   * timeout is a deadline over the headers, not a limit on each read.
   */
  @Test
  void aServerTricklingItsHeadersEndsWithTheBudget() {
    long started = System.nanoTime();
    try (CalDavDeadline deadline = CalDavDeadline.start(Duration.ofMillis(500))) {
      assertThrows(CalDavDeadlineException.class, () -> client.fetchObject(trickleEndpoint, "/dav/a.ics"));
    }
    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    assertTrue(elapsed >= 400 && elapsed < 4000, "cut at the budget: " + elapsed + " ms");
  }

  /**
   * A server that never answers holds a request for the time left of the
   * budget, not for the client's 30-second timeout, and the failure says the
   * budget ran out rather than that the server is unreachable.
   */
  @Test
  void aRequestToASilentServerEndsWithTheBudget() {
    long started = System.nanoTime();
    try (CalDavDeadline deadline = CalDavDeadline.start(Duration.ofMillis(500))) {
      assertThrows(CalDavDeadlineException.class, () -> client.fetchObject(endpoint, "/dav/silent/a.ics"));
      assertThrows(CalDavDeadlineException.class, () -> deadline.checkNotSpent("the next step"));
    }
    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    assertTrue(elapsed >= 400 && elapsed < 5000, "held for the budget only: " + elapsed + " ms");
  }

  /**
   * A server that sends its headers and then a body that never ends, one byte
   * at a time and faster than the request timeout, is cut when the budget runs
   * out: each read is bounded by the request timeout, and only the budget
   * bounds the whole body.
   */
  @Test
  void aBodyThatNeverEndsIsCutWithTheBudget() {
    long started = System.nanoTime();
    try (CalDavDeadline deadline = CalDavDeadline.start(Duration.ofMillis(500))) {
      assertThrows(CalDavDeadlineException.class, () -> client.fetchObject(endpoint, "/dav/trickle/a.ics"));
    }
    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    assertTrue(elapsed >= 400 && elapsed < 5000, "cut at the budget: " + elapsed + " ms");
  }

  /**
   * Once the budget is spent, a request is refused before it leaves: the
   * server never sees it.
   *
   * @throws Exception never
   */
  @Test
  void noRequestLeavesOnceTheBudgetIsSpent() throws Exception {
    try (CalDavDeadline deadline = CalDavDeadline.start(Duration.ZERO)) {
      assertThrows(CalDavDeadlineException.class, () -> client.fetchObject(endpoint, "/dav/silent/a.ics"));
    }
    assertEquals(0, requests.get(), "nothing reached the server");
  }

  /**
   * The one retry after a 401 is bounded by the time left of the budget, not by
   * the first request's timeout: a server that refuses late and then never
   * answers holds the landing for the budget only. The budget leaves the retry
   * most of its time after the refusal, so a loaded build with the coverage
   * agent still sends it before the budget is spent.
   */
  @Test
  void theRetryAfterA401EndsWithTheBudget() {
    long started = System.nanoTime();
    try (CalDavDeadline deadline = CalDavDeadline.start(Duration.ofMillis(RETRY_BUDGET_MS))) {
      assertThrows(CalDavDeadlineException.class, () -> client.fetchObject(endpoint, "/dav/refuse-late/a.ics"));
    }
    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    assertEquals(2, requests.get(), "the refused request and its one retry");
    assertTrue(elapsed >= RETRY_BUDGET_MS - 100 && elapsed < RETRY_BUDGET_MS + REFUSAL_DELAY_MS / 2,
               "the retry ends with the budget: " + elapsed + " ms");
  }

  /**
   * A budget spent while the provider forgets the refused material sends no
   * retry and asks the provider for no fresh material: the one production is
   * the first request's.
   *
   * @throws Exception never
   */
  @Test
  void aBudgetSpentBeforeTheRetryAsksTheProviderForNothingMore() throws Exception {
    doAnswer(invocation -> {
      pause(BUDGET_MS);
      return null;
    }).when(credentials).invalidate(any());
    try (CalDavDeadline deadline = CalDavDeadline.start(Duration.ofMillis(BUDGET_MS))) {
      assertThrows(CalDavDeadlineException.class, () -> client.fetchObject(endpoint, "/dav/refuse-late/a.ics"));
    }
    assertEquals(1, requests.get(), "no retry left");
    verify(credentials, times(1)).produce(any());
  }

  /**
   * Without a budget a request keeps its own timeout; within one, the smaller
   * of the two; and a budget opened inside another never outlives it.
   */
  @Test
  void aRequestTimeoutIsTheSmallerOfItsOwnAndTheTimeLeft() {
    Duration own = Duration.ofSeconds(30);
    assertSame(own, CalDavDeadline.bound(own, "a request"));
    try (CalDavDeadline outer = CalDavDeadline.start(Duration.ofSeconds(2))) {
      assertTrue(CalDavDeadline.bound(own, "a request").compareTo(Duration.ofSeconds(2)) <= 0);
      assertEquals(Duration.ofMillis(5), CalDavDeadline.bound(Duration.ofMillis(5), "a request"));
      try (CalDavDeadline inner = CalDavDeadline.start(Duration.ofSeconds(60))) {
        assertTrue(CalDavDeadline.bound(own, "a request").compareTo(Duration.ofSeconds(2)) <= 0, "the sooner end holds");
      }
      assertTrue(CalDavDeadline.bound(own, "a request").compareTo(Duration.ofSeconds(2)) <= 0);
    }
    assertSame(own, CalDavDeadline.bound(own, "a request"), "closed: no budget left on the thread");
  }

  /**
   * Holds a handler for a while, the server taking its time to refuse.
   *
   * @param millis how long
   */
  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Holds a handler until the test ends.
   */
  private void awaitRelease() {
    try {
      release.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
