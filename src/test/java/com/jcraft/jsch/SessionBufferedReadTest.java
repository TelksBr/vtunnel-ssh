package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class SessionBufferedReadTest {
  private static final class CountingInputStream extends FilterInputStream {
    final AtomicInteger readCalls = new AtomicInteger();

    CountingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      readCalls.incrementAndGet();
      return super.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      readCalls.incrementAndGet();
      return super.read(b, off, len);
    }
  }

  private static byte[] buildPlainDataPackets(int count, int payloadLen) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < count; i++) {
      Buffer buf = new Buffer(payloadLen + 64);
      Packet pkt = new Packet(buf);
      pkt.reset();
      buf.putByte((byte) Session.SSH_MSG_CHANNEL_DATA);
      buf.putInt(0);
      byte[] payload = new byte[payloadLen];
      payload[0] = (byte) i;
      buf.putString(payload);
      int len = buf.index;
      int pad = (-len) & 7;
      if (pad < 8) {
        pad += 8;
      }
      int pktLen = len + pad - 4;
      buf.buffer[0] = (byte) (pktLen >>> 24);
      buf.buffer[1] = (byte) (pktLen >>> 16);
      buf.buffer[2] = (byte) (pktLen >>> 8);
      buf.buffer[3] = (byte) pktLen;
      buf.buffer[4] = (byte) pad;
      buf.skip(pad);
      out.write(buf.buffer, 0, buf.index);
    }
    return out.toByteArray();
  }

  @SuppressForbiddenApi("jdk-reflection")
  private static void attachIo(Session session, InputStream in) throws Exception {
    IO io = new IO();
    io.setInputStream(in);
    Field field = Session.class.getDeclaredField("io");
    field.setAccessible(true);
    field.set(session, io);
  }

  @Test
  void bufferedTransportInputBatchReadsManyPacketsInFewSyscalls() throws Exception {
    byte[] streamBytes = buildPlainDataPackets(64, 512);
    CountingInputStream raw = new CountingInputStream(new ByteArrayInputStream(streamBytes));
    Session session = new Session(new JSch(), "fixture", "127.0.0.1", 22);
    InputStream wrapped = session.wrapTransportInput(raw);
    assertNotSame(raw, wrapped);
    attachIo(session, wrapped);

    Buffer buf = new Buffer();
    for (int i = 0; i < 64; i++) {
      buf = session.read(buf);
      assertEquals(Session.SSH_MSG_CHANNEL_DATA, buf.getCommand() & 0xff);
      buf.getInt();
      buf.getShort();
      assertEquals(0, buf.getInt());
      byte[] payload = buf.getString();
      assertEquals(512, payload.length);
      assertEquals((byte) i, payload[0]);
    }
    assertTrue(raw.readCalls.get() <= 4,
        "Expected buffered transport to coalesce reads, got " + raw.readCalls.get());
  }

  @Test
  void bufferedTransportReturnsSmallPacketImmediatelyWithoutWaitingToFillBuffer() throws Exception {
    byte[] singlePacket = buildPlainDataPackets(1, 32);
    try (PipedOutputStream peerOut = new PipedOutputStream();
        PipedInputStream peerIn = new PipedInputStream(peerOut, 4096)) {
      Session session = new Session(new JSch(), "fixture", "127.0.0.1", 22);
      attachIo(session, session.wrapTransportInput(peerIn));
      peerOut.write(singlePacket);
      peerOut.flush();

      Buffer buf = session.read(new Buffer());
      assertEquals(Session.SSH_MSG_CHANNEL_DATA, buf.getCommand() & 0xff);
      buf.getInt();
      buf.getShort();
      buf.getInt();
      byte[] expected = new byte[32];
      assertArrayEquals(expected, buf.getString());
    }
  }

  @Test
  void optOutZeroDisablesReadBuffering() throws Exception {
    InputStream raw = new ByteArrayInputStream(new byte[0]);
    Session session = new Session(new JSch(), "fixture", "127.0.0.1", 22);
    session.setConfig("transport_read_buffer_size", "0");
    assertSame(raw, session.wrapTransportInput(raw));
  }
}
