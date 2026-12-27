package com.jcraft.jsch.jce;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.Cipher;
import com.jcraft.jsch.JSch;
import java.util.Random;
import javax.crypto.AEADBadTagException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class JceChaCha20Poly1305Test {
  @Test
  void jceImplementationIsAvailableOnModernJvmAndRegisteredByDefault() {
    assertTrue(ChaCha20Poly1305.isNativeJceAvailable(),
        "Expected JCE ChaCha20 to be available on JDK 11+");
    assertEquals("com.jcraft.jsch.jce.ChaCha20Poly1305",
        JSch.getConfig("chacha20-poly1305@openssh.com"));
  }

  @Test
  void crossInteroperatesBitForBitWithBouncyCastleInBothDirections() throws Exception {
    byte[] key = new byte[64];
    new Random(4242).nextBytes(key);
    byte[] iv = new byte[16];

    ChaCha20Poly1305 jceEnc = new ChaCha20Poly1305();
    ChaCha20Poly1305 jceDec = new ChaCha20Poly1305();
    com.jcraft.jsch.bc.ChaCha20Poly1305 bcEnc = new com.jcraft.jsch.bc.ChaCha20Poly1305();
    com.jcraft.jsch.bc.ChaCha20Poly1305 bcDec = new com.jcraft.jsch.bc.ChaCha20Poly1305();

    jceEnc.init(Cipher.ENCRYPT_MODE, key, iv);
    jceDec.init(Cipher.DECRYPT_MODE, key, iv);
    bcEnc.init(Cipher.ENCRYPT_MODE, key, iv);
    bcDec.init(Cipher.DECRYPT_MODE, key, iv);

    int[] seqs = {0, 1, 2, 255, 65535, 0x01020304, 0x7fffffff};
    Random rnd = new Random(99);
    for (int idx = 0; idx < seqs.length; idx++) {
      int seq = seqs[idx];
      int payloadLen = 16 + idx * 1024;
      byte[] plain = new byte[4 + payloadLen];
      rnd.nextBytes(plain);
      plain[0] = (byte) (payloadLen >>> 24);
      plain[1] = (byte) (payloadLen >>> 16);
      plain[2] = (byte) (payloadLen >>> 8);
      plain[3] = (byte) payloadLen;

      // 1) JCE encrypt -> BC decrypt
      byte[] wireJce = new byte[plain.length + 16];
      System.arraycopy(plain, 0, wireJce, 0, plain.length);
      jceEnc.update(seq);
      jceEnc.update(wireJce, 0, 4, wireJce, 0);
      jceEnc.doFinal(wireJce, 0, plain.length, wireJce, 0);

      byte[] decFromJce = wireJce.clone();
      bcDec.update(seq);
      byte[] hdr1 = new byte[4];
      bcDec.update(decFromJce, 0, 4, hdr1, 0);
      bcDec.doFinal(decFromJce, 0, plain.length, decFromJce, 0);
      System.arraycopy(hdr1, 0, decFromJce, 0, 4);
      byte[] out1 = new byte[plain.length];
      System.arraycopy(decFromJce, 0, out1, 0, plain.length);
      assertArrayEquals(plain, out1, "JCE->BC mismatch at seq=" + seq);

      // 2) BC encrypt -> JCE decrypt (and assert identical ciphertext + tag!)
      byte[] wireBc = new byte[plain.length + 16];
      System.arraycopy(plain, 0, wireBc, 0, plain.length);
      bcEnc.update(seq);
      bcEnc.update(wireBc, 0, 4, wireBc, 0);
      bcEnc.doFinal(wireBc, 0, plain.length, wireBc, 0);
      assertArrayEquals(wireBc, wireJce, "Wire ciphertext/tag must be bit-for-bit identical");

      byte[] decFromBc = wireBc.clone();
      jceDec.update(seq);
      byte[] hdr2 = new byte[4];
      jceDec.update(decFromBc, 0, 4, hdr2, 0);
      jceDec.doFinal(decFromBc, 0, plain.length, decFromBc, 0);
      System.arraycopy(hdr2, 0, decFromBc, 0, 4);
      byte[] out2 = new byte[plain.length];
      System.arraycopy(decFromBc, 0, out2, 0, plain.length);
      assertArrayEquals(plain, out2, "BC->JCE mismatch at seq=" + seq);
    }
  }

  @Test
  void rejectsTamperedHeaderCiphertextAndTag() throws Exception {
    byte[] key = new byte[64];
    new Random(7).nextBytes(key);
    ChaCha20Poly1305 enc = new ChaCha20Poly1305();
    ChaCha20Poly1305 dec = new ChaCha20Poly1305();
    enc.init(Cipher.ENCRYPT_MODE, key, new byte[16]);
    dec.init(Cipher.DECRYPT_MODE, key, new byte[16]);

    byte[] wire = new byte[4 + 64 + 16];
    wire[3] = 64;
    enc.update(5);
    enc.update(wire, 0, 4, wire, 0);
    enc.doFinal(wire, 0, 68, wire, 0);

    for (int flipPos : new int[] {0, 10, 67, 68, 83}) {
      byte[] bad = wire.clone();
      bad[flipPos] ^= 0x01;
      dec.update(5);
      byte[] hdr = new byte[4];
      dec.update(bad, 0, 4, hdr, 0);
      assertThrows(AEADBadTagException.class, () -> dec.doFinal(bad, 0, 68, bad, 0),
          "Expected tag failure when flipping byte " + flipPos);
    }
  }

  @Test
  void supportsNegativeOffsetModeForOpenSshV1PrivateKeys() throws Exception {
    byte[] key = new byte[64];
    new Random(13).nextBytes(key);
    byte[] plain = new byte[96];
    new Random(14).nextBytes(plain);

    ChaCha20Poly1305 jceEnc = new ChaCha20Poly1305();
    com.jcraft.jsch.bc.ChaCha20Poly1305 bcDec = new com.jcraft.jsch.bc.ChaCha20Poly1305();
    jceEnc.init(Cipher.ENCRYPT_MODE, key, new byte[16]);
    bcDec.init(Cipher.DECRYPT_MODE, key, new byte[16]);

    byte[] buf = new byte[plain.length + 16];
    System.arraycopy(plain, 0, buf, 0, plain.length);
    jceEnc.update(0);
    jceEnc.doFinal(buf, -4, plain.length, buf, 0);

    bcDec.update(0);
    bcDec.doFinal(buf, -4, plain.length, buf, 0);
    byte[] out = new byte[plain.length];
    System.arraycopy(buf, 0, out, 0, plain.length);
    assertArrayEquals(plain, out);
  }

  @Test
  void fallbackModeDelegatesTransparentlyToBouncyCastle() throws Exception {
    byte[] key = new byte[64];
    new Random(21).nextBytes(key);
    ChaCha20Poly1305 fallbackEnc = ChaCha20Poly1305.createWithFallbackOnly();
    ChaCha20Poly1305 jceDec = new ChaCha20Poly1305();
    fallbackEnc.init(Cipher.ENCRYPT_MODE, key, new byte[16]);
    jceDec.init(Cipher.DECRYPT_MODE, key, new byte[16]);

    byte[] wire = new byte[4 + 48 + 16];
    wire[3] = 48;
    fallbackEnc.update(12);
    fallbackEnc.update(wire, 0, 4, wire, 0);
    fallbackEnc.doFinal(wire, 0, 52, wire, 0);

    jceDec.update(12);
    byte[] hdr = new byte[4];
    jceDec.update(wire, 0, 4, hdr, 0);
    jceDec.doFinal(wire, 0, 52, wire, 0);
    assertEquals(48, hdr[3] & 0xff);
  }
}
