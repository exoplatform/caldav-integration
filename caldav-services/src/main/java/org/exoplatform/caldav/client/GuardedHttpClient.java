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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.IDN;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.io.ModalCloseable;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import io.meeds.commons.http.HostResolver;
import io.meeds.commons.http.SafeAddressGuard;
import io.meeds.commons.http.SafeFetchPolicy;

/**
 * The HTTP transport every connection to a CalDAV server rides: the JDK client
 * API the callers already use, over a connection manager whose DNS resolver is
 * the platform's {@link SafeAddressGuard}.
 * <p>
 * The guard judges the addresses the connection manager is about to dial, at
 * every connection, so the address checked is the address connected to and a
 * name that answers an internal address (loopback, link-local, private and the
 * other ranges the guard refuses) never yields a socket. The refusal reaches
 * the caller as an {@link IOException}, the failure of a server that cannot be
 * reached. The two exceptions an administrator controls are the ones the
 * declaration-time check has, handed in from the same settings
 * ({@code exo.agenda.caldav.server.allowPrivateAddresses} and
 * {@code exo.agenda.caldav.server.allowedHosts}, read by
 * {@code CaldavServerUrlValidator}).
 * <p>
 * A proxy the JVM's proxy selector names for a request ({@code http.proxyHost},
 * {@code https.proxyHost}, {@code http.nonProxyHosts}) is honoured. The proxy
 * then resolves and dials the server, so the server's name is judged before
 * the request leaves, with the same exceptions, and a host they exempt is not
 * looked up; the proxy itself is dialled at the address the system lookup
 * gives, directly. A SOCKS proxy the JVM's sockets are configured with
 * ({@code socksProxyHost}, {@code socksNonProxyHosts}) carries the connections
 * that go direct: it is given the address the lookup answered (judged unless
 * the settings exempt the host), or, for a host they exempt that does not
 * resolve here, its name, which a SOCKS 5 proxy resolves.
 * <p>
 * A request's {@link HttpRequest#timeout() timeout} is one deadline from the
 * start of the send to the answer's headers: waiting for a pooled connection,
 * connecting and reading the headers all count, and the request is cancelled
 * when it runs out. A connect or a TLS handshake in progress when it runs out
 * ends then, and nothing is dialled after it: a name lookup in progress is not
 * interrupted, so the send returns once the lookup is done, without dialling
 * its answer, nor the next address of a host that answers several. Once the
 * headers are in, each read of the body waits at most the request timeout;
 * only a {@code CalDavDeadline} bounds the whole body.
 * <p>
 * Redirects are never followed, nothing is cached, and nothing is retried.
 * Only the calls the CalDAV clients make are supported: a request with an
 * in-memory body, answered with any body handler; asynchronous sends run the
 * synchronous one.
 */
public class GuardedHttpClient extends HttpClient {

  private static final String              USER_AGENT             = "Java-http-client/" + System.getProperty("java.version");

  private static final ThreadFactory       PUMP_THREADS           = new ThreadFactory() {
                                                                    private final AtomicInteger count = new AtomicInteger();

                                                                    @Override
                                                                    public Thread newThread(Runnable runnable) {
                                                                      Thread thread =
                                                                                    new Thread(runnable,
                                                                                               "caldav-response-" + count.incrementAndGet());
                                                                      thread.setDaemon(true);
                                                                      return thread;
                                                                    }
                                                                  };

  /** A request whose deadline is running. */
  private static final int                 PENDING                = 0;

  /** A request the deadline cancelled. */
  private static final int                 EXPIRED                = 1;

  /** A request whose headers came in before its deadline. */
  private static final int                 DONE                   = 2;

  /** The deadline state of the send the thread runs, which its sockets read before they connect. */
  private static final ThreadLocal<AtomicInteger> SEND_STATE      = new ThreadLocal<>();

  /** A part of a numeric host: decimal digits, or a hex number written with its {@code 0x} prefix. */
  private static final Pattern             NUMERIC_PART           = Pattern.compile("[0-9]*|0x[0-9a-f]*");

  /** A part of a canonical dotted quad: no leading zero, at most three digits. */
  private static final Pattern             CANONICAL_PART         = Pattern.compile("0|[1-9][0-9]{0,2}");

