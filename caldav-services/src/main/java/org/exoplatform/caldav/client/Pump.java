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
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Flow;
import java.net.http.HttpResponse;

import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpEntity;

/**
 * Feeds a body handler's subscriber from the answer's stream, one buffer for
 * each unit of demand; cancelling it aborts the connection, which also frees
 * a read that waits on the server.
 */
final class Pump implements Flow.Subscription, Runnable {

  private static final int BUFFER_SIZE = 8192;

  private final ClassicHttpResponse                      response;

  private final HttpResponse.BodySubscriber<?>           subscriber;

  private final Object                                   lock      = new Object();

  private long                                           demand;

  private boolean                                        cancelled;

  Pump(ClassicHttpResponse response, HttpResponse.BodySubscriber<?> subscriber) {
    this.response = response;
    this.subscriber = subscriber;
  }

  @Override
  public void request(long n) {
    if (n <= 0) {
      cancel();
      subscriber.onError(new IllegalArgumentException("non-positive request"));
      return;
    }
    synchronized (lock) {
      demand = demand + n < 0 ? Long.MAX_VALUE : demand + n;
      lock.notifyAll();
    }
  }

  @Override
  public void cancel() {
    synchronized (lock) {
      cancelled = true;
      lock.notifyAll();
    }
    GuardedHttpClient.abort(response);
  }

  @Override
  public void run() {
    try {
      HttpEntity entity = response.getEntity();
      if (entity != null) {
        try (InputStream in = entity.getContent()) {
          byte[] buffer = new byte[BUFFER_SIZE];
          while (awaitDemand()) {
            int read = in.read(buffer);
            if (read < 0) {
              break;
            }
            subscriber.onNext(List.of(ByteBuffer.wrap(Arrays.copyOf(buffer, read))));
          }
        }
      }
      if (!isCancelled()) {
        response.close();
        subscriber.onComplete();
      }
    } catch (IOException | InterruptedException e) {
      if (!isCancelled()) {
        GuardedHttpClient.abort(response);
        subscriber.onError(e);
      }
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private boolean awaitDemand() throws InterruptedException {
    synchronized (lock) {
      while (demand == 0 && !cancelled) {
        lock.wait();
      }
      if (cancelled) {
        return false;
      }
      if (demand != Long.MAX_VALUE) {
        demand--;
      }
      return true;
    }
  }

  private boolean isCancelled() {
    synchronized (lock) {
      return cancelled;
    }
  }

}
