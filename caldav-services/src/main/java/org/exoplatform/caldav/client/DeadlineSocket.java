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
import java.io.InterruptedIOException;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.function.BooleanSupplier;

/**
 * A socket that refuses to connect once the deadline of its send has run
 * out. The connection manager binds the connection to the socket before it
 * connects it, so a deadline that runs out later closes the socket through
 * the cancelled connection; one that ran out before, during the name lookup
 * or while another address of the host was dialled, is seen here.
 */
class DeadlineSocket extends Socket {

  private final BooleanSupplier expired;

  DeadlineSocket(BooleanSupplier expired) {
    this.expired = expired;
  }

  DeadlineSocket(Proxy socksProxy, BooleanSupplier expired) {
    super(socksProxy);
    this.expired = expired;
  }

  @Override
  public void connect(SocketAddress endpoint, int timeout) throws IOException {
    if (expired.getAsBoolean()) {
      close();
      throw new InterruptedIOException("The request timed out before " + endpoint + " was dialled");
    }
    super.connect(endpoint, timeout);
  }

}