  /** Connections to one server: the relay holds one per request thread. */
  private static final int                 MAX_CONNECTIONS_PER_ROUTE = 100;

  private static final int                 MAX_CONNECTIONS_TOTAL  = 200;

  private final Duration                   connectTimeout;

  private final CloseableHttpClient        client;

  private final ExecutorService            pumps                  = Executors.newCachedThreadPool(PUMP_THREADS);

  private final ScheduledExecutorService   deadlines;

  private final ProxySelector              proxySelector;

  /**
   * The client with its name resolution handed in, so the guard can be
   * exercised over a table of names.
   *
   * @param connectTimeout the longest wait to open a connection
   * @param allowPrivateAddresses whether any private address may be dialled
   * @param exemptHosts the normalized hosts the guard does not judge
   * @param hostResolver the lookup the guard judges the answer of
   */
  GuardedHttpClient(Duration connectTimeout,
                    boolean allowPrivateAddresses,
                    Set<String> exemptHosts,
                    HostResolver hostResolver) {
    this(connectTimeout, allowPrivateAddresses, exemptHosts, hostResolver, ProxySelector.getDefault(), newDeadlines());
  }

  /**
   * The same, with the proxy selector handed in for the tests.
   *
   * @param connectTimeout the longest wait to open a connection
   * @param allowPrivateAddresses whether any private address may be dialled
   * @param exemptHosts the normalized hosts the guard does not judge
   * @param hostResolver the lookup the guard judges the answer of
   * @param proxySelector names the proxy of each request, <code>null</code>
   *          for none
   */
  GuardedHttpClient(Duration connectTimeout,
                    boolean allowPrivateAddresses,
                    Set<String> exemptHosts,
                    HostResolver hostResolver,
                    ProxySelector proxySelector) {
    this(connectTimeout, allowPrivateAddresses, exemptHosts, hostResolver, proxySelector, newDeadlines());
  }

  /**
   * The same, with the scheduler of the request deadlines handed in for the
   * tests.
   *
   * @param connectTimeout the longest wait to open a connection
   * @param allowPrivateAddresses whether any private address may be dialled
   * @param exemptHosts the normalized hosts the guard does not judge
   * @param hostResolver the lookup the guard judges the answer of
   * @param deadlines runs the deadlines of the requests
   */
  GuardedHttpClient(Duration connectTimeout,
                    boolean allowPrivateAddresses,
                    Set<String> exemptHosts,
                    HostResolver hostResolver,
                    ScheduledExecutorService deadlines) {
    this(connectTimeout, allowPrivateAddresses, exemptHosts, hostResolver, ProxySelector.getDefault(), deadlines);
  }

  private GuardedHttpClient(Duration connectTimeout,
                            boolean allowPrivateAddresses,
                            Set<String> exemptHosts,
                            HostResolver hostResolver,
                            ProxySelector proxySelector,
                            ScheduledExecutorService deadlines) {
    this.deadlines = deadlines;
    this.connectTimeout = connectTimeout;
    this.proxySelector = proxySelector != null ? proxySelector : ProxySelector.of(null);
    SafeAddressGuard guard = new SafeAddressGuard(SafeFetchPolicy.builder()
                                                                 .name("caldav")
                                                                 .internalAddressesAllowed(allowPrivateAddresses)
                                                                 .resolver(hostResolver)
                                                                 .build());
    DnsResolver resolver = new GuardedDnsResolver(guard, allowPrivateAddresses, exemptHosts, hostResolver, this.proxySelector);
    this.client = HttpClients.custom()
                             .setRoutePlanner(new GuardedRoutePlanner(this.proxySelector,
                                                                      guard,
                                                                      allowPrivateAddresses,
                                                                      exemptHosts,
                                                                      hostResolver))
                             .setConnectionManager(new DeadlinePoolBuilder().setDnsResolver(resolver)
                                                                            .setTlsSocketStrategy(new DefaultClientTlsStrategy(defaultSslContext()))
                                                                            .setMaxConnPerRoute(MAX_CONNECTIONS_PER_ROUTE)
                                                                            .setMaxConnTotal(MAX_CONNECTIONS_TOTAL)
                                                                            .setDefaultConnectionConfig(ConnectionConfig.custom()
                                                                                                                        .setConnectTimeout(Timeout.of(connectTimeout))
                                                                                                                        .build())
                                                                            .build())
                             .setDefaultRequestConfig(RequestConfig.custom()
                                                                   .setRedirectsEnabled(false)
                                                                   .setConnectionRequestTimeout(Timeout.of(connectTimeout))
                                                                   .build())
                             .disableRedirectHandling()
                             .disableCookieManagement()
                             .disableAuthCaching()
                             .disableAutomaticRetries()
                             .disableContentCompression()
                             .evictIdleConnections(TimeValue.ofSeconds(30))
                             .setUserAgent(USER_AGENT)
                             .build();
  }

