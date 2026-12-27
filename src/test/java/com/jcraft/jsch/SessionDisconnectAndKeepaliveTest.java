package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class SessionDisconnectAndKeepaliveTest {
  private static final class OpenSession extends Session {
    @SuppressForbiddenApi("jdk-reflection")
    OpenSession() throws Exception {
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
  }

  @Test
  void disconnectListenerFiresExactlyOnce() throws Exception {
    OpenSession session = new OpenSession();
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<Session> seenSession = new AtomicReference<>();
    AtomicReference<Throwable> seenCause = new AtomicReference<>(new RuntimeException("sentinel"));

    SessionDisconnectListener listener = (s, cause) -> {
      calls.incrementAndGet();
      seenSession.set(s);
      seenCause.set(cause);
    };
    session.addDisconnectListener(listener);

    session.disconnect();
    session.disconnect();

    assertEquals(1, calls.get());
    assertSame(session, seenSession.get());
    assertNull(seenCause.get());
  }

  @Test
  void socketConfigurerIsInvokedOnConfiguredSocket() throws Exception {
    OpenSession session = new OpenSession();
    AtomicReference<Socket> configured = new AtomicReference<>();
    session.setSocketConfigurer(configured::set);
    Socket socket = new Socket();
    try {
      session.applySocketConfigurer(socket);
      assertSame(socket, configured.get());
    } finally {
      socket.close();
    }
  }

  @Test
  void keepAliveReplyRecordsPositiveRttNanos() throws Exception {
    OpenSession session = new OpenSession();
    assertEquals(-1L, session.getLastKeepAliveRttNanos());
    session.sendKeepAliveMsg();
    Thread.sleep(2);
    session.recordKeepAliveReply();
    assertTrue(session.getLastKeepAliveRttNanos() > 0L,
        "Expected positive keepalive RTT, got " + session.getLastKeepAliveRttNanos());
  }
}
