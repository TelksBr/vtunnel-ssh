package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class SessionWriterPriorityAndFairnessTest {
  private static final class Frame {
    final int command;
    final int recipient;
    final int length;

    Frame(int command, int recipient, int length) {
      this.command = command;
      this.recipient = recipient;
      this.length = length;
    }
  }

  private static final class RecordingTransport extends OutputStream {
    final CountDownLatch firstWriteEntered = new CountDownLatch(1);
    final CountDownLatch gate = new CountDownLatch(1);
    final AtomicInteger writeCalls = new AtomicInteger();
    final AtomicBoolean failWrites = new AtomicBoolean(false);
    final List<Frame> frames = new CopyOnWriteArrayList<>();
    private final AtomicBoolean gatedOnce = new AtomicBoolean(false);

    @Override
    public void write(int b) {
      throw new AssertionError("bulk write required");
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (gatedOnce.compareAndSet(false, true)) {
        firstWriteEntered.countDown();
        try {
          if (!gate.await(5, TimeUnit.SECONDS)) {
            throw new IOException("gate timed out");
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
      }
      if (failWrites.get()) {
        throw new IOException("simulated transport write failure");
      }
      writeCalls.incrementAndGet();
      int pos = off;
      int end = off + len;
      while (pos < end) {
        int pktLen = ((b[pos] & 0xff) << 24) | ((b[pos + 1] & 0xff) << 16)
            | ((b[pos + 2] & 0xff) << 8) | (b[pos + 3] & 0xff);
        int cmd = b[pos + 5] & 0xff;
        int recipient = -1;
        if (pktLen >= 6) {
          recipient = ((b[pos + 6] & 0xff) << 24) | ((b[pos + 7] & 0xff) << 16)
              | ((b[pos + 8] & 0xff) << 8) | (b[pos + 9] & 0xff);
        }
        frames.add(new Frame(cmd, recipient, pktLen));
        pos += 4 + pktLen;
      }
    }
  }

  private static final class AsyncSession extends Session {
    @SuppressForbiddenApi("jdk-reflection")
    AsyncSession(OutputStream out) throws Exception {
      super(new JSch(), "fixture", "127.0.0.1", 22);
      if (Session.random == null) {
        Session.random = new com.jcraft.jsch.jce.Random();
        Packet.setRandom(Session.random);
      }
      IO io = new IO();
      io.setOutputStream(out);
      Field ioField = Session.class.getDeclaredField("io");
      ioField.setAccessible(true);
      ioField.set(this, io);
      Field connField = Session.class.getDeclaredField("isConnected");
      connField.setAccessible(true);
      connField.setBoolean(this, true);
    }
  }

  private static ChannelDirectTCPIP channel(Session session, int recipient) {
    ChannelDirectTCPIP c = new ChannelDirectTCPIP();
    c.init();
    c.setSession(session);
    c.connected = true;
    c.open_confirmation = true;
    c.setRecipient(recipient);
    c.setRemoteWindowSize(4 * 1024 * 1024);
    c.setRemotePacketSize(32768);
    return c;
  }

  private static Packet dataPacket(int recipient, int payloadLen) {
    Buffer buf = new Buffer(payloadLen + 64);
    Packet pkt = new Packet(buf);
    pkt.reset();
    buf.putByte((byte) Session.SSH_MSG_CHANNEL_DATA);
    buf.putInt(recipient);
    buf.putInt(payloadLen);
    buf.skip(payloadLen);
    return pkt;
  }

  private static Packet controlPacket(int cmd, int recipient, int extra) {
    Buffer buf = new Buffer(64);
    Packet pkt = new Packet(buf);
    pkt.reset();
    buf.putByte((byte) cmd);
    buf.putInt(recipient);
    if (cmd == Session.SSH_MSG_CHANNEL_WINDOW_ADJUST) {
      buf.putInt(extra);
    }
    return pkt;
  }

  private static void awaitFrames(RecordingTransport transport, int expectedCount)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (transport.frames.size() < expectedCount && System.nanoTime() < deadline) {
      Thread.sleep(2);
    }
  }

  @Test
  void controlPacketsPreemptQueuedChannelData() throws Exception {
    RecordingTransport transport = new RecordingTransport();
    AsyncSession session = new AsyncSession(transport);
    session.startAsyncWriter();
    try {
      ChannelDirectTCPIP c1 = channel(session, 1);
      ChannelDirectTCPIP c2 = channel(session, 2);

      // First packet blocks on the transport gate inside writer thread.
      session.write(dataPacket(1, 1024), c1, 1024);
      assertTrue(transport.firstWriteEntered.await(2, TimeUnit.SECONDS));

      // Queue data on bulk channels, then enqueue high-priority control packets.
      session.write(dataPacket(1, 4096), c1, 4096);
      session.write(dataPacket(2, 4096), c2, 4096);
      session.sendChannelReceiveCredit(c1, 65536);
      session.write(controlPacket(Session.SSH_MSG_CHANNEL_OPEN, 99, 0));

      transport.gate.countDown();
      awaitFrames(transport, 5);

      assertEquals(5, transport.frames.size());
      // Frame 0 was already in-flight; frames 1 and 2 must be the two control packets.
      assertEquals(Session.SSH_MSG_CHANNEL_WINDOW_ADJUST, transport.frames.get(1).command);
      assertEquals(Session.SSH_MSG_CHANNEL_OPEN, transport.frames.get(2).command);
      assertEquals(Session.SSH_MSG_CHANNEL_DATA, transport.frames.get(3).command);
      assertEquals(Session.SSH_MSG_CHANNEL_DATA, transport.frames.get(4).command);
    } finally {
      transport.gate.countDown();
      session.disconnect();
    }
  }

  @Test
  void deficitRoundRobinPreventsStarvationOfInteractiveChannel() throws Exception {
    RecordingTransport transport = new RecordingTransport();
    AsyncSession session = new AsyncSession(transport);
    session.startAsyncWriter();
    try {
      ChannelDirectTCPIP bulk1 = channel(session, 10);
      ChannelDirectTCPIP bulk2 = channel(session, 20);
      ChannelDirectTCPIP interactive = channel(session, 30);

      session.write(dataPacket(10, 1024), bulk1, 1024);
      assertTrue(transport.firstWriteEntered.await(2, TimeUnit.SECONDS));

      // Queue 2 large frames on bulk1, 2 on bulk2, and 1 small frame on interactive.
      session.write(dataPacket(10, 16384), bulk1, 16384);
      session.write(dataPacket(10, 16384), bulk1, 16384);
      session.write(dataPacket(20, 16384), bulk2, 16384);
      session.write(dataPacket(20, 16384), bulk2, 16384);
      session.write(dataPacket(30, 32), interactive, 32);

      transport.gate.countDown();
      awaitFrames(transport, 6);

      assertEquals(6, transport.frames.size());
      // Interactive channel must be served within the first DRR round (index <= 3),
      // not forced behind all 4 bulk packets (index 5).
      int interactivePos = -1;
      for (int i = 1; i < transport.frames.size(); i++) {
        if (transport.frames.get(i).recipient == 30) {
          interactivePos = i;
          break;
        }
      }
      assertTrue(interactivePos >= 1 && interactivePos <= 3,
          "Interactive channel starved; sent at index " + interactivePos);
    } finally {
      transport.gate.countDown();
      session.disconnect();
    }
  }

  @Test
  void perChannelDataEofCloseOrderingIsPreserved() throws Exception {
    RecordingTransport transport = new RecordingTransport();
    AsyncSession session = new AsyncSession(transport);
    session.startAsyncWriter();
    try {
      ChannelDirectTCPIP blocker = channel(session, 1);
      ChannelDirectTCPIP c = channel(session, 7);

      session.write(dataPacket(1, 512), blocker, 512);
      assertTrue(transport.firstWriteEntered.await(2, TimeUnit.SECONDS));

      session.write(dataPacket(7, 2048), c, 2048);
      c.eof();
      c.close();

      transport.gate.countDown();
      awaitFrames(transport, 4);

      List<Integer> cCommands = new ArrayList<>();
      for (Frame f : transport.frames) {
        if (f.recipient == 7) {
          cCommands.add(f.command);
        }
      }
      assertEquals(
          Arrays.asList(Session.SSH_MSG_CHANNEL_DATA, Session.SSH_MSG_CHANNEL_EOF,
              Session.SSH_MSG_CHANNEL_CLOSE),
          cCommands, "Channel DATA must always precede EOF and CLOSE");
    } finally {
      transport.gate.countDown();
      session.disconnect();
    }
  }

  @Test
  void writeCoalescingCombinesQueuedPacketsIntoFewerTransportWrites() throws Exception {
    RecordingTransport transport = new RecordingTransport();
    AsyncSession session = new AsyncSession(transport);
    SessionFlowMetrics metrics = new SessionFlowMetrics();
    session.setFlowMetrics(metrics);
    session.startAsyncWriter();
    try {
      ChannelDirectTCPIP c = channel(session, 5);
      session.write(dataPacket(5, 256), c, 256);
      assertTrue(transport.firstWriteEntered.await(2, TimeUnit.SECONDS));

      for (int i = 0; i < 8; i++) {
        session.write(dataPacket(5, 1024), c, 1024);
      }

      transport.gate.countDown();
      awaitFrames(transport, 9);

      assertEquals(9, transport.frames.size());
      // 1 write for the first packet + 1 coalesced write for all 8 queued packets.
      assertTrue(transport.writeCalls.get() <= 3,
          "Expected coalesced writes, got " + transport.writeCalls.get() + " calls");
      assertTrue(metrics.snapshot().getCoalescedBatches() >= 1);
      assertTrue(metrics.snapshot().getCoalescedPackets() >= 9);
    } finally {
      transport.gate.countDown();
      session.disconnect();
    }
  }

  @Test
  void transportFailureFailsSubsequentWritesAndStopsWriterCleanly() throws Exception {
    RecordingTransport transport = new RecordingTransport();
    transport.failWrites.set(true);
    AsyncSession session = new AsyncSession(transport);
    session.startAsyncWriter();
    try {
      ChannelDirectTCPIP c = channel(session, 5);
      session.write(dataPacket(5, 256), c, 256);
      assertTrue(transport.firstWriteEntered.await(2, TimeUnit.SECONDS));
      transport.gate.countDown();

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
      boolean sawFailure = false;
      while (System.nanoTime() < deadline) {
        try {
          session.write(dataPacket(5, 256), c, 256);
          Thread.sleep(5);
        } catch (IOException expected) {
          sawFailure = true;
          break;
        }
      }
      assertTrue(sawFailure, "Subsequent writes must observe async transport failure");
      assertThrows(IOException.class, () -> session.write(dataPacket(5, 64), c, 64));
    } finally {
      transport.gate.countDown();
      session.disconnect();
    }
  }

  @Test
  void blockedProducerResumingAfterCompleteDrainPreservesStrictPacketAndEofOrder()
      throws Exception {
    RecordingTransport transport = new RecordingTransport();
    AsyncSession session = new AsyncSession(transport);
    session.setConfig("session_writer_channel_queue_limit", "32768");
    session.startAsyncWriter();
    try {
      ChannelDirectTCPIP c = channel(session, 55);
      // Packet 0 blocks inside transport gate.
      session.write(dataPacket(55, 1024), c, 1024);
      assertTrue(transport.firstWriteEntered.await(2, TimeUnit.SECONDS));

      // Fill channel queue past the 32 KiB limit so the next write blocks in queueLock.wait().
      session.write(dataPacket(55, 20000), c, 20000);
      session.write(dataPacket(55, 20000), c, 20000);

      CountDownLatch producerEntered = new CountDownLatch(1);
      CountDownLatch producerDone = new CountDownLatch(1);
      java.util.concurrent.atomic.AtomicReference<Throwable> producerErr =
          new java.util.concurrent.atomic.AtomicReference<>();
      Thread producer = new Thread(() -> {
        producerEntered.countDown();
        try {
          // Each frame has a distinct length so wire order is directly observable in Frame.length.
          for (int i = 0; i < 6; i++) {
            int payloadLen = 1000 + i * 256;
            session.write(dataPacket(55, payloadLen), c, payloadLen);
          }
          c.eof();
        } catch (Throwable t) {
          producerErr.set(t);
        } finally {
          producerDone.countDown();
        }
      });
      producer.start();
      assertTrue(producerEntered.await(2, TimeUnit.SECONDS));
      // Give producer time to enter queueLock.wait() on the full ChannelQueue.
      Thread.sleep(40);

      // Release transport so writer drains the 2x20KiB frames completely while producer wakes up.
      transport.gate.countDown();
      assertTrue(producerDone.await(5, TimeUnit.SECONDS));
      assertEquals(null, producerErr.get());
      awaitFrames(transport, 10);

      assertEquals(10, transport.frames.size());
      // Frames 3..8 must be strictly increasing payload lengths, followed by EOF at index 9.
      for (int i = 0; i < 6; i++) {
        Frame f = transport.frames.get(3 + i);
        assertEquals(Session.SSH_MSG_CHANNEL_DATA, f.command);
        if (i > 0) {
          assertTrue(f.length > transport.frames.get(3 + i - 1).length,
              "Channel frames reordered at index " + i);
        }
      }
      assertEquals(Session.SSH_MSG_CHANNEL_EOF, transport.frames.get(9).command,
          "EOF must arrive strictly after all channel DATA frames");
    } finally {
      transport.gate.countDown();
      session.disconnect();
    }
  }
}
