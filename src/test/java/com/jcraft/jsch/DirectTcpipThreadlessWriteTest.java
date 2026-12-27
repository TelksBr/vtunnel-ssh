package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class DirectTcpipThreadlessWriteTest {
  private static final class LoopSession extends Session {
    ChannelDirectTCPIP lastOpening;

    @SuppressForbiddenApi("jdk-reflection")
    LoopSession() throws Exception {
      super(new JSch(), "fixture", "127.0.0.1", 22);
      IO io = new IO();
      io.setOutputStream(new OutputStream() {
        @Override
        public void write(int b) {}

        @Override
        public void write(byte[] b, int off, int len) {}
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
      if ((packet.buffer.getCommand() & 0xff) == SSH_MSG_CHANNEL_OPEN && lastOpening != null) {
        lastOpening.setRemoteWindowSize(1024 * 1024);
        lastOpening.setRemotePacketSize(32768);
        lastOpening.open_confirmation = true;
        lastOpening.setRecipient(lastOpening.getId() + 1000);
        return;
      }
      super.write(packet);
    }
  }

  @Test
  void threadlessDirectTcpipSupports128ChannelsWithoutSpawningPerChannelThreads() throws Exception {
    LoopSession session = new LoopSession();
    List<ChannelDirectTCPIP> channels = new ArrayList<>();
    try {
      for (int i = 0; i < 128; i++) {
        ChannelDirectTCPIP c = (ChannelDirectTCPIP) session.openChannel("direct-tcpip");
        session.lastOpening = c;
        c.setHost("threadless.vtunnel.test");
        c.setPort(443);
        try (InputStream remoteIn = c.getInputStream()) {
          c.connect(2000);
          assertNull(c.thread, "Threadless direct-tcpip must not spawn an internal upload thread");
          assertTrue(c.isConnected());
          OutputStream out = c.getOutputStream();
          byte[] msg = new byte[] {(byte) i, (byte) (i ^ 0x55), 42};
          out.write(msg);
          out.flush();
          assertTrue(c.receiveData(msg, 0, msg.length, false));
          byte[] echo = new byte[msg.length];
          assertEquals(msg.length, remoteIn.read(echo));
          assertArrayEquals(msg, echo);
          ByteArrayOutputStream sink = new ByteArrayOutputStream();
          sink.write(echo);
          assertEquals(3, sink.size());
          channels.add(c);
        }
      }
    } finally {
      for (ChannelDirectTCPIP c : channels) {
        c.disconnect();
      }
      session.disconnect();
    }
  }
}
