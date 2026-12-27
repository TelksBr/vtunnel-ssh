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

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.lang.reflect.Constructor;
import java.security.spec.AlgorithmParameterSpec;
import java.util.Arrays;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * OpenSSH {@code chacha20-poly1305@openssh.com} backed by native JCE / Android Conscrypt
 * {@code ChaCha20} (RFC 8439 counter=0 with 4-byte zero prefix matching OpenSSH's 64-bit nonce) and
 * zero-allocation {@link Poly1305}. Automatically detects whether the runtime's {@code ChaCha20}
 * provider expects {@link IvParameterSpec} (Android Conscrypt) or {@code ChaCha20ParameterSpec}
 * (OpenJDK 11+) via a startup self-test against OpenSSH's ChaCha20 block-0 keystream, and falls
 * back to {@link com.jcraft.jsch.bc.ChaCha20Poly1305} when native JCE {@code ChaCha20} is
 * unavailable (e.g. Java 8 or Android API 25-27).
 */
public class ChaCha20Poly1305 implements com.jcraft.jsch.Cipher {
  private static final int IV_SIZE = 8;
  private static final int KEY_SIZE = 64;
  private static final int TAG_SIZE = 16;

  private static final int PARAM_MODE_NONE = 0;
  private static final int PARAM_MODE_IV_SPEC = 1;
  private static final int PARAM_MODE_CHACHA20_SPEC = 2;

  // Expected first 8 bytes of DJB/OpenSSH ChaCha20(key=00..1f, nonce8=00..01, counter=0),
  // verified against com.jcraft.jsch.bc.ChaChaEngine.
  private static final byte[] SELF_TEST_EXPECTED = {(byte) 0x01, (byte) 0x23, (byte) 0xb9,
      (byte) 0xe1, (byte) 0x1a, (byte) 0xfa, (byte) 0x89, (byte) 0xa6};

  private static final Constructor<? extends AlgorithmParameterSpec> CHACHA20_SPEC_CTOR =
      resolveSpecConstructor();
  private static final int PARAM_MODE = detectParamMode();
  private static final boolean NATIVE_JCE_AVAILABLE = PARAM_MODE != PARAM_MODE_NONE;

  private final boolean forceFallback;
  private com.jcraft.jsch.Cipher fallback;

  private Cipher headerCipher;
  private Cipher mainCipher;
  private SecretKeySpec headerKeySpec;
  private SecretKeySpec mainKeySpec;
  private int jceMode;
  private int sshMode;
  private Poly1305 poly1305;

  private final byte[] nonce12 = new byte[12];
  private final byte[] polyKey = new byte[64];
  private final byte[] expectedTag = new byte[TAG_SIZE];

  public ChaCha20Poly1305() {
    this(false);
  }

  private ChaCha20Poly1305(boolean forceFallback) {
    this.forceFallback = forceFallback;
  }

  static ChaCha20Poly1305 createWithFallbackOnly() {
    return new ChaCha20Poly1305(true);
  }

  public static boolean isNativeJceAvailable() {
    return NATIVE_JCE_AVAILABLE;
  }

  @SuppressForbiddenApi("jdk-reflection")
  private static Constructor<? extends AlgorithmParameterSpec> resolveSpecConstructor() {
    try {
      Class<? extends AlgorithmParameterSpec> cls =
          Class.forName("javax.crypto.spec.ChaCha20ParameterSpec")
              .asSubclass(AlgorithmParameterSpec.class);
      return cls.getConstructor(byte[].class, int.class);
    } catch (Throwable ignored) {
      return null;
    }
  }

  @SuppressForbiddenApi("jdk-reflection")
  private static AlgorithmParameterSpec newChaCha20Spec(byte[] nonce12, int counter)
      throws Exception {
    return CHACHA20_SPEC_CTOR.newInstance(nonce12, counter);
  }

  private static int detectParamMode() {
    byte[] key = new byte[32];
    for (int i = 0; i < key.length; i++) {
      key[i] = (byte) i;
    }
    byte[] nonce = new byte[12];
    nonce[11] = 1;
    // Prefer IvParameterSpec first (Android Conscrypt AndroidOpenSSL: counter=0, zero reflection).
    if (matchesSelfTest(key, new IvParameterSpec(nonce))) {
      return PARAM_MODE_IV_SPEC;
    }
    if (CHACHA20_SPEC_CTOR != null) {
      try {
        if (matchesSelfTest(key, newChaCha20Spec(nonce, 0))) {
          return PARAM_MODE_CHACHA20_SPEC;
        }
      } catch (Throwable ignored) {
        // Fall through to BC fallback.
      }
    }
    return PARAM_MODE_NONE;
  }

  private static boolean matchesSelfTest(byte[] key, AlgorithmParameterSpec spec) {
    try {
      byte[] out = new byte[64];
      Cipher cipher = Cipher.getInstance("ChaCha20");
      cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), spec);
      cipher.doFinal(out, 0, out.length, out, 0);
      for (int i = 0; i < SELF_TEST_EXPECTED.length; i++) {
        if (out[i] != SELF_TEST_EXPECTED[i]) {
          return false;
        }
      }
      return true;
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static AlgorithmParameterSpec createPacketSpec(byte[] nonce12) throws Exception {
    if (PARAM_MODE == PARAM_MODE_IV_SPEC) {
      return new IvParameterSpec(nonce12);
    }
    return newChaCha20Spec(nonce12, 0);
  }

  @SuppressForbiddenApi("jdk-reflection")
  private static com.jcraft.jsch.Cipher instantiateBcFallback() throws Exception {
    return Class.forName("com.jcraft.jsch.bc.ChaCha20Poly1305")
        .asSubclass(com.jcraft.jsch.Cipher.class).getDeclaredConstructor().newInstance();
  }

  @Override
  public int getIVSize() {
    return IV_SIZE;
  }

  @Override
  public int getBlockSize() {
    return KEY_SIZE;
  }

  @Override
  public int getTagSize() {
    return TAG_SIZE;
  }

  @Override
  public void init(int mode, byte[] key, byte[] iv) throws Exception {
    if (forceFallback || !NATIVE_JCE_AVAILABLE) {
      fallback = instantiateBcFallback();
      fallback.init(mode, key, iv);
      return;
    }
    if (key.length > KEY_SIZE) {
      byte[] tmp = new byte[KEY_SIZE];
      System.arraycopy(key, 0, tmp, 0, KEY_SIZE);
      key = tmp;
    }
    byte[] k1 = new byte[32];
    byte[] k2 = new byte[32];
    System.arraycopy(key, 32, k1, 0, 32);
    System.arraycopy(key, 0, k2, 0, 32);
    this.sshMode = mode;
    this.jceMode = (mode == ENCRYPT_MODE) ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE;
    try {
      headerKeySpec = new SecretKeySpec(k1, "ChaCha20");
      mainKeySpec = new SecretKeySpec(k2, "ChaCha20");
      headerCipher = Cipher.getInstance("ChaCha20");
      mainCipher = Cipher.getInstance("ChaCha20");
      poly1305 = new Poly1305();
    } catch (Exception e) {
      headerCipher = null;
      mainCipher = null;
      headerKeySpec = null;
      mainKeySpec = null;
      poly1305 = null;
      throw e;
    } finally {
      Arrays.fill(k1, (byte) 0);
      Arrays.fill(k2, (byte) 0);
    }
  }

  @Override
  public void update(int seq) throws Exception {
    if (fallback != null) {
      fallback.update(seq);
      return;
    }
    // Map OpenSSH 64-bit nonce (signed int sign-extended to 64-bit matching bc.ChaCha20Poly1305)
    // onto IETF 96-bit nonce with leading 4 zero bytes (= DJB counter_hi = 0).
    long seq64 = seq;
    nonce12[0] = 0;
    nonce12[1] = 0;
    nonce12[2] = 0;
    nonce12[3] = 0;
    nonce12[4] = (byte) (seq64 >>> 56);
    nonce12[5] = (byte) (seq64 >>> 48);
    nonce12[6] = (byte) (seq64 >>> 40);
    nonce12[7] = (byte) (seq64 >>> 32);
    nonce12[8] = (byte) (seq64 >>> 24);
    nonce12[9] = (byte) (seq64 >>> 16);
    nonce12[10] = (byte) (seq64 >>> 8);
    nonce12[11] = (byte) seq64;

    AlgorithmParameterSpec spec0 = createPacketSpec(nonce12);
    headerCipher.init(jceMode, headerKeySpec, spec0);
    mainCipher.init(jceMode, mainKeySpec, spec0);

    // Process 64 zero bytes so block 0 yields the Poly1305 one-time key and advances counter 0->1.
    Arrays.fill(polyKey, (byte) 0);
    mainCipher.update(polyKey, 0, polyKey.length, polyKey, 0);
    poly1305.init(polyKey, 0);
    Arrays.fill(polyKey, (byte) 0);
  }

  @Override
  public void update(byte[] foo, int s1, int len, byte[] bar, int s2) throws Exception {
    if (fallback != null) {
      fallback.update(foo, s1, len, bar, s2);
      return;
    }
    headerCipher.doFinal(foo, s1, len, bar, s2);
  }

  @Override
  public void doFinal(byte[] foo, int s1, int len, byte[] bar, int s2) throws Exception {
    if (fallback != null) {
      fallback.doFinal(foo, s1, len, bar, s2);
      return;
    }
    if (sshMode == DECRYPT_MODE) {
      int macOff = s1 < 0 ? s1 + 4 : s1;
      poly1305.update(foo, macOff, len);
      poly1305.doFinal(expectedTag, 0);
      if (!arrayRegionEquals(foo, len, expectedTag, 0, TAG_SIZE)) {
        throw new AEADBadTagException("Tag mismatch");
      }
    }

    if (s1 < 0) {
      mainCipher.doFinal(foo, s1 + 4, len - 4 - s1, bar, s2 + 4 + s1);
    } else {
      mainCipher.doFinal(foo, s1 + 4, len - 4, bar, s2 + 4);
    }

    if (sshMode == ENCRYPT_MODE) {
      int macOff = s2 < 0 ? s2 + 4 : s2;
      poly1305.update(bar, macOff, len);
      poly1305.doFinal(bar, len);
    }
  }

  @Override
  public boolean isCBC() {
    return false;
  }

  @Override
  public boolean isAEAD() {
    return true;
  }

  @Override
  public boolean isChaCha20() {
    return true;
  }

  private static boolean arrayRegionEquals(byte[] a, int aOff, byte[] b, int bOff, int len) {
    int res = 0;
    for (int i = 0; i < len; i++) {
      res |= a[aOff + i] ^ b[bOff + i];
    }
    return res == 0;
  }
}
