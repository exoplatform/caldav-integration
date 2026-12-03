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
import java.net.ProxySelector;
import java.net.UnknownHostException;
import java.util.Set;

import org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.protocol.HttpContext;

import io.meeds.commons.http.HostResolver;
import io.meeds.commons.http.RefusedAddressException;
import io.meeds.commons.http.SafeAddressGuard;

/**
 * The route of a request: through the proxy the JVM's proxy selector names for
 * it, else direct. Through a proxy, the proxy resolves and dials the server, so
 * the server's name is judged here, before the request leaves (unless any
 * address is allowed or the host is one the settings exempt, which a name only
 * the proxy resolves needs: then it is not looked up), and the proxy,
 * which an administrator configured, is dialled at the address the system
 * lookup gives. A direct connection is judged by the resolver of the
 * connection manager. The proxy chosen is recorded in the request's context,
 * so that the socket dialling it connects directly.
 */
final class GuardedRoutePlanner extends SystemDefaultRoutePlanner {

  /**
   * The context attribute holding the HTTP proxy chosen for the request,
   * absent for a direct route.
   */
  static final String            PROXY_ATTRIBUTE = GuardedRoutePlanner.class.getName() + ".proxy";

  private final SafeAddressGuard guard;

  private final boolean          allowPrivateAddresses;

  private final Set<String>      exemptHosts;

  private final HostResolver     lookup;

  GuardedRoutePlanner(ProxySelector proxySelector,
                      SafeAddressGuard guard,
                      boolean allowPrivateAddresses,
                      Set<String> exemptHosts,
                      HostResolver lookup) {
    super(proxySelector);
    this.guard = guard;
    this.allowPrivateAddresses = allowPrivateAddresses;
    this.exemptHosts = exemptHosts;
    this.lookup = lookup;
  }

  @Override
  protected HttpHost determineProxy(HttpHost target, HttpContext context) throws HttpException {
    HttpHost proxy = judgedProxy(target, context);
    if (context != null) {
      if (proxy == null) {
        context.removeAttribute(PROXY_ATTRIBUTE);
      } else {
        context.setAttribute(PROXY_ATTRIBUTE, proxy);
      }
    }
    return proxy;
  }

  private HttpHost judgedProxy(HttpHost target, HttpContext context) throws HttpException {
    HttpHost proxy = super.determineProxy(target, context);
    if (proxy == null) {
      return null;
    }
    String host = GuardedHttpClient.normalizeHost(target.getHostName());
    // with every address allowed, or for an allowed host, nothing is looked up:
    // the name may be one only the proxy resolves
    if (!allowPrivateAddresses && !exemptHosts.contains(host)) {
      // a proxy may read such a host as another address than the JVM does, so
      // the address judged here would not be the one it dials
      if (GuardedHttpClient.isNonCanonicalIpv4Literal(host)) {
        throw new HttpException("The CalDAV server " + host + " is a numeric address written in a non-canonical form, which the "
            + "proxy may read as another address than the platform does; write it as four decimal numbers from 0 to 255, "
            + "without leading zeros");
      }
      try {
        guard.resolveAllowed(host);
      } catch (RefusedAddressException e) {
        throw new HttpException("The CalDAV server " + host + " points at an address the platform may not reach", e);
      } catch (UnknownHostException e) {
        throw new HttpException("The CalDAV server " + host + " does not resolve on this server, so it cannot be checked before "
            + "the proxy; list it in " + HttpCalDavClient.ALLOWED_HOSTS_PROPERTY + " to send it to the proxy unchecked", e);
      }
    }
    if (proxy.getAddress() != null) {
      return proxy;
    }
    try {
      InetAddress[] addresses = lookup.resolve(proxy.getHostName());
      return new HttpHost(proxy.getSchemeName(), addresses[0], proxy.getHostName(), proxy.getPort());
    } catch (UnknownHostException e) {
      throw new HttpException("The proxy " + proxy.toHostString() + " does not resolve", e);
    }
  }

}
