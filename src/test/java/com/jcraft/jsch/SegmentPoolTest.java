package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.InputStream;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class SegmentPoolTest {
  @Test
  void poolReusesSegmentsUpToLimitAndClearsOnDisconnect() throws Exception {
    SegmentPool pool = new SegmentPool(2 * ChannelReceiveBuffer.SEGMENT);
    byte[] a = pool.acquire();
    byte[] b = pool.acquire();
    byte[] c = pool.acquire();
    assertEquals(ChannelReceiveBuffer.SEGMENT, a.length);
    assertEquals(0, pool.pooledCount());

    pool.release(a);
    pool.release(b);
    pool.release(c); // exceeds 2-segment cap; must be dropped
    assertEquals(2, pool.pooledCount());
    assertEquals(2L * ChannelReceiveBuffer.SEGMENT, pool.pooledBytes());

    byte[] reused1 = pool.acquire();
    byte[] reused2 = pool.acquire();
    assertTrue(reused1 == a || reused1 == b);
    assertTrue(reused2 == a || reused2 == b);
    assertEquals(0, pool.pooledCount());

    pool.release(reused1);
    pool.clear();
    assertEquals(0, pool.pooledCount());
  }

  @Test
  void receiveBufferReturnsDrainedSegmentsToSessionPoolWithoutHoldingBudget() throws Exception {
    Session session = new Session(new JSch(), "fixture", "127.0.0.1", 22);
    ChannelDirectTCPIP first = new ChannelDirectTCPIP();
    first.init();
    first.setSession(session);
    first.setLocalWindowSizeMax(4 * 1024 * 1024);
    first.setLocalWindowSize(4 * 1024 * 1024);

    byte[] data = new byte[128 * 1024];
    new Random(808).nextBytes(data);
    try (InputStream in = first.getInputStream()) {
      for (int off = 0; off < data.length; off += 16384) {
        assertTrue(first.receiveData(data, off, 16384, false));
      }
      first.eof_remote();
      byte[] out = new byte[data.length];
      new DataInputStream(in).readFully(out);
      assertArrayEquals(data, out);
      assertEquals(-1, in.read());
    } finally {
      first.disconnect();
    }

    assertEquals(0L, session.reservedReceiveMemory(),
        "Pooled free segments must not block session receive budget");
    assertTrue(session.receiveSegmentPoolCount() > 0,
        "Drained segments should be returned to the session pool for reuse");

    byte[] recycled = session.acquireReceiveSegment();
    assertEquals(ChannelReceiveBuffer.SEGMENT, recycled.length);
    session.releaseReceiveSegment(recycled);
    assertSame(recycled, session.acquireReceiveSegment());
  }

  @Test
  void bufferPutIntAndGetIntRoundTripExtremes() {
    Buffer buf = new Buffer(32);
    int[] values = {0, 1, -1, 0x12345678, Integer.MIN_VALUE, Integer.MAX_VALUE};
    for (int v : values) {
      buf.putInt(v);
    }
    buf.rewind();
    for (int v : values) {
      assertEquals(v, buf.getInt());
    }
  }
}
