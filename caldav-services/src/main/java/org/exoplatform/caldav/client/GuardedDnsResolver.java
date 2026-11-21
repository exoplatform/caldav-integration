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
import java.net.UnknownHostException;
import java.util.Set;

import org.apache.hc.client5.http.DnsResolver;

import io.meeds.commons.http.HostResolver;
import io.meeds.commons.http.SafeAddressGuard;

/**
 * The resolver of the connection manager: the guard's answer for every host,
 * the system lookup for the hosts an administrator exempted.
 */
final class GuardedDnsResolver implements DnsResolver {

  private final SafeAddressGuard guard;

  private final Set<String>      exemptHosts;

  private final HostResolver     lookup;

  GuardedDnsResolver(SafeAddressGuard guard, Set<String> exemptHosts, HostResolver lookup) {
    this.guard = guard;
    this.exemptHosts = exemptHosts;
    this.lookup = lookup;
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

}