  /**
   * The client the platform builds, with the settings the declaration-time
   * check reads.
   *
   * @param connectTimeout the longest wait to open a connection
   * @param allowPrivateAddresses whether any private address may be dialled
   * @param exemptHosts the hosts the guard does not judge, as configured
   * @return the client
   */
  public static GuardedHttpClient fromConfiguration(Duration connectTimeout,
                                                    boolean allowPrivateAddresses,
                                                    Collection<String> exemptHosts) {
    return fromConfiguration(connectTimeout, allowPrivateAddresses, exemptHosts, InetAddress::getAllByName);
  }

  /**
   * The same, with the name lookup handed in for the tests.
   *
   * @param connectTimeout the longest wait to open a connection
   * @param allowPrivateAddresses whether any private address may be dialled
   * @param exemptHosts the hosts the guard does not judge, as configured
   * @param hostResolver the lookup
   * @return the client
   */
  static GuardedHttpClient fromConfiguration(Duration connectTimeout,
                                             boolean allowPrivateAddresses,
                                             Collection<String> exemptHosts,
                                             HostResolver hostResolver) {
    Set<String> exempt = new HashSet<>();
    for (String host : exemptHosts) {
      String normalized = normalizeHost(host);
      if (!normalized.isEmpty()) {
        exempt.add(normalized);
      }
    }
    return new GuardedHttpClient(connectTimeout, allowPrivateAddresses, exempt, hostResolver);
  }

  /**
   * A host the way names are compared here: trimmed, the brackets of an IPv6
   * literal stripped, lower-cased, and an internationalised name in its ASCII
   * form.
   *
   * @param host the host as configured or as the connection manager names it
   * @return the host, empty for a blank one
   */
  public static String normalizeHost(String host) {
    String bare = StringUtils.removeEnd(StringUtils.removeStart(StringUtils.trimToEmpty(host), "["), "]");
    String lower = bare.toLowerCase(Locale.ENGLISH);
    try {
      return IDN.toASCII(lower).toLowerCase(Locale.ENGLISH);
    } catch (IllegalArgumentException e) {
      return lower;
    }
  }

  /**
   * Whether a host is a numeric address written in another form than a
   * canonical dotted quad: made only of decimal digits, dots and hex numbers
   * written {@code 0x...}, and not exactly four decimal numbers from 0 to 255,
   * without leading zeros. The JVM and a proxy do not read such a host alike, so
   * {@code 0177.0.0.1} is the public 177.0.0.1 to the JVM and the loopback
   * 127.0.0.1 to a proxy that reads a leading zero as octal: the address
   * judged here would not be the one dialled. A name, an IPv6 literal and a
   * canonical dotted quad are not concerned.
   *
   * @param host the host, in any spelling {@link #normalizeHost} accepts
   * @return true for a numeric host that is not a canonical dotted quad
   */
  public static boolean isNonCanonicalIpv4Literal(String host) {
    String normalized = normalizeHost(host);
    String[] parts = normalized.split("\\.", -1);
    boolean numeric = false;
    for (String part : parts) {
      if (!NUMERIC_PART.matcher(part).matches()) {
        return false;
      }
      numeric |= !part.isEmpty();
    }
    return numeric && !isCanonicalDottedQuad(parts);
  }

