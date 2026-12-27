package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class PacketPaddingRandomTest {
  private static final class CountingRandom implements Random {
    final AtomicInteger fillCalls = new AtomicInteger();
    private byte counter = 1;

    @Override
    public void fill(byte[] foo, int start, int len) {
      fillCalls.incrementAndGet();
      for (int i = 0; i < len; i++) {
        byte next = counter++;
        if (next == 0) {
          next = 1;
          counter = 2;
        }
        foo[start + i] = next;
      }
    }
  }

  @Test
  void sessionEncodeBatchesPaddingRandomAcrossManyPackets() throws Exception {
    Random previous = Session.random;
    CountingRandom counting = new CountingRandom();
    try {
      Session.random = counting;
      Packet.setRandom(counting);
      Session session = new Session(new JSch(), "fixture", "127.0.0.1", 22);

      Buffer buf = new Buffer(256);
      Packet pkt = new Packet(buf);
      for (int i = 0; i < 500; i++) {
        pkt.reset();
        buf.putByte((byte) Session.SSH_MSG_CHANNEL_DATA);
        buf.putInt(1);
        buf.putInt(4);
        buf.putInt(i);
        int indexBefore = buf.index;
        session.encode(pkt);
        int padLen = buf.buffer[4] & 0xff;
        assertTrue(padLen >= 4, "RFC 4253 requires at least 4 bytes of padding");
        assertEquals(0, buf.index % 8);
        int nonZero = 0;
        for (int p = indexBefore; p < indexBefore + padLen; p++) {
          if (buf.buffer[p] != 0) {
            nonZero++;
          }
        }
        assertEquals(padLen, nonZero, "Padding bytes must come from the session random source");
      }

      assertTrue(counting.fillCalls.get() <= 10,
          "Expected batched padding refills, got " + counting.fillCalls.get() + " calls");
    } finally {
      Session.random = previous;
      Packet.setRandom(previous);
    }
  }
}
