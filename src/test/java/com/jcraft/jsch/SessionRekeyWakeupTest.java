package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class SessionRekeyWakeupTest {
  private static final class RekeySession extends Session {
    final CountDownLatch written = new CountDownLatch(1);

    @SuppressForbiddenApi("jdk-reflection")
    RekeySession() throws Exception {
      super(new JSch(), "fixture", "127.0.0.1", 22);
      IO io = new IO();
      io.setOutputStream(new OutputStream() {
        @Override
        public void write(int b) {}

        @Override
        public void write(byte[] b, int off, int len) {
          written.countDown();
        }
      });
      Field ioField = Session.class.getDeclaredField("io");
      ioField.setAccessible(true);
      ioField.set(this, io);
    }

    @Override
    void encode(Packet packet) {}

    @SuppressForbiddenApi("jdk-reflection")
    void enterKex() throws Exception {
      Field field = Session.class.getDeclaredField("in_kex");
      field.setAccessible(true);
      field.setBoolean(this, true);
    }
  }

  @Test
  void controlWriteInterruptedDuringRekeyThrowsAndPreservesInterrupt() throws Exception {
    RekeySession session = new RekeySession();
    session.enterKex();

    Buffer buf = new Buffer(64);
    Packet pkt = new Packet(buf);
    pkt.reset();
    buf.putByte((byte) Session.SSH_MSG_CHANNEL_WINDOW_ADJUST);
    buf.putInt(1);
    buf.putInt(65536);

    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean interruptedAfter = new AtomicBoolean(false);
    CountDownLatch started = new CountDownLatch(1);
    Thread writer = new Thread(() -> {
      started.countDown();
      try {
        session.write(pkt);
      } catch (Throwable t) {
        failure.set(t);
        interruptedAfter.set(Thread.currentThread().isInterrupted());
      }
    });
    writer.start();
    assertTrue(started.await(1, TimeUnit.SECONDS));
    Thread.sleep(30);
    writer.interrupt();
    writer.join(1000);

    assertInstanceOf(InterruptedIOException.class, failure.get(),
        "Control write during rekey must not swallow InterruptedException");
    assertTrue(interruptedAfter.get(), "Thread interrupt flag must be preserved");
  }

  @Test
  void exitKexWakesWaitingWritersImmediately() throws Exception {
    RekeySession session = new RekeySession();
    session.enterKex();

    Buffer buf = new Buffer(64);
    Packet pkt = new Packet(buf);
    pkt.reset();
    buf.putByte((byte) Session.SSH_MSG_CHANNEL_WINDOW_ADJUST);
    buf.putInt(1);
    buf.putInt(65536);

    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch started = new CountDownLatch(1);
    Thread writer = new Thread(() -> {
      started.countDown();
      try {
        session.write(pkt);
      } catch (Throwable t) {
        failure.set(t);
      }
    });
    writer.start();
    assertTrue(started.await(1, TimeUnit.SECONDS));
    Thread.sleep(30);

    long t0 = System.nanoTime();
    session.exitKex();
    assertTrue(session.written.await(1, TimeUnit.SECONDS));
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    writer.join(1000);
    assertNull(failure.get());
    assertTrue(elapsedMs < 8,
        "Expected instant wakeup on exitKex() without 10ms polling, took " + elapsedMs + " ms");
  }
}
