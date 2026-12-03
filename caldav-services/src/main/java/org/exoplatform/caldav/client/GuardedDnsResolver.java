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

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Set;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.core5.net.InetAddressUtils;

import io.meeds.commons.http.HostResolver;
import io.meeds.commons.http.SafeAddressGuard;

/**
 * The resolver of the connection manager: the guard's answer for every host,
 * the system lookup for the hosts an administrator exempted. A host the guard
 * does not judge (every address allowed, or a host the settings exempt) that
 * does not resolve here, and that the JVM's sockets send to a SOCKS proxy, is
 * handed to the socket by name: a SOCKS 5 proxy resolves and dials it, as an
 * HTTP proxy does, so a name only the proxy resolves is reached. A SOCKS 4
 * proxy takes no name, so the JVM refuses such a host before dialling it.
 */
final class GuardedDnsResolver implements DnsResolver {

  private final SafeAddressGuard guard;

  private final boolean          allowPrivateAddresses;

  private final Set<String>      exemptHosts;

  private final HostResolver     lookup;

  private final ProxySelector    proxySelector;

  GuardedDnsResolver(SafeAddressGuard guard,
                     boolean allowPrivateAddresses,
                     Set<String> exemptHosts,
                     HostResolver lookup,
                     ProxySelector proxySelector) {
    this.guard = guard;
    this.allowPrivateAddresses = allowPrivateAddresses;
    this.exemptHosts = exemptHosts;
    this.lookup = lookup;
    this.proxySelector = proxySelector;
  }

  @Override
  public List<InetSocketAddress> resolve(String host, int port) throws UnknownHostException {
    try {
      return DnsResolver.super.resolve(host, port);
    } catch (UnknownHostException e) {
      String normalized = GuardedHttpClient.normalizeHost(host);
      if ((allowPrivateAddresses || exemptHosts.contains(normalized)) && isSentToSocksProxy(normalized, port)) {
        return List.of(InetSocketAddress.createUnresolved(normalized, port));
      }
      throw e;
    }
  }

  @Override
  public InetAddress[] resolve(String host) throws UnknownHostException {
    String normalized = GuardedHttpClient.normalizeHost(host);
    if (exemptHosts.contains(normalized)) {
      return lookup.resolve(normalized);
    }
    return guard.resolveAllowed(normalized);
  }

  @Override
  public String resolveCanonicalHostname(String host) throws UnknownHostException {
    resolve(host);
    return host;
  }

  /**
   * Whether a socket connecting to the host goes through a SOCKS proxy: the
   * first proxy the selector names for {@code socket://host:port}, the one the
   * JVM's socket dials. An IP address literal is never handed over by name.
   */
  private boolean isSentToSocksProxy(String host, int port) {
    if (InetAddressUtils.isIPv4(host) || InetAddressUtils.isIPv6(host)) {
      return false;
    }
    try {
      List<Proxy> proxies = proxySelector.select(new URI("socket", null, host, port, null, null, null));
      return proxies != null && !proxies.isEmpty() && proxies.get(0).type() == Proxy.Type.SOCKS;
    } catch (URISyntaxException | IllegalArgumentException e) {
      return false;
    }
  }

}
