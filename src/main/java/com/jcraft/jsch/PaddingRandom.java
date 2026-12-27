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

import java.util.Arrays;

/**
 * Per-session buffered padding source. Refills in 4 KiB chunks from the configured {@link Random}
 * to avoid per-packet {@code SecureRandom} calls and global monitor contention.
 */
final class PaddingRandom implements Random {
  static final int BLOCK_SIZE = 4096;

  private final Random source;
  private final byte[] pool = new byte[BLOCK_SIZE];
  private int offset = BLOCK_SIZE;

  PaddingRandom(Random source) {
    this.source = source;
  }

  Random source() {
    return source;
  }

  @Override
  public void fill(byte[] foo, int start, int len) {
    int remaining = len;
    int pos = start;
    while (remaining > 0) {
      int available = pool.length - offset;
      if (available == 0) {
        synchronized (source) {
          source.fill(pool, 0, pool.length);
        }
        offset = 0;
        available = pool.length;
      }
      int chunk = Math.min(remaining, available);
      System.arraycopy(pool, offset, foo, pos, chunk);
      offset += chunk;
      pos += chunk;
      remaining -= chunk;
    }
  }

  void clear() {
    Arrays.fill(pool, (byte) 0);
    offset = pool.length;
  }
}
