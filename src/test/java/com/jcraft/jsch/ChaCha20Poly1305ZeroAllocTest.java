package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.jcraft.jsch.bc.ChaCha20Poly1305;
import java.util.Random;
import javax.crypto.AEADBadTagException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class ChaCha20Poly1305ZeroAllocTest {
  @Test
  void encryptDecryptRoundTripAndTamperDetectionAcrossManySequenceNumbers() throws Exception {
    byte[] key = new byte[64];
    new Random(2026).nextBytes(key);
    byte[] iv = new byte[16];

    ChaCha20Poly1305 enc = new ChaCha20Poly1305();
    ChaCha20Poly1305 dec = new ChaCha20Poly1305();
    enc.init(Cipher.ENCRYPT_MODE, key, iv);
    dec.init(Cipher.DECRYPT_MODE, key, iv);

    Random rnd = new Random(77);
    for (int seq = 0; seq < 64; seq++) {
      int payloadLen = 16 + (seq * 128);
      // 4-byte packet_length + payloadLen + 16-byte tag
      byte[] plain = new byte[4 + payloadLen];
      plain[0] = (byte) (payloadLen >>> 24);
      plain[1] = (byte) (payloadLen >>> 16);
      plain[2] = (byte) (payloadLen >>> 8);
      plain[3] = (byte) payloadLen;
      rnd.nextBytes(plain);
      plain[0] = (byte) (payloadLen >>> 24);
      plain[1] = (byte) (payloadLen >>> 16);
      plain[2] = (byte) (payloadLen >>> 8);
      plain[3] = (byte) payloadLen;

      byte[] wire = new byte[plain.length + enc.getTagSize()];
      System.arraycopy(plain, 0, wire, 0, plain.length);

      enc.update(seq);
      enc.update(wire, 0, 4, wire, 0);
      enc.doFinal(wire, 0, plain.length, wire, 0);

      // Verify tamper detection on ciphertext and tag.
      if (seq == 10) {
        byte[] tampered = wire.clone();
        tampered[plain.length + 3] ^= 0x01;
        dec.update(seq);
        byte[] hdr = new byte[4];
        dec.update(tampered, 0, 4, hdr, 0);
        assertThrows(AEADBadTagException.class,
            () -> dec.doFinal(tampered, 0, plain.length, tampered, 0));
      }

      // Normal decrypt must reproduce exact plaintext header and payload.
      dec.update(seq);
      byte[] decHdr = new byte[4];
      dec.update(wire, 0, 4, decHdr, 0);
      dec.doFinal(wire, 0, plain.length, wire, 0);
      System.arraycopy(decHdr, 0, wire, 0, 4);

      byte[] actual = new byte[plain.length];
      System.arraycopy(wire, 0, actual, 0, plain.length);
      assertArrayEquals(plain, actual, "Mismatch at seq=" + seq);
    }
  }
}
