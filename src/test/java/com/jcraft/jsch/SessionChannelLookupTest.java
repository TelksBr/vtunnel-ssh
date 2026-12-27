package com.jcraft.jsch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jcraft.jsch.annotations.SuppressForbiddenApi;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class SessionChannelLookupTest {
  private static final class OpenSession extends Session {
    OpenSession() throws Exception {
      super(new JSch(), "fixture", "127.0.0.1", 22);
      setConnected(true);
    }

    @SuppressForbiddenApi("jdk-reflection")
    void setConnected(boolean value) throws Exception {
      Field field = Session.class.getDeclaredField("isConnected");
      field.setAccessible(true);
      field.setBoolean(this, value);
    }
  }

  @Test
  @SuppressForbiddenApi("jdk-reflection")
  void sessionStoresChannelsInConcurrentMapForO1Lookup() throws Exception {
    Field channelsField = Session.class.getDeclaredField("channels");
    assertTrue(Map.class.isAssignableFrom(channelsField.getType()),
        "Expected Session.channels to be a Map for O(1) lookup, was " + channelsField.getType());
    OpenSession session = new OpenSession();
    channelsField.setAccessible(true);
    assertTrue(channelsField.get(session) instanceof ConcurrentHashMap);
  }

  @Test
  void channelLifecycleLookupRemoveAndDisconnectWorkFor256Channels() throws Exception {
    OpenSession session = new OpenSession();
    List<Channel> opened = new ArrayList<>();
    for (int i = 0; i < 256; i++) {
      Channel c = session.openChannel("direct-tcpip");
      assertNotNull(c);
      c.connected = true;
      opened.add(c);
      assertSame(c, session.getChannelById(c.getId()));
    }

    Channel removed = opened.remove(100);
    session.delChannel(removed);
    assertNull(session.getChannelById(removed.getId()));

    session.disconnect();
    for (Channel c : opened) {
      assertEquals(false, c.isConnected());
      assertNull(session.getChannelById(c.getId()));
    }
  }
}
