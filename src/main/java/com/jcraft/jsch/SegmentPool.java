/*
 * Copyright (c) 2026 TelksBr. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted
 * provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this list of conditions
 * and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice, this list of
 * conditions and the following disclaimer in the documentation and/or other materials provided with
 * the distribution.
 *
 * 3. The names of the authors may not be used to endorse or promote products derived from this
 * software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED ``AS IS'' AND ANY EXPRESSED OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
 * LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED
 * TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT
 * LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.jcraft.jsch;

import java.util.ArrayDeque;

/**
 * Bounded per-session pool of 32 KiB receive segments to reduce GC churn across short-lived
 * direct-tcpip tunnels and high-rate download bursts.
 */
final class SegmentPool {
  static final long DEFAULT_LIMIT_BYTES = 4L * 1024 * 1024;

  private final int maxSegments;
  private final ArrayDeque<byte[]> segments = new ArrayDeque<>();

  SegmentPool(long limitBytes) {
    this.maxSegments = limitBytes <= 0 ? 0
        : (int) Math.min(Integer.MAX_VALUE, limitBytes / ChannelReceiveBuffer.SEGMENT);
  }

  byte[] acquire() {
    if (maxSegments > 0) {
      synchronized (segments) {
        byte[] reused = segments.pollFirst();
        if (reused != null) {
          return reused;
        }
      }
    }
    return new byte[ChannelReceiveBuffer.SEGMENT];
  }

  void release(byte[] segment) {
    if (maxSegments <= 0 || segment == null || segment.length != ChannelReceiveBuffer.SEGMENT) {
      return;
    }
    synchronized (segments) {
      if (segments.size() < maxSegments) {
        segments.addFirst(segment);
      }
    }
  }

  int pooledCount() {
    synchronized (segments) {
      return segments.size();
    }
  }

  long pooledBytes() {
    return (long) pooledCount() * ChannelReceiveBuffer.SEGMENT;
  }

  void clear() {
    synchronized (segments) {
      segments.clear();
    }
  }
}