  @Override
  public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException,
                                                                                            InterruptedException {
    HttpUriRequestBase upstream = new HttpUriRequestBase(request.method(), request.uri());
    request.headers().map().forEach((name, values) -> {
      if (!isManaged(name)) {
        values.forEach(value -> upstream.addHeader(name, value));
      }
    });
    byte[] body = bodyOf(request);
    if (body != null) {
      upstream.setEntity(new ByteArrayEntity(body, null));
    }
    Optional<Duration> timeout = request.timeout();
    Duration poolWait = timeout.map(t -> t.compareTo(connectTimeout) < 0 ? t : connectTimeout).orElse(connectTimeout);
    RequestConfig.Builder config = RequestConfig.custom()
                                                .setRedirectsEnabled(false)
                                                .setConnectionRequestTimeout(Timeout.of(poolWait));
    timeout.ifPresent(t -> config.setResponseTimeout(Timeout.of(t)));
    upstream.setConfig(config.build());
    ClassicHttpResponse response = open(upstream, timeout.orElse(null));
    boolean handedOver = false;
    try {
      ResponseView view = new ResponseView(response);
      HttpResponse.BodySubscriber<T> subscriber = handler.apply(view);
      Pump pump = new Pump(response, subscriber);
      subscriber.onSubscribe(pump);
      handedOver = true;
      try {
        pumps.execute(pump);
      } catch (RejectedExecutionException e) {
        pump.cancel();
        throw new IOException("The transport is closed", e);
      }
      try {
        T result = subscriber.getBody().toCompletableFuture().get();
        return new Answer<>(request, view, result);
      } catch (ExecutionException e) {
        pump.cancel();
        if (e.getCause() instanceof IOException io) {
          throw io;
        }
        throw new IOException(e.getCause());
      } catch (InterruptedException e) {
        pump.cancel();
        throw e;
      }
    } finally {
      if (!handedOver) {
        abort(response);
      }
    }
  }

