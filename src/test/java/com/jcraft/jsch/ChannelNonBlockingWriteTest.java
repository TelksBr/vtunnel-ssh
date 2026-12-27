package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class ChannelNonBlockingWriteTest {

  @SuppressForbiddenApi("jdk-reflection")
  private static Session connectedSessionWithSink(OutputStream out, int queueLimit)
      throws Exception {
    if (Session.random == null) {
      Session.random = new com.jcraft.jsch.jce.Random();
      Packet.setRandom(Session.random);
    }
    JSch jsch = new JSch();
    Session session = jsch.getSession("u", "127.0.0.1", 22);
    IO io = new IO();
    io.setOutputStream(out, true);
    Field ioField = Session.class.getDeclaredField("io");
    ioField.setAccessible(true);
    ioField.set(session, io);
    Field connField = Session.class.getDeclaredField("isConnected");
    connField.setAccessible(true);
    connField.setBoolean(session, true);
    session.setConfig("session_writer_channel_queue_limit", Integer.toString(queueLimit));
    session.startAsyncWriter();
    return session;
  }

  @SuppressForbiddenApi("jdk-reflection")
  private static void setInKex(Session session, boolean value) throws Exception {
    Field f = Session.class.getDeclaredField("in_kex");
    f.setAccessible(true);
    f.setBoolean(session, value);
  }

  @SuppressForbiddenApi("jdk-reflection")
  private static ChannelDirectTCPIP openMockChannel(Session session, int recipient, long rwsize,
      int rmpsize) throws Exception {
    ChannelDirectTCPIP ch = new ChannelDirectTCPIP();
    ch.init();
    ch.setSession(session);
    ch.setRecipient(recipient);
    ch.setRemoteWindowSize(rwsize);
    ch.setRemotePacketSize(rmpsize);
    ch.connected = true;
    ch.open_confirmation = true;
    Method addChannel = Session.class.getDeclaredMethod("addChannel", Channel.class);
    addChannel.setAccessible(true);
    addChannel.invoke(session, ch);
    return ch;
  }

  @Test
  void returnsZeroWhenRemoteWindowIsZeroAndNotifiesOnWindowAdjust() throws Exception {
    ByteArrayOutputStream wire = new ByteArrayOutputStream();
    Session session = connectedSessionWithSink(wire, 65536);
    try {
      ChannelDirectTCPIP ch = openMockChannel(session, 7, 0, 32768);
      CountDownLatch writable = new CountDownLatch(1);
      ch.setWritableListener(c -> {
        if (c == ch) {
          writable.countDown();
        }
      });

      byte[] payload = new byte[1024];
      assertEquals(0, ch.tryWriteData(payload, 0, payload.length));
      assertEquals(1, writable.getCount());

      ch.addRemoteWindowSize(512);
      assertTrue(writable.await(2, TimeUnit.SECONDS), "Listener must fire on WINDOW_ADJUST");

      int written = ch.tryWriteData(payload, 0, payload.length);
      assertEquals(512, written);
      assertEquals(0, ch.getRemoteWindowSize());
    } finally {
      session.disconnect();
    }
  }

  @Test
  void returnsZeroWhenWriterQueueIsSaturatedAndNotifiesAfterDrain() throws Exception {
    CountDownLatch blockFirstWrite = new CountDownLatch(1);
    CountDownLatch releaseWrites = new CountDownLatch(1);
    OutputStream blockingOut = new OutputStream() {
      @Override
      public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        blockFirstWrite.countDown();
        try {
          releaseWrites.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
      }
    };

    Session session = connectedSessionWithSink(blockingOut, 16384);
    try {
      ChannelDirectTCPIP ch = openMockChannel(session, 9, 1024 * 1024, 32768);
      AtomicInteger writableCalls = new AtomicInteger();
      CountDownLatch writableLatch = new CountDownLatch(1);
      ch.setWritableListener(c -> {
        writableCalls.incrementAndGet();
        writableLatch.countDown();
      });

      byte[] chunk = new byte[12000];
      // First chunk is dequeued immediately by writer thread and blocks on blockingOut.
      assertTrue(ch.tryWriteData(chunk, 0, chunk.length) > 0);
      assertTrue(blockFirstWrite.await(2, TimeUnit.SECONDS));

      // Enqueue chunks until SessionWriter per-channel queue hits 16384 limit and returns 0.
      int saturatedAt = -1;
      for (int i = 0; i < 8; i++) {
        int n = ch.tryWriteData(chunk, 0, chunk.length);
        if (n == 0) {
          saturatedAt = i;
          break;
        }
      }
      assertTrue(saturatedAt >= 0, "Expected tryWriteData to return 0 once writer queue saturates");

      releaseWrites.countDown();
      assertTrue(writableLatch.await(2, TimeUnit.SECONDS),
          "Expected writable listener notification once SessionWriter drains queue");
      assertTrue(writableCalls.get() >= 1);
      assertEquals(1024, ch.tryWriteData(chunk, 0, 1024));
    } finally {
      releaseWrites.countDown();
      session.disconnect();
    }
  }

  @Test
  void returnsZeroDuringRekeyAndNotifiesOnExitKex() throws Exception {
    ByteArrayOutputStream wire = new ByteArrayOutputStream();
    Session session = connectedSessionWithSink(wire, 65536);
    try {
      ChannelDirectTCPIP ch = openMockChannel(session, 11, 65536, 32768);
      CountDownLatch writable = new CountDownLatch(1);
      ch.setWritableListener(c -> writable.countDown());

      setInKex(session, true);
      byte[] payload = new byte[256];
      assertEquals(0, ch.tryWriteData(payload, 0, payload.length));
      assertEquals(65536, ch.getRemoteWindowSize());

      session.exitKex();
      assertTrue(writable.await(2, TimeUnit.SECONDS), "Listener must fire on exitKex");
      assertEquals(256, ch.tryWriteData(payload, 0, payload.length));
      assertEquals(65536 - 256, ch.getRemoteWindowSize());
    } finally {
      session.disconnect();
    }
  }

  @Test
  void throwsOnClosedOrDisconnectedChannelAndOrdersDataBeforeSendEof() throws Exception {
    List<Integer> observedCommands = new ArrayList<>();
    CountDownLatch sawEof = new CountDownLatch(1);
    OutputStream captureOut = new OutputStream() {
      final ByteArrayOutputStream acc = new ByteArrayOutputStream();

      @Override
      public void write(int b) {
        write(new byte[] {(byte) b}, 0, 1);
      }

      @Override
      public synchronized void write(byte[] b, int off, int len) {
        acc.write(b, off, len);
        byte[] all = acc.toByteArray();
        int pos = 0;
        observedCommands.clear();
        while (pos + 6 <= all.length) {
          int pktLen = ((all[pos] & 0xff) << 24) | ((all[pos + 1] & 0xff) << 16)
              | ((all[pos + 2] & 0xff) << 8) | (all[pos + 3] & 0xff);
          if (pos + 4 + pktLen > all.length) {
            break;
          }
          int cmd = all[pos + 5] & 0xff;
          observedCommands.add(cmd);
          if (cmd == Session.SSH_MSG_CHANNEL_EOF) {
            sawEof.countDown();
          }
          pos += 4 + pktLen;
        }
      }
    };

    Session session = connectedSessionWithSink(captureOut, 65536);
    try {
      ChannelDirectTCPIP ch = openMockChannel(session, 13, 65536, 32768);
      byte[] data = new byte[128];
      assertEquals(128, ch.tryWriteData(data, 0, data.length));
      ch.sendEof();
      assertTrue(sawEof.await(2, TimeUnit.SECONDS), "Expected SSH_MSG_CHANNEL_EOF on wire");
      assertTrue(observedCommands.size() >= 2);
      assertEquals(Session.SSH_MSG_CHANNEL_DATA, observedCommands.get(0).intValue());
      assertEquals(Session.SSH_MSG_CHANNEL_EOF,
          observedCommands.get(observedCommands.size() - 1).intValue());
      assertTrue(!ch.isClosed(), "sendEof must preserve half-close (channel remains open)");

      ch.close = true;
      assertThrows(IOException.class, () -> ch.tryWriteData(data, 0, data.length));
    } finally {
      session.disconnect();
    }
  }
}
