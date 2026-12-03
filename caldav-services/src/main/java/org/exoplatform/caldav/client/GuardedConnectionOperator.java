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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.io.DetachedSocketFactory;
import org.apache.hc.client5.http.io.ManagedHttpClientConnection;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.config.Lookup;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.net.NamedEndpoint;
import org.apache.hc.core5.util.Timeout;

/**
 * The connection operator that tells the socket it opens whether it dials the
 * HTTP proxy the route planner chose for the request: that socket connects
 * directly, never through the JVM's SOCKS proxy, as the JDK's HTTP clients
 * dial an HTTP proxy.
 */
final class GuardedConnectionOperator extends DefaultHttpClientConnectionOperator {

  private static final ThreadLocal<Boolean> DIALS_HTTP_PROXY = new ThreadLocal<>();

  GuardedConnectionOperator(DetachedSocketFactory socketFactory,
                            SchemePortResolver schemePortResolver,
                            DnsResolver dnsResolver,
                            Lookup<TlsSocketStrategy> tlsSocketStrategyLookup) {
    super(socketFactory, schemePortResolver, dnsResolver, tlsSocketStrategyLookup);
  }

  /**
   * @return whether the connection this thread opens dials the request's HTTP
   *         proxy
   */
  static boolean dialsHttpProxy() {
    return Boolean.TRUE.equals(DIALS_HTTP_PROXY.get());
  }

  @Override
  public void connect(ManagedHttpClientConnection connection,
                      HttpHost endpointHost,
                      NamedEndpoint endpointName,
                      Path unixDomainSocket,
                      InetSocketAddress localAddress,
                      Timeout connectTimeout,
                      SocketConfig socketConfig,
                      Object attachment,
                      HttpContext context) throws IOException {
    Object proxy = context == null ? null : context.getAttribute(GuardedRoutePlanner.PROXY_ATTRIBUTE);
    DIALS_HTTP_PROXY.set(endpointHost.equals(proxy));
    try {
      super.connect(connection,
                    endpointHost,
                    endpointName,
                    unixDomainSocket,
                    localAddress,
                    connectTimeout,
                    socketConfig,
                    attachment,
                    context);
    } finally {
      DIALS_HTTP_PROXY.remove();
    }
  }

}