  @Override
  public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
    return sendAsync(request, handler, null);
  }

  @Override
  public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                          HttpResponse.BodyHandler<T> handler,
                                                          HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
    return CompletableFuture.supplyAsync(() -> {
      try {
        return send(request, handler);
      } catch (IOException e) {
        throw new CompletionException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new CompletionException(e);
      }
    }, pumps);
  }

  @Override
  public void close() {
    pumps.shutdownNow();
    deadlines.shutdownNow();
    client.close(CloseMode.GRACEFUL);
  }

  @Override
  public Optional<CookieHandler> cookieHandler() {
    return Optional.empty();
  }

  @Override
  public Optional<Duration> connectTimeout() {
    return Optional.of(connectTimeout);
  }

  @Override
  public Redirect followRedirects() {
    return Redirect.NEVER;
  }

  @Override
  public Optional<ProxySelector> proxy() {
    return Optional.of(proxySelector);
  }

  @Override
  public SSLContext sslContext() {
    return defaultSslContext();
  }

  @Override
  public SSLParameters sslParameters() {
    return new SSLParameters();
  }

  @Override
  public Optional<Authenticator> authenticator() {
    return Optional.empty();
  }

  @Override
  public Version version() {
    return Version.HTTP_1_1;
  }

  @Override
  public Optional<Executor> executor() {
    return Optional.of(pumps);
  }

  /**
   * Sends a request and answers once its headers are in, within one deadline
   * when the request has a timeout: the wait for a connection from the pool,
   * the connection and the headers all count, and the request is cancelled
   * when it runs out. A send on a closed transport fails as an
   * {@link IOException}.
   */
  private ClassicHttpResponse open(HttpUriRequestBase upstream, Duration timeout) throws IOException {
    AtomicInteger state = new AtomicInteger(PENDING);
    ScheduledFuture<?> timer = null;
    ClassicHttpResponse response;
    try {
      if (timeout != null) {
        timer = deadlines.schedule(() -> {
          if (state.compareAndSet(PENDING, EXPIRED)) {
            upstream.cancel();
          }
        }, timeout.toNanos(), TimeUnit.NANOSECONDS);
      }
      SEND_STATE.set(state);
      response = client.executeOpen(null, upstream, null);
    } catch (IOException | RuntimeException e) {
      if (!state.compareAndSet(PENDING, DONE)) {
        throw new HttpTimeoutException("The request timed out");
      }
      if (e instanceof RejectedExecutionException || e instanceof IllegalStateException) {
        throw new IOException("The transport is closed", e);
      }
      throw e;
    } finally {
      SEND_STATE.remove();
      if (timer != null) {
        timer.cancel(false);
      }
    }
    if (!state.compareAndSet(PENDING, DONE)) {
      // the deadline ran out as the headers came in
      abort(response);
      throw new HttpTimeoutException("The request timed out");
    }
    return response;
  }

  private static ScheduledExecutorService newDeadlines() {
    ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
      Thread thread = new Thread(runnable, "caldav-deadline");
      thread.setDaemon(true);
      return thread;
    });
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }

  /**
   * The JVM's default TLS context, so that its trust store and, when set, its
   * client key store apply as they do to the JDK client.
   */
  private static SSLContext defaultSslContext() {
    try {
      return SSLContext.getDefault();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Opens the socket of a connection for the send the thread runs, as the
   * connection manager does, but one that dials nothing once the send's
   * deadline has run out.
   * <p>
   * The socket that dials the request's HTTP proxy connects directly, never
   * through the JVM's SOCKS proxy.
   *
   * @param socksProxy the SOCKS proxy of the route, if any
   * @return the socket, not connected yet
   */
  static Socket openSocket(Proxy socksProxy) {
    AtomicInteger state = SEND_STATE.get();
    BooleanSupplier expired = () -> state != null && state.get() == EXPIRED;
    if (socksProxy != null) {
      return new DeadlineSocket(socksProxy, expired);
    }
    return GuardedConnectionOperator.dialsHttpProxy() ? new DeadlineSocket(Proxy.NO_PROXY, expired) : new DeadlineSocket(expired);
  }

  /**
   * Aborts a connection: nothing more is read, and a read that waits on the
   * server ends.
   */
  static void abort(ClassicHttpResponse response) {
    if (response instanceof ModalCloseable modal) {
      modal.close(CloseMode.IMMEDIATE);
    } else {
      try {
        response.close();
      } catch (IOException e) {
        // the connection is dropped either way
      }
    }
  }

  /**
   * Headers the connection layer writes itself.
   */
  private static boolean isManaged(String name) {
    return "host".equalsIgnoreCase(name) || "content-length".equalsIgnoreCase(name) || "connection".equalsIgnoreCase(name)
           || "transfer-encoding".equalsIgnoreCase(name);
  }

  /**
   * The bytes of a request's body, null when it has no publisher. Only in-memory
   * publishers are used by the CalDAV clients, and they publish synchronously.
   */
  private static byte[] bodyOf(HttpRequest request) throws IOException, InterruptedException {
    Optional<HttpRequest.BodyPublisher> publisher = request.bodyPublisher();
    if (publisher.isEmpty()) {
      return null;
    }
    CompletableFuture<byte[]> bytes = new CompletableFuture<>();
    publisher.get().subscribe(new Flow.Subscriber<ByteBuffer>() {
      private final ByteArrayOutputStream out = new ByteArrayOutputStream();

      @Override
      public void onSubscribe(Flow.Subscription subscription) {
        subscription.request(Long.MAX_VALUE);
      }

      @Override
      public void onNext(ByteBuffer item) {
        byte[] chunk = new byte[item.remaining()];
        item.get(chunk);
        out.writeBytes(chunk);
      }

      @Override
      public void onError(Throwable throwable) {
        bytes.completeExceptionally(throwable);
      }

      @Override
      public void onComplete() {
        bytes.complete(out.toByteArray());
      }
    });
    try {
      byte[] body = bytes.get(30, TimeUnit.SECONDS);
      return body;
    } catch (ExecutionException | TimeoutException e) {
      throw new IOException("The request body could not be read", e);
    }
  }

  private static boolean isCanonicalDottedQuad(String[] parts) {
    if (parts.length != 4) {
      return false;
    }
    for (String part : parts) {
      if (!CANONICAL_PART.matcher(part).matches() || Integer.parseInt(part) > 255) {
        return false;
      }
    }
    return true;
  }

}
