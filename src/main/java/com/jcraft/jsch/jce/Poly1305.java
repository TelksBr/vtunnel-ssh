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

package com.jcraft.jsch.jce;

import java.util.Arrays;

/**
 * Zero-allocation RFC 7539 / DJB Poly1305 MAC using 26-bit limbs (Donna-style), avoiding any
 * mandatory BouncyCastle dependency for {@link ChaCha20Poly1305}.
 */
final class Poly1305 {
  private int r0, r1, r2, r3, r4;
  private int s1, s2, s3, s4;
  private int k0, k1, k2, k3;
  private int h0, h1, h2, h3, h4;
  private final byte[] block = new byte[16];
  private int blockOffset;

  void init(byte[] key, int offset) {
    int t0 = le32(key, offset);
    int t1 = le32(key, offset + 4);
    int t2 = le32(key, offset + 8);
    int t3 = le32(key, offset + 12);

    r0 = t0 & 0x03ffffff;
    r1 = ((t0 >>> 26) | (t1 << 6)) & 0x03ffff03;
    r2 = ((t1 >>> 20) | (t2 << 12)) & 0x03ffc0ff;
    r3 = ((t2 >>> 14) | (t3 << 18)) & 0x03f03fff;
    r4 = (t3 >>> 8) & 0x000fffff;

    s1 = r1 * 5;
    s2 = r2 * 5;
    s3 = r3 * 5;
    s4 = r4 * 5;

    k0 = le32(key, offset + 16);
    k1 = le32(key, offset + 20);
    k2 = le32(key, offset + 24);
    k3 = le32(key, offset + 28);

    h0 = h1 = h2 = h3 = h4 = 0;
    blockOffset = 0;
  }

  void update(byte[] in, int offset, int len) {
    int pos = offset;
    int rem = len;
    if (blockOffset > 0) {
      int take = Math.min(16 - blockOffset, rem);
      System.arraycopy(in, pos, block, blockOffset, take);
      blockOffset += take;
      pos += take;
      rem -= take;
      if (blockOffset == 16) {
        processBlock(block, 0, true);
        blockOffset = 0;
      }
    }
    while (rem >= 16) {
      processBlock(in, pos, true);
      pos += 16;
      rem -= 16;
    }
    if (rem > 0) {
      System.arraycopy(in, pos, block, 0, rem);
      blockOffset = rem;
    }
  }

  void doFinal(byte[] out, int offset) {
    if (blockOffset > 0) {
      block[blockOffset] = 1;
      for (int i = blockOffset + 1; i < 16; i++) {
        block[i] = 0;
      }
      processBlock(block, 0, false);
      blockOffset = 0;
    }

    int c = h0 >>> 26;
    h0 &= 0x03ffffff;
    h1 += c;
    c = h1 >>> 26;
    h1 &= 0x03ffffff;
    h2 += c;
    c = h2 >>> 26;
    h2 &= 0x03ffffff;
    h3 += c;
    c = h3 >>> 26;
    h3 &= 0x03ffffff;
    h4 += c;
    c = h4 >>> 26;
    h4 &= 0x03ffffff;
    h0 += c * 5;
    c = h0 >>> 26;
    h0 &= 0x03ffffff;
    h1 += c;

    int g0 = h0 + 5;
    c = g0 >>> 26;
    g0 &= 0x03ffffff;
    int g1 = h1 + c;
    c = g1 >>> 26;
    g1 &= 0x03ffffff;
    int g2 = h2 + c;
    c = g2 >>> 26;
    g2 &= 0x03ffffff;
    int g3 = h3 + c;
    c = g3 >>> 26;
    g3 &= 0x03ffffff;
    int g4 = h4 + c - (1 << 26);

    int mask = (g4 >>> 31) - 1;
    g0 &= mask;
    g1 &= mask;
    g2 &= mask;
    g3 &= mask;
    g4 &= mask;
    mask = ~mask;
    h0 = (h0 & mask) | g0;
    h1 = (h1 & mask) | g1;
    h2 = (h2 & mask) | g2;
    h3 = (h3 & mask) | g3;
    h4 = (h4 & mask) | g4;

    long f0 = ((h0 | (h1 << 26)) & 0xffffffffL) + (k0 & 0xffffffffL);
    long f1 = (((h1 >>> 6) | (h2 << 20)) & 0xffffffffL) + (k1 & 0xffffffffL) + (f0 >>> 32);
    long f2 = (((h2 >>> 12) | (h3 << 14)) & 0xffffffffL) + (k2 & 0xffffffffL) + (f1 >>> 32);
    long f3 = (((h3 >>> 18) | (h4 << 8)) & 0xffffffffL) + (k3 & 0xffffffffL) + (f2 >>> 32);

    putLe32((int) f0, out, offset);
    putLe32((int) f1, out, offset + 4);
    putLe32((int) f2, out, offset + 8);
    putLe32((int) f3, out, offset + 12);

    Arrays.fill(block, (byte) 0);
    h0 = h1 = h2 = h3 = h4 = 0;
  }

  private void processBlock(byte[] buf, int off, boolean fullBlock) {
    int t0 = le32(buf, off);
    int t1 = le32(buf, off + 4);
    int t2 = le32(buf, off + 8);
    int t3 = le32(buf, off + 12);

    h0 += t0 & 0x03ffffff;
    h1 += ((t0 >>> 26) | (t1 << 6)) & 0x03ffffff;
    h2 += ((t1 >>> 20) | (t2 << 12)) & 0x03ffffff;
    h3 += ((t2 >>> 14) | (t3 << 18)) & 0x03ffffff;
    h4 += (t3 >>> 8) | (fullBlock ? (1 << 24) : 0);

    long d0 = mul(h0, r0) + mul(h1, s4) + mul(h2, s3) + mul(h3, s2) + mul(h4, s1);
    long d1 = mul(h0, r1) + mul(h1, r0) + mul(h2, s4) + mul(h3, s3) + mul(h4, s2);
    long d2 = mul(h0, r2) + mul(h1, r1) + mul(h2, r0) + mul(h3, s4) + mul(h4, s3);
    long d3 = mul(h0, r3) + mul(h1, r2) + mul(h2, r1) + mul(h3, r0) + mul(h4, s4);
    long d4 = mul(h0, r4) + mul(h1, r3) + mul(h2, r2) + mul(h3, r1) + mul(h4, r0);

    long c = d0 >>> 26;
    h0 = (int) d0 & 0x03ffffff;
    d1 += c;
    c = d1 >>> 26;
    h1 = (int) d1 & 0x03ffffff;
    d2 += c;
    c = d2 >>> 26;
    h2 = (int) d2 & 0x03ffffff;
    d3 += c;
    c = d3 >>> 26;
    h3 = (int) d3 & 0x03ffffff;
    d4 += c;
    c = d4 >>> 26;
    h4 = (int) d4 & 0x03ffffff;
    h0 += (int) (c * 5);
    c = h0 >>> 26;
    h0 &= 0x03ffffff;
    h1 += (int) c;
  }

  private static long mul(int a, int b) {
    return (a & 0xffffffffL) * b;
  }

  private static int le32(byte[] b, int off) {
    return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8) | ((b[off + 2] & 0xff) << 16)
        | ((b[off + 3] & 0xff) << 24);
  }

  private static void putLe32(int v, byte[] b, int off) {
    b[off] = (byte) v;
    b[off + 1] = (byte) (v >>> 8);
    b[off + 2] = (byte) (v >>> 16);
    b[off + 3] = (byte) (v >>> 24);
  }
}
