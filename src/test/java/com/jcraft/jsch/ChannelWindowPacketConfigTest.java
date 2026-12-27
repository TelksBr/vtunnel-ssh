package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.Test;

class ChannelWindowPacketConfigTest {
  @Test
  void channelExposesPublicWindowAndPacketSetters() throws Exception {
    Method windowMax = Channel.class.getMethod("setLocalWindowSizeMax", int.class);
    Method window = Channel.class.getMethod("setLocalWindowSize", int.class);
    Method packet = Channel.class.getMethod("setLocalPacketSize", int.class);
    Method getPacket = Channel.class.getMethod("getLocalPacketSize");
    assertTrue(Modifier.isPublic(windowMax.getModifiers()));
    assertTrue(Modifier.isPublic(window.getModifiers()));
    assertTrue(Modifier.isPublic(packet.getModifiers()));
    assertTrue(Modifier.isPublic(getPacket.getModifiers()));
  }

  @Test
  void directTcpipDefaultsTo32KiBPacketSizeAndAdvertisesItOnOpen() throws Exception {
    Session session = new Session(new JSch(), "fixture", "127.0.0.1", 22);
    ChannelDirectTCPIP channel = new ChannelDirectTCPIP();
    channel.init();
    channel.setSession(session);
    channel.setHost("echo.vtunnel.test");
    channel.setPort(443);

    assertEquals(32768, channel.lmpsize);
    Packet open = channel.genChannelOpenPacket();
    Buffer buf = open.getBuffer();
    buf.setOffSet(5);
    assertEquals(90, buf.getByte());
    assertEquals("direct-tcpip", Util.byte2str(buf.getString()));
    assertEquals(channel.id, buf.getInt());
    assertEquals(channel.lwsize, buf.getInt());
    assertEquals(32768, buf.getInt());
  }

  @Test
  void sessionConfigControlsDirectTcpipLocalPacketSize() throws Exception {
    Session session = new Session(new JSch(), "fixture", "127.0.0.1", 22);
    session.setConfig("channel_local_packet_size", "16384");
    ChannelDirectTCPIP channel = new ChannelDirectTCPIP();
    channel.init();
    channel.setSession(session);
    channel.setHost("dnstt.vtunnel.test");
    channel.setPort(53);

    Packet open = channel.genChannelOpenPacket();
    Buffer buf = open.getBuffer();
    buf.setOffSet(5);
    buf.getByte();
    buf.getString();
    buf.getInt();
    buf.getInt();
    assertEquals(16384, buf.getInt());
  }

  @Test
  void invalidLocalPacketSizeIsRejected() {
    ChannelDirectTCPIP channel = new ChannelDirectTCPIP();
    assertThrows(IllegalArgumentException.class, () -> channel.setLocalPacketSize(0));
    assertThrows(IllegalArgumentException.class, () -> channel.setLocalPacketSize(1024));
    assertThrows(IllegalArgumentException.class, () -> channel.setLocalPacketSize(65536));
  }
}
