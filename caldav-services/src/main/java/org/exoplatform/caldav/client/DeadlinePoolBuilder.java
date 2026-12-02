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

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.URIScheme;
import org.apache.hc.core5.http.config.RegistryBuilder;

/**
 * The pool builder whose connections open their sockets with
 * {@link GuardedHttpClient#openSocket}, and otherwise connect as the default
 * builder's do, with the name resolver and the TLS strategy set on it.
 */
class DeadlinePoolBuilder extends PoolingHttpClientConnectionManagerBuilder {

  @Override
  protected HttpClientConnectionOperator createConnectionOperator(SchemePortResolver schemePortResolver,
                                                                  DnsResolver dnsResolver,
                                                                  TlsSocketStrategy tlsSocketStrategy) {
    return new DefaultHttpClientConnectionOperator(GuardedHttpClient::openSocket,
                                                   schemePortResolver,
                                                   dnsResolver,
                                                   RegistryBuilder.<TlsSocketStrategy> create()
                                                                  .register(URIScheme.HTTPS.id, tlsSocketStrategy)
                                                                  .build());
  }

}
