/*
 * Copyright (c) 2002-2018 ymnk, JCraft,Inc. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted
 * provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this list of conditions
 * and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice, this list of
 * conditions and the following disclaimer in the documentation and/or other materials provided with
 * the distribution.
 *
 * 3. The names of the authors may not be used to endorse or promote products derived from this
 * software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED ``AS IS'' AND ANY EXPRESSED OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
 * LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL JCRAFT, INC. OR ANY CONTRIBUTORS TO THIS SOFTWARE BE LIABLE FOR ANY
 * DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 * LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR
 * BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT
 * LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.jcraft.jsch;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.atomic.AtomicInteger;

public abstract class Channel {

  static final int SSH_MSG_CHANNEL_OPEN_CONFIRMATION = 91;
  static final int SSH_MSG_CHANNEL_OPEN_FAILURE = 92;
  static final int SSH_MSG_CHANNEL_WINDOW_ADJUST = 93;

  static final int SSH_OPEN_ADMINISTRATIVELY_PROHIBITED = 1;
  static final int SSH_OPEN_CONNECT_FAILED = 2;
  static final int SSH_OPEN_UNKNOWN_CHANNEL_TYPE = 3;
  static final int SSH_OPEN_RESOURCE_SHORTAGE = 4;

  private static final AtomicInteger index = new AtomicInteger();

  int id;
  volatile int recipient = -1;
  protected byte[] type = Util.str2byte("foo");
  volatile int lwsize_max = 0x100000;
  volatile int lwsize = lwsize_max; // local initial window size
  volatile int lmpsize = 0x4000; // local maximum packet size

  volatile long rwsize = 0; // remote initial window size
  volatile int rmpsize = 0; // remote maximum packet size

  IO io = null;
  Thread thread = null;

  volatile boolean eof_local = false;
  volatile boolean eof_remote = false;

  volatile boolean close = false;
  volatile boolean connected = false;
  volatile boolean open_confirmation = false;

  volatile int exitstatus = -1;
  volatile String exitsignal = null;

  volatile int reply = 0;
  volatile int connectTimeout = 0;

  protected Session session;

  // Keep potentially blocking data/lifecycle writes separate from incoming credit updates.
  final Object sendLock = new Object();

  private final Object receiveLock = new Object();
  private final Object receiveCreditLock = new Object();
  private ChannelReceiveBuffer receiveInput, receiveExtInput;
  private long receiveReservation;
  private int receiveCapacity, receiveBuffered, receiveConsumed;
  private boolean receiveEnded;
  private boolean receiveAllocated;
  private volatile ChannelWritableListener writableListener;

  int notifyme = 0;

  Channel() {
    // OpenSSH 8.0 introduced a bug that rejected channels with an ID that exceeds INT_MAX.
    // See https://github.com/openssh/openssh-portable/commit/7ec5cb4.
    // This bug was later resolved in OpenSSH 8.2.
    // See https://github.com/openssh/openssh-portable/commit/0ecd20b.
    // To allow compability, cap the ID value to not exceed INT_MAX.
    id = index.getAndIncrement() & Integer.MAX_VALUE;
  }

  synchronized void setRecipient(int foo) {
    this.recipient = foo;
    if (notifyme > 0)
      notifyAll();
  }

  int getRecipient() {
    return recipient;
  }

  void init() throws JSchException {}

  public void connect() throws JSchException {
    connect(0);
  }

  public void connect(int connectTimeout) throws JSchException {
    this.connectTimeout = connectTimeout;
    try {
      sendChannelOpen();
      start();
    } catch (Exception e) {
      connected = false;
      disconnect();
      if (e instanceof JSchException)
        throw (JSchException) e;
      throw new JSchException(e.toString(), e);
    }
  }

  public void setXForwarding(boolean foo) {}

  public void start() throws JSchException {}

  public boolean isEOF() {
    return eof_remote;
  }

  void getData(Buffer buf) {
    setRecipient(buf.getInt());
    setRemoteWindowSize(buf.getUInt());
    setRemotePacketSize(buf.getInt());
  }

  public void setInputStream(InputStream in) {
    io.setInputStream(in, false);
  }

  public void setInputStream(InputStream in, boolean dontclose) {
    io.setInputStream(in, dontclose);
  }

  public void setOutputStream(OutputStream out) {
    requireCustomReceiveSink(false);
    io.setOutputStream(out, false);
  }

  public void setOutputStream(OutputStream out, boolean dontclose) {
    requireCustomReceiveSink(false);
    io.setOutputStream(out, dontclose);
  }

  public void setExtOutputStream(OutputStream out) {
    requireCustomReceiveSink(true);
    io.setExtOutputStream(out, false);
  }

  public void setExtOutputStream(OutputStream out, boolean dontclose) {
    requireCustomReceiveSink(true);
    io.setExtOutputStream(out, dontclose);
  }

  public InputStream getInputStream() throws IOException {
    if (!"no".equals(session.getConfig("channel_receive_isolation")))
      return createReceiveStream(false);
    Session _session = this.session;
    if (_session != null && isConnected() && _session.getLogger().isEnabled(Logger.WARN)) {
      _session.getLogger().log(Logger.WARN, "getInputStream() should be called before connect()");
    }

    int max_input_buffer_size = 32 * 1024;
    try {
      max_input_buffer_size = Integer.parseInt(getSession().getConfig("max_input_buffer_size"));
    } catch (Exception e) {
    }
    PipedInputStream in = new MyPipedInputStream(32 * 1024, // this value should be customizable.
        max_input_buffer_size);
    boolean resizable = 32 * 1024 < max_input_buffer_size;
    io.setOutputStream(new PassiveOutputStream(in, resizable), false);
    return in;
  }

  public InputStream getExtInputStream() throws IOException {
    if (!"no".equals(session.getConfig("channel_receive_isolation")))
      return createReceiveStream(true);
    Session _session = this.session;
    if (_session != null && isConnected() && _session.getLogger().isEnabled(Logger.WARN)) {
      _session.getLogger().log(Logger.WARN,
          "getExtInputStream() should be called before connect()");
    }

    int max_input_buffer_size = 32 * 1024;
    try {
      max_input_buffer_size = Integer.parseInt(getSession().getConfig("max_input_buffer_size"));
    } catch (Exception e) {
    }
    PipedInputStream in = new MyPipedInputStream(32 * 1024, // this value should be customizable.
        max_input_buffer_size);
    boolean resizable = 32 * 1024 < max_input_buffer_size;
    io.setExtOutputStream(new PassiveOutputStream(in, resizable), false);
    return in;
  }

  public OutputStream getOutputStream() throws IOException {

    final Channel channel = this;
    OutputStream out = new OutputStream() {
      private int dataLen = 0;
      private Buffer buffer = null;
      private Packet packet = null;
      private boolean closed = false;

      private synchronized void init() throws IOException {
        buffer = new Buffer(rmpsize);
        packet = new Packet(buffer);

        byte[] _buf = buffer.buffer;
        try {
          if (_buf.length - (14 + 0) - getSession().getBufferMargin() <= 0) {
            buffer = null;
            packet = null;
            throw new IOException("failed to initialize the channel.");
          }
        } catch (JSchException e) {
          throw new IOException("failed to initialize the channel.", e);
        }
      }

      byte[] b = new byte[1];

      @Override
      public void write(int w) throws IOException {
        b[0] = (byte) w;
        write(b, 0, 1);
      }

      @Override
      public void write(byte[] buf, int s, int l) throws IOException {
        if (packet == null) {
          init();
        }

        if (closed) {
          throw new IOException("Already closed");
        }

        byte[] _buf = buffer.buffer;
        int _bufl = _buf.length;
        try {
          while (l > 0) {
            int _l = l;
            int buffer_margin = getSession().getBufferMargin();
            if (l > _bufl - (14 + dataLen) - buffer_margin) {
              _l = _bufl - (14 + dataLen) - buffer_margin;
            }

            if (_l <= 0) {
              flush();
              continue;
            }

            System.arraycopy(buf, s, _buf, 14 + dataLen, _l);
            dataLen += _l;
            s += _l;
            l -= _l;
          }
        } catch (JSchException e) {
          throw new IOException(e.toString(), e);
        }
      }

      @Override
      public void flush() throws IOException {
        if (closed) {
          throw new IOException("Already closed");
        }
        if (dataLen == 0)
          return;
        packet.reset();
        buffer.putByte((byte) Session.SSH_MSG_CHANNEL_DATA);
        buffer.putInt(recipient);
        buffer.putInt(dataLen);
        buffer.skip(dataLen);
        try {
          int foo = dataLen;
          dataLen = 0;
          synchronized (channel.sendLock) {
            if (!channel.close)
              getSession().write(packet, channel, foo);
          }
        } catch (Exception e) {
          close();
          throw new IOException(e.toString(), e);
        }
      }

      @Override
      public void close() throws IOException {
        if (packet == null) {
          try {
            init();
          } catch (IOException e) {
            // close should be finished silently.
            return;
          }
        }
        if (closed) {
          return;
        }
        if (dataLen > 0) {
          flush();
        }
        channel.eof();
        closed = true;
      }
    };
    return out;
  }

  static class MyPipedInputStream extends PipedInputStream {
    private int BUFFER_SIZE = 1024;
    private int max_buffer_size = BUFFER_SIZE;

    MyPipedInputStream() throws IOException {
      super();
    }

    MyPipedInputStream(int size) throws IOException {
      super();
      buffer = new byte[size];
      BUFFER_SIZE = size;
      max_buffer_size = size;
    }

    MyPipedInputStream(int size, int max_buffer_size) throws IOException {
      this(size);
      this.max_buffer_size = max_buffer_size;
    }

    MyPipedInputStream(PipedOutputStream out) throws IOException {
      super(out);
    }

    MyPipedInputStream(PipedOutputStream out, int size) throws IOException {
      super(out);
      buffer = new byte[size];
      BUFFER_SIZE = size;
    }

    @Override
    public synchronized int read() throws IOException {
      int value = super.read();
      if (value >= 0) {
        // Bulk reads on the JDK and Android also delegate here for their first byte. Their
        // monitor stays held until the bulk copy finishes, so one notification wakes the producer
        // after space is freed, without duplicate notifications on the hot bulk-read path.
        notifyAll();
      }
      return value;
    }

    /*
     * TODO: We should have our own Piped[I/O]Stream implementation. Before accepting data, JDK's
     * PipedInputStream will check the existence of reader thread, and if it is not alive, the
     * stream will be closed. That behavior may cause the problem if multiple threads make access to
     * it.
     */
    public synchronized void updateReadSide() throws IOException {
      if (available() != 0) { // not empty
        return;
      }
      in = 0;
      out = 0;
      buffer[in++] = 0;
      read();
    }

    private int freeSpace() {
      int size = 0;
      if (out < in) {
        size = buffer.length - in;
      } else if (in < out) {
        if (in == -1)
          size = buffer.length;
        else
          size = out - in;
      }
      return size;
    }

    synchronized void checkSpace(int len) throws IOException {
      int size = freeSpace();
      if (size < len) {
        int datasize = buffer.length - size;
        int foo = buffer.length;
        while ((foo - datasize) < len) {
          foo *= 2;
        }

        if (foo > max_buffer_size) {
          foo = max_buffer_size;
        }
        if ((foo - datasize) < len)
          return;

        byte[] tmp = new byte[foo];
        if (out < in) {
          System.arraycopy(buffer, 0, tmp, 0, buffer.length);
        } else if (in < out) {
          if (in == -1) {
          } else {
            System.arraycopy(buffer, 0, tmp, 0, in);
            System.arraycopy(buffer, out, tmp, tmp.length - (buffer.length - out),
                (buffer.length - out));
            out = tmp.length - (buffer.length - out);
          }
        } else if (in == out) {
          // A full ring can start anywhere. Linearize both segments before growing;
          // keeping out unchanged would discard the unread prefix before out.
          System.arraycopy(buffer, out, tmp, 0, buffer.length - out);
          System.arraycopy(buffer, 0, tmp, buffer.length - out, out);
          out = 0;
          in = buffer.length;
        }
        buffer = tmp;
      } else if (buffer.length == size && size > BUFFER_SIZE) {
        int i = size / 2;
        if (i < BUFFER_SIZE)
          i = BUFFER_SIZE;
        byte[] tmp = new byte[i];
        buffer = tmp;
      }
    }
  }

  static final int MIN_LOCAL_PACKET_SIZE = 4096;
  static final int MAX_LOCAL_PACKET_SIZE = 32768;

  public void setLocalWindowSizeMax(int foo) {
    this.lwsize_max = foo;
  }

  public int getLocalWindowSizeMax() {
    return this.lwsize_max;
  }

  public void setLocalWindowSize(int foo) {
    this.lwsize = foo;
  }

  public int getLocalWindowSize() {
    return this.lwsize;
  }

  public void setLocalPacketSize(int foo) {
    if (foo < MIN_LOCAL_PACKET_SIZE || foo > MAX_LOCAL_PACKET_SIZE) {
      throw new IllegalArgumentException("Local packet size must be between "
          + MIN_LOCAL_PACKET_SIZE + " and " + MAX_LOCAL_PACKET_SIZE + ": " + foo);
    }
    this.lmpsize = foo;
  }

  public int getLocalPacketSize() {
    return this.lmpsize;
  }

  synchronized void setRemoteWindowSize(long foo) {
    this.rwsize = foo;
  }

  public long getRemoteWindowSize() {
    return this.rwsize;
  }

  public void setWritableListener(ChannelWritableListener listener) {
    this.writableListener = listener;
  }

  void notifyWritable() {
    ChannelWritableListener listener = this.writableListener;
    if (listener != null) {
      listener.onChannelWritable(this);
    }
  }

  /**
   * Attempts to enqueue up to {@code length} bytes of {@code SSH_MSG_CHANNEL_DATA} without blocking
   * on remote window exhaustion, per-channel async writer backpressure, or session rekey.
   *
   * @return number of bytes accepted (in {@code [0, length]}). {@code 0} indicates temporary
   *         backpressure; callers should wait for {@link #setWritableListener} before retrying.
   * @throws IOException if the channel or underlying session is closed or broken.
   */
  public int tryWriteData(byte[] buf, int offset, int length) throws IOException {
    Session _session;
    try {
      _session = getSession();
    } catch (JSchException e) {
      throw new IOException("session is not available", e);
    }
    return _session.tryWriteChannelData(this, buf, offset, length);
  }

  /**
   * Sends {@code SSH_MSG_CHANNEL_EOF} without closing the remote-to-local receive direction (RFC
   * 4254 half-close).
   */
  public void sendEof() {
    eof();
  }

  void addRemoteWindowSize(long foo) {
    boolean becamePositive;
    synchronized (this) {
      this.rwsize += foo;
      becamePositive = this.rwsize > 0;
      if (notifyme > 0)
        notifyAll();
    }
    if (becamePositive) {
      notifyWritable();
    }
  }

  void setRemotePacketSize(int foo) {
    this.rmpsize = foo;
  }

  abstract void run();

  void write(byte[] foo) throws IOException {
    write(foo, 0, foo.length);
  }

  private InputStream createReceiveStream(boolean extended) throws IOException {
    synchronized (receiveLock) {
      if (connected || receiveCapacity != 0 || receiveEnded)
        throw new IOException("Configure SSH receive streams before connecting");
      if ((extended ? receiveExtInput : receiveInput) != null)
        throw new IOException("SSH receive stream already configured");
      final ChannelReceiveBuffer input = new ChannelReceiveBuffer(this);
      OutputStream sink = new OutputStream() {
        @Override
        public void write(int value) throws IOException {
          write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
          input.offer(bytes, offset, length);
        }

        @Override
        public void close() {
          input.end();
        }
      };
      if (extended) {
        receiveExtInput = input;
        io.setExtOutputStream(sink, false);
      } else {
        receiveInput = input;
        io.setOutputStream(sink, false);
      }
      return input;
    }
  }

  private void requireCustomReceiveSink(boolean extended) {
    synchronized (receiveLock) {
      if ((extended ? receiveExtInput : receiveInput) != null)
        throw new IllegalStateException(
            "Choose either managed SSH input or a custom output stream");
    }
  }

  void prepareReceive() throws IOException {
    synchronized (receiveLock) {
      if (receiveInput == null && receiveExtInput == null)
        return;
      if (receiveEnded)
        throw new IOException("SSH receive channel is closed");
      if (receiveCapacity == 0) {
        if (lwsize_max <= 0 || lwsize != lwsize_max)
          throw new IOException("Invalid SSH receive window");
        // Two streams can each retain a partially consumed head and a partial tail.
        long reservation = (long) lwsize_max + 4L * ChannelReceiveBuffer.SEGMENT;
        String policy = session.getConfig("channel_receive_budget_policy");
        if (policy != null && !"allocated".equals(policy) && !"reserve".equals(policy))
          throw new IOException("Invalid SSH receive budget policy");
        receiveAllocated = !"reserve".equals(policy);
        session.reserveReceiveMemory(receiveAllocated ? 0 : reservation);
        receiveCapacity = lwsize_max;
        receiveReservation = receiveAllocated ? 0 : reservation;
      }
    }
  }

  boolean receiveData(byte[] bytes, int offset, int length, boolean extended) throws IOException {
    if (receiveInput == null && receiveExtInput == null)
      return false;
    prepareReceive();
    ChannelReceiveBuffer input = extended ? receiveExtInput : receiveInput;
    synchronized (receiveLock) {
      if (receiveEnded || length < 0 || length > lwsize
          || length > receiveCapacity - receiveBuffered)
        throw new IOException("SSH channel exceeded its receive window");
      lwsize -= length;
      receiveBuffered += length;
      if (input != null) {
        try {
          session.deliverBufferedChannelData(input, bytes, offset, length);
        } catch (IOException failure) {
          receiveBuffered -= length;
          receiveEnded = true;
          if (receiveInput != null)
            receiveBuffered -= receiveInput.fail(failure);
          if (receiveExtInput != null)
            receiveBuffered -= receiveExtInput.fail(failure);
          releaseReceiveIfDrained();
          throw failure;
        }
        return true;
      }
    }
    // Custom OutputStreams retain synchronous delivery semantics.
    session.deliverChannelData(this, bytes, offset, length, extended);
    consumeReceiveBytes(length);
    return true;
  }

  void reserveReceiveSegments(long bytes) throws IOException {
    if (receiveAllocated && bytes > 0)
      session.reserveReceiveMemory(bytes);
  }

  void releaseReceiveSegments(long bytes) {
    if (receiveAllocated && bytes > 0)
      session.releaseReceiveMemory(bytes);
  }

  byte[] acquireReceiveSegment() {
    Session _session = this.session;
    return _session != null ? _session.acquireReceiveSegment()
        : new byte[ChannelReceiveBuffer.SEGMENT];
  }

  void releaseReceiveSegment(byte[] segment) {
    Session _session = this.session;
    if (_session != null && segment != null) {
      _session.releaseReceiveSegment(segment);
    }
  }

  void consumeReceiveBytes(int count) throws IOException {
    synchronized (receiveCreditLock) {
      int adjustment = 0;
      synchronized (receiveLock) {
        receiveBuffered -= count;
        receiveConsumed += count;
        if (!receiveEnded && !close && receiveConsumed >= Math.min(262144, receiveCapacity / 4)) {
          adjustment = receiveConsumed;
          receiveConsumed = 0;
          lwsize += adjustment;
        }
        releaseReceiveIfDrained();
      }
      if (adjustment > 0) {
        try {
          session.sendChannelReceiveCredit(this, adjustment);
        } catch (Exception failure) {
          disconnect();
          throw new IOException("Failed to restore SSH receive credit", failure);
        }
      }
    }
  }

  void discardReceiveBytes(int count) {
    synchronized (receiveLock) {
      receiveBuffered -= count;
      releaseReceiveIfDrained();
    }
  }

  private void endReceive() {
    synchronized (receiveLock) {
      receiveEnded = true;
      if (receiveInput != null)
        receiveInput.end();
      if (receiveExtInput != null)
        receiveExtInput.end();
      releaseReceiveIfDrained();
    }
  }

  private void releaseReceiveIfDrained() {
    if (receiveEnded && receiveBuffered == 0 && receiveReservation != 0) {
      session.releaseReceiveMemory(receiveReservation);
      receiveReservation = 0;
    }
  }

  void write(byte[] foo, int s, int l) throws IOException {
    try {
      io.put(foo, s, l);
    } catch (NullPointerException e) {
    }
  }

  void write_ext(byte[] foo, int s, int l) throws IOException {
    try {
      io.put_ext(foo, s, l);
    } catch (NullPointerException e) {
    }
  }

  void eof_remote() {
    eof_remote = true;
    endReceive();
    try {
      io.out_close();
    } catch (NullPointerException e) {
    }
  }

  void eof() {
    if (eof_local)
      return;
    eof_local = true;

    int i = getRecipient();
    if (i == -1)
      return;

    try {
      Buffer buf = new Buffer(100);
      Packet packet = new Packet(buf);
      packet.reset();
      buf.putByte((byte) Session.SSH_MSG_CHANNEL_EOF);
      buf.putInt(i);
      synchronized (sendLock) {
        if (!close)
          getSession().writeChannelControl(packet, this);
      }
    } catch (Exception e) {
      // System.err.println("Channel.eof");
      // e.printStackTrace();
    }
    /*
     * if(!isConnected()){ disconnect(); }
     */
  }

  /*
   * http://www1.ietf.org/internet-drafts/draft-ietf-secsh-connect-24.txt
   *
   * 5.3 Closing a Channel When a party will no longer send more data to a channel, it SHOULD send
   * SSH_MSG_CHANNEL_EOF.
   *
   * byte SSH_MSG_CHANNEL_EOF uint32 recipient_channel
   *
   * No explicit response is sent to this message. However, the application may send EOF to whatever
   * is at the other end of the channel. Note that the channel remains open after this message, and
   * more data may still be sent in the other direction. This message does not consume window space
   * and can be sent even if no window space is available.
   *
   * When either party wishes to terminate the channel, it sends SSH_MSG_CHANNEL_CLOSE. Upon
   * receiving this message, a party MUST send back a SSH_MSG_CHANNEL_CLOSE unless it has already
   * sent this message for the channel. The channel is considered closed for a party when it has
   * both sent and received SSH_MSG_CHANNEL_CLOSE, and the party may then reuse the channel number.
   * A party MAY send SSH_MSG_CHANNEL_CLOSE without having sent or received SSH_MSG_CHANNEL_EOF.
   *
   * byte SSH_MSG_CHANNEL_CLOSE uint32 recipient_channel
   *
   * This message does not consume window space and can be sent even if no window space is
   * available.
   *
   * It is recommended that any data sent before this message is delivered to the actual
   * destination, if possible.
   */

  void close() {
    if (close)
      return;
    close = true;
    eof_local = eof_remote = true;

    int i = getRecipient();
    if (i == -1)
      return;

    try {
      Buffer buf = new Buffer(100);
      Packet packet = new Packet(buf);
      packet.reset();
      buf.putByte((byte) Session.SSH_MSG_CHANNEL_CLOSE);
      buf.putInt(i);
      synchronized (sendLock) {
        getSession().writeChannelControl(packet, this);
      }
    } catch (Exception e) {
      // e.printStackTrace();
    } finally {
      notifyWritable();
    }
  }

  public boolean isClosed() {
    return close;
  }

  public void disconnect() {
    // System.err.println(this+":disconnect "+io+" "+connected);
    // Thread.dumpStack();

    try {

      synchronized (this) {
        if (!connected) {
          return;
        }
        connected = false;
      }

      close();

      eof_remote = eof_local = true;

      thread = null;

      try {
        if (io != null) {
          io.close();
        }
      } catch (Exception e) {
        // e.printStackTrace();
      }
      // io=null;
    } finally {
      endReceive();
      Session _session = this.session;
      if (_session != null) {
        _session.delChannel(this);
      }
    }
  }

  public boolean isConnected() {
    Session _session = this.session;
    if (_session != null) {
      return _session.isConnected() && connected;
    }
    return false;
  }

  // public String toString(){
  // return "Channel: type="+new
  // String(type)+",id="+id+",recipient="+recipient+",window_size="+window_size+",packet_size="+packet_size;
  // }

  /*
   * class OutputThread extends Thread{ Channel c; OutputThread(Channel c){ this.c=c;} public void
   * run(){c.output_thread();} }
   */

  static class PassiveInputStream extends MyPipedInputStream {
    PipedOutputStream os;

    PassiveInputStream(PipedOutputStream out, int size) throws IOException {
      super(out, size);
      this.os = out;
    }

    PassiveInputStream(PipedOutputStream out) throws IOException {
      super(out);
      this.os = out;
    }

    @Override
    public void close() throws IOException {
      if (this.os != null) {
        this.os.close();
      }
      this.os = null;
    }
  }

  static class PassiveOutputStream extends PipedOutputStream {
    private MyPipedInputStream _sink = null;

    PassiveOutputStream(PipedInputStream in, boolean resizable_buffer) throws IOException {
      super(in);
      if (resizable_buffer && (in instanceof MyPipedInputStream)) {
        this._sink = (MyPipedInputStream) in;
      }
    }

    @Override
    public void write(int b) throws IOException {
      if (_sink != null) {
        _sink.checkSpace(1);
      }
      super.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (_sink != null) {
        _sink.checkSpace(len);
      }
      super.write(b, off, len);
    }
  }

  void setExitStatus(int status) {
    exitstatus = status;
  }

  public int getExitStatus() {
    return exitstatus;
  }

  void setExitSignal(String signal) {
    exitsignal = signal;
  }

  public String getExitSignal() {
    return exitsignal;
  }

  void setSession(Session session) {
    this.session = session;
  }

  public Session getSession() throws JSchException {
    Session _session = session;
    if (_session == null) {
      throw new JSchException("session is not available");
    }
    return _session;
  }

  public int getId() {
    return id;
  }

  protected void sendOpenConfirmation() throws Exception {
    Buffer buf = new Buffer(200);
    Packet packet = new Packet(buf);
    packet.reset();
    buf.putByte((byte) SSH_MSG_CHANNEL_OPEN_CONFIRMATION);
    buf.putInt(getRecipient());
    buf.putInt(id);
    buf.putInt(lwsize);
    buf.putInt(lmpsize);
    getSession().write(packet);
  }

  protected void sendOpenFailure(int reasoncode) {
    try {
      Buffer buf = new Buffer(200);
      Packet packet = new Packet(buf);
      packet.reset();
      buf.putByte((byte) SSH_MSG_CHANNEL_OPEN_FAILURE);
      buf.putInt(getRecipient());
      buf.putInt(reasoncode);
      buf.putString(Util.str2byte("open failed"));
      buf.putString(Util.empty);
      getSession().write(packet);
    } catch (Exception e) {
    }
  }

  protected Packet genChannelOpenPacket() {
    Buffer buf = new Buffer(200);
    Packet packet = new Packet(buf);
    // byte SSH_MSG_CHANNEL_OPEN(90)
    // string channel type //
    // uint32 sender channel // 0
    // uint32 initial window size // 0x100000(65536)
    // uint32 maxmum packet size // 0x4000(16384)
    packet.reset();
    buf.putByte((byte) 90);
    buf.putString(this.type);
    buf.putInt(this.id);
    buf.putInt(this.lwsize);
    buf.putInt(this.lmpsize);
    return packet;
  }

  protected void sendChannelOpen() throws Exception {
    Session _session = getSession();
    if (!_session.isConnected()) {
      throw new JSchException("session is down");
    }

    prepareReceive();
    Packet packet = genChannelOpenPacket();
    _session.write(packet);

    int retry = 2000;
    long start = System.currentTimeMillis();
    long timeout = connectTimeout;
    if (timeout != 0L)
      retry = 1;
    synchronized (this) {
      while (this.getRecipient() == -1 && _session.isConnected() && retry > 0) {
        if (timeout > 0L) {
          if ((System.currentTimeMillis() - start) > timeout) {
            retry = 0;
            continue;
          }
        }
        try {
          long t = timeout == 0L ? 10L : timeout;
          this.notifyme = 1;
          wait(t);
        } catch (InterruptedException e) {
        } finally {
          this.notifyme = 0;
        }
        retry--;
      }
    }
    if (!_session.isConnected()) {
      throw new JSchException("session is down");
    }
    if (this.getRecipient() == -1) { // timeout
      throw new JSchException("channel is not opened.");
    }
    if (this.open_confirmation == false) { // SSH_MSG_CHANNEL_OPEN_FAILURE
      throw new JSchException("channel is not opened.");
    }
    connected = true;
  }
}
