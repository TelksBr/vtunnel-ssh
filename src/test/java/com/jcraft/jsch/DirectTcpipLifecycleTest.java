package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class DirectTcpipLifecycleTest {
  private static final class FixtureSession extends Session {
    final List<Integer> sentCommands = new CopyOnWriteArrayList<>();
    final CountDownLatch eofSent = new CountDownLatch(1);
    final CountDownLatch closeSent = new CountDownLatch(1);
    volatile boolean rejectOpen = false;
    ChannelDirectTCPIP target;

    @SuppressForbiddenApi("jdk-reflection")
    FixtureSession() throws Exception {
      super(new JSch(), "fixture", "127.0.0.1", 22);
      IO io = new IO();
      io.setOutputStream(new OutputStream() {
        @Override
        public void write(int b) {}

        @Override
        public void write(byte[] b, int off, int len) {
          int cmd = b[off + 5] & 0xff;
          sentCommands.add(cmd);
          if (cmd == SSH_MSG_CHANNEL_EOF) {
            eofSent.countDown();
          } else if (cmd == SSH_MSG_CHANNEL_CLOSE) {
            closeSent.countDown();
          }
        }
      });
      Field ioField = Session.class.getDeclaredField("io");
      ioField.setAccessible(true);
      ioField.set(this, io);
      Field connField = Session.class.getDeclaredField("isConnected");
      connField.setAccessible(true);
      connField.setBoolean(this, true);
    }

    @Override
    void encode(Packet packet) {}

    @Override
    void write(Packet packet) throws Exception {
      int cmd = packet.buffer.getCommand() & 0xff;
      if (cmd == SSH_MSG_CHANNEL_OPEN && target != null) {
        sentCommands.add(cmd);
        if (rejectOpen) {
          target.setExitStatus(Channel.SSH_OPEN_CONNECT_FAILED);
          target.close = true;
          target.eof_remote = true;
          target.setRecipient(0);
        } else {
          target.setRemoteWindowSize(1024 * 1024);
          target.setRemotePacketSize(32768);
          target.open_confirmation = true;
          target.setRecipient(42);
        }
        return;
      }
      super.write(packet);
    }
  }

  @Test
  void connectOpensSynchronouslyBeforeReturningWhenInputStreamIsAttached() throws Exception {
    FixtureSession session = new FixtureSession();
    ChannelDirectTCPIP channel = (ChannelDirectTCPIP) session.openChannel("direct-tcpip");
    session.target = channel;
    channel.setHost("echo.vtunnel.test");
    channel.setPort(443);
    channel.setInputStream(new ByteArrayInputStream(new byte[] {1, 2, 3}), true);
    try (InputStream remoteIn = channel.getInputStream()) {
      channel.connect(2000);
      assertTrue(channel.isConnected(),
          "Channel must already be confirmed connected when connect() returns");
      assertTrue(session.eofSent.await(2, TimeUnit.SECONDS));
      assertFalse(remoteIn.available() < 0);
    } finally {
      channel.disconnect();
    }
  }

  @Test
  void openFailureThrowsWithoutExposingConnectedTrue() throws Exception {
    FixtureSession session = new FixtureSession();
    session.rejectOpen = true;
    ChannelDirectTCPIP channel = (ChannelDirectTCPIP) session.openChannel("direct-tcpip");
    session.target = channel;
    channel.setHost("closed.vtunnel.test");
    channel.setPort(443);
    channel.setInputStream(new ByteArrayInputStream(new byte[0]), true);

    AtomicBoolean observedConnected = new AtomicBoolean(false);
    Thread observer = new Thread(() -> {
      while (!Thread.currentThread().isInterrupted()) {
        if (channel.isConnected()) {
          observedConnected.set(true);
        }
      }
    });
    observer.start();
    try {
      assertThrows(JSchException.class, () -> channel.connect(2000));
    } finally {
      observer.interrupt();
      observer.join(1000);
    }
    assertFalse(observedConnected.get(), "Failed channel open must never flip connected=true");
    assertFalse(channel.isConnected());
  }

  @Test
  void localUploadEofHalfClosesWithoutKillingPendingRemoteResponse() throws Exception {
    FixtureSession session = new FixtureSession();
    ChannelDirectTCPIP channel = (ChannelDirectTCPIP) session.openChannel("direct-tcpip");
    session.target = channel;
    channel.setHost("http.vtunnel.test");
    channel.setPort(80);
    channel.setInputStream(
        new ByteArrayInputStream("GET / HTTP/1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)),
        true);
    try (InputStream remoteIn = channel.getInputStream()) {
      channel.connect(2000);
      assertTrue(session.eofSent.await(2, TimeUnit.SECONDS),
          "Upload EOF must send SSH_MSG_CHANNEL_EOF");
      assertFalse(session.closeSent.await(100, TimeUnit.MILLISECONDS),
          "Half-close must not send SSH_MSG_CHANNEL_CLOSE while remote side is still open");
      assertFalse(channel.isClosed(), "Channel must remain open for incoming server response");

      byte[] response = new byte[65536];
      new Random(4254).nextBytes(response);
      for (int off = 0; off < response.length; off += 16384) {
        assertTrue(channel.receiveData(response, off, 16384, false));
      }
      channel.eof_remote();

      byte[] received = new byte[response.length];
      new DataInputStream(remoteIn).readFully(received);
      assertArrayEquals(response, received);
      assertEquals(-1, remoteIn.read());
    } finally {
      channel.disconnect();
    }
    assertTrue(session.closeSent.await(1, TimeUnit.SECONDS));
  }

  @Test
  void halfCloseOptOutPreservesLegacyCloseOnUploadEof() throws Exception {
    FixtureSession session = new FixtureSession();
    session.setConfig("direct_tcpip_half_close", "no");
    ChannelDirectTCPIP channel = (ChannelDirectTCPIP) session.openChannel("direct-tcpip");
    session.target = channel;
    channel.setHost("legacy.vtunnel.test");
    channel.setPort(80);
    channel.setInputStream(new ByteArrayInputStream(new byte[] {9}), true);
    try (InputStream remoteIn = channel.getInputStream()) {
      channel.connect(2000);
      assertTrue(session.closeSent.await(2, TimeUnit.SECONDS));
      assertTrue(channel.isClosed());
      assertEquals(-1, remoteIn.read());
    } finally {
      channel.disconnect();
    }
  }
}
