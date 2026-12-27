/*
 * Copyright (c) 2026 TelksBr. All rights reserved.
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
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED
 * TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT
 * LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.jcraft.jsch;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Single-writer SSH transport scheduler with control-frame preemption, per-channel Deficit Round
 * Robin (DRR) fairness, strict per-channel DATA -> EOF -> CLOSE ordering, and write coalescing.
 */
final class SessionWriter {
  static final int DEFAULT_CHANNEL_QUEUE_LIMIT = 65536;
  static final int DRR_QUANTUM = 32768;
  static final int COALESCE_TARGET = 49152;
  static final int INITIAL_COALESCE_CAPACITY = 65536;

  private static final class QueuedFrame {
    final Packet packet;
    final int command;
    final int logicalSize;
    final Channel windowChannel;
    final boolean kexAllowed;
    final boolean syncBarrier;
    boolean completed;
    Exception error;

    QueuedFrame(Packet packet, int command, int logicalSize, Channel windowChannel,
        boolean kexAllowed, boolean syncBarrier) {
      this.packet = packet;
      this.command = command;
      this.logicalSize = logicalSize;
      this.windowChannel = windowChannel;
      this.kexAllowed = kexAllowed;
      this.syncBarrier = syncBarrier;
    }
  }

  private static final class ChannelQueue {
    final Channel channel;
    final ArrayDeque<QueuedFrame> frames = new ArrayDeque<>();
    int queuedBytes = 0;
    int deficit = 0;
    int waiters = 0;
    boolean inActiveRing = false;
    boolean notifyPending = false;

    ChannelQueue(Channel channel) {
      this.channel = channel;
    }
  }

  private final Session session;
  private final int channelQueueLimit;
  private final Object queueLock = new Object();
  private final ArrayDeque<QueuedFrame> controlQueue = new ArrayDeque<>();
  private final Map<Channel, ChannelQueue> channelQueues = new IdentityHashMap<>();
  private final ArrayDeque<ChannelQueue> activeChannels = new ArrayDeque<>();
  private byte[] coalesceBuffer = new byte[INITIAL_COALESCE_CAPACITY];
  private Thread writerThread;
  private volatile boolean closed = false;
  private volatile Exception failure = null;

  SessionWriter(Session session, int channelQueueLimit) {
    this.session = session;
    this.channelQueueLimit = Math.max(16384, channelQueueLimit);
  }

  void start() {
    synchronized (queueLock) {
      if (writerThread != null || closed) {
        return;
      }
      Thread t = session.getThreadFactory().newThread(this::runLoop);
      t.setName("SSH writer " + session.getHost());
      if (session.daemon_thread) {
        t.setDaemon(true);
      }
      writerThread = t;
      t.start();
    }
  }

  void signalKexStateChanged() {
    synchronized (queueLock) {
      queueLock.notifyAll();
    }
  }

  boolean canAcceptNonBlocking(Channel dataChannel) throws Exception {
    synchronized (queueLock) {
      throwIfFailedOrClosed();
      ChannelQueue cq = channelQueues.get(dataChannel);
      if (cq != null && cq.queuedBytes >= channelQueueLimit) {
        cq.notifyPending = true;
        return false;
      }
      return true;
    }
  }

  boolean tryEnqueueOwnedData(Packet ownedPacket, Channel dataChannel) throws Exception {
    int cmd = ownedPacket.buffer.getCommand() & 0xff;
    int index = ownedPacket.buffer.index;
    QueuedFrame frame = new QueuedFrame(ownedPacket, cmd, index, null, false, false);

    synchronized (queueLock) {
      throwIfFailedOrClosed();
      if (dataChannel.close || !dataChannel.isConnected()) {
        throw new IOException("channel is broken");
      }
      ChannelQueue cq = channelQueues.get(dataChannel);
      if (cq != null && cq.queuedBytes >= channelQueueLimit) {
        cq.notifyPending = true;
        return false;
      }
      if (cq == null) {
        cq = new ChannelQueue(dataChannel);
        channelQueues.put(dataChannel, cq);
      }
      cq.frames.addLast(frame);
      cq.queuedBytes += frame.logicalSize;
      if (!cq.inActiveRing) {
        cq.inActiveRing = true;
        activeChannels.addLast(cq);
      }
      queueLock.notifyAll();
      return true;
    }
  }

  void enqueue(Packet sourcePacket, Channel dataChannel, Channel windowChannel,
      boolean channelOrderedControl) throws Exception {
    int cmd = sourcePacket.buffer.getCommand() & 0xff;
    boolean kexAllowed = isKexControlCommand(cmd);
    boolean syncBarrier = kexAllowed || cmd == Session.SSH_MSG_DISCONNECT;

    // Copy unencrypted payload so caller may immediately reuse or unshift its Packet/Buffer.
    int index = sourcePacket.buffer.index;
    int margin = Math.max(128, session.getBufferMargin() + 64);
    byte[] copy = new byte[index + margin];
    System.arraycopy(sourcePacket.buffer.buffer, 0, copy, 0, index);
    Buffer copyBuf = new Buffer(copy);
    copyBuf.index = index;
    Packet copyPacket = new Packet(copyBuf);
    QueuedFrame frame =
        new QueuedFrame(copyPacket, cmd, index, windowChannel, kexAllowed, syncBarrier);

    SessionFlowMetrics metrics = session.getFlowMetrics();
    synchronized (queueLock) {
      throwIfFailedOrClosed();
      if (dataChannel != null && !channelOrderedControl) {
        ChannelQueue cq = channelQueues.get(dataChannel);
        if (cq == null) {
          cq = new ChannelQueue(dataChannel);
          channelQueues.put(dataChannel, cq);
        }
        cq.waiters++;
        try {
          while (!closed && failure == null && cq.queuedBytes >= channelQueueLimit) {
            if (dataChannel.close || !dataChannel.isConnected()) {
              throw new IOException("channel is broken");
            }
            long waiting =
                metrics != null ? metrics.begin(SessionFlowMetrics.Phase.WRITE_QUEUE_WAIT) : 0;
            try {
              queueLock.wait(50);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new InterruptedIOException("interrupted while waiting for writer queue");
            } finally {
              if (metrics != null) {
                metrics.end(SessionFlowMetrics.Phase.WRITE_QUEUE_WAIT, waiting);
              }
            }
          }
          throwIfFailedOrClosed();
          if (dataChannel.close || !dataChannel.isConnected()) {
            throw new IOException("channel is broken");
          }
          cq.frames.addLast(frame);
          cq.queuedBytes += frame.logicalSize;
          if (!cq.inActiveRing) {
            cq.inActiveRing = true;
            activeChannels.addLast(cq);
          }
        } finally {
          cq.waiters--;
          if (cq.frames.isEmpty() && cq.waiters == 0 && !cq.inActiveRing) {
            channelQueues.remove(dataChannel);
          }
        }
      } else if (dataChannel != null && channelOrderedControl) {
        ChannelQueue cq = channelQueues.get(dataChannel);
        if (cq != null && !cq.frames.isEmpty()) {
          // Keep EOF/CLOSE strictly ordered after queued DATA on the same channel.
          cq.frames.addLast(frame);
          cq.queuedBytes += frame.logicalSize;
          if (!cq.inActiveRing) {
            cq.inActiveRing = true;
            activeChannels.addLast(cq);
          }
        } else {
          controlQueue.addLast(frame);
        }
      } else {
        controlQueue.addLast(frame);
      }
      queueLock.notifyAll();

      if (syncBarrier) {
        while (!frame.completed && !closed && failure == null) {
          try {
            queueLock.wait(50);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while waiting for SSH barrier flush");
          }
        }
        if (frame.error != null) {
          throw frame.error;
        }
        if (!frame.completed) {
          throwIfFailedOrClosed();
        }
      }
    }
  }

  private void throwIfFailedOrClosed() throws Exception {
    if (failure != null) {
      throw failure;
    }
    if (closed) {
      throw new IOException("SSH session writer is closed");
    }
  }

  private static boolean isKexControlCommand(int cmd) {
    return cmd == Session.SSH_MSG_KEXINIT || cmd == Session.SSH_MSG_NEWKEYS
        || cmd == Session.SSH_MSG_KEXDH_INIT || cmd == Session.SSH_MSG_KEXDH_REPLY
        || cmd == Session.SSH_MSG_KEX_DH_GEX_GROUP || cmd == Session.SSH_MSG_KEX_DH_GEX_INIT
        || cmd == Session.SSH_MSG_KEX_DH_GEX_REPLY || cmd == Session.SSH_MSG_KEX_DH_GEX_REQUEST;
  }

  private void runLoop() {
    List<QueuedFrame> batchBarriers = new ArrayList<>(4);
    try {
      while (true) {
        QueuedFrame first = takeNextFrame(true);
        if (first == null) {
          return;
        }
        int coalesceLen = 0;
        int batchPackets = 0;
        batchBarriers.clear();

        QueuedFrame current = first;
        while (current != null) {
          boolean encoded = session.encodeForAsyncWriter(current.packet, current.windowChannel);
          if (encoded) {
            int encodedLen = current.packet.buffer.index;
            ensureCoalesceCapacity(coalesceLen + encodedLen);
            System.arraycopy(current.packet.buffer.buffer, 0, coalesceBuffer, coalesceLen,
                encodedLen);
            coalesceLen += encodedLen;
            batchPackets++;
          }
          if (current.syncBarrier) {
            batchBarriers.add(current);
            break;
          }
          if (coalesceLen >= COALESCE_TARGET) {
            break;
          }
          current = takeNextFrame(false);
        }

        if (coalesceLen > 0) {
          session.writeRawForAsyncWriter(coalesceBuffer, 0, coalesceLen, batchPackets);
        }
        if (!batchBarriers.isEmpty()) {
          synchronized (queueLock) {
            for (QueuedFrame barrier : batchBarriers) {
              barrier.completed = true;
            }
            queueLock.notifyAll();
          }
        }
      }
    } catch (Exception e) {
      failAll(e);
    }
  }

  private void ensureCoalesceCapacity(int needed) {
    if (coalesceBuffer.length >= needed) {
      return;
    }
    int nextSize = coalesceBuffer.length;
    while (nextSize < needed) {
      nextSize *= 2;
    }
    byte[] grown = new byte[nextSize];
    System.arraycopy(coalesceBuffer, 0, grown, 0, coalesceBuffer.length);
    coalesceBuffer = grown;
  }

  private Channel pendingWritableNotify = null;

  private QueuedFrame takeNextFrame(boolean blocking) {
    QueuedFrame result = null;
    Channel notifyChannel = null;
    synchronized (queueLock) {
      while (true) {
        pendingWritableNotify = null;
        QueuedFrame next = pollNextLocked(session.isInKex());
        notifyChannel = pendingWritableNotify;
        pendingWritableNotify = null;
        if (next != null) {
          result = next;
          break;
        }
        if (!blocking || closed || failure != null) {
          break;
        }
        try {
          queueLock.wait(50);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    if (notifyChannel != null) {
      notifyChannel.notifyWritable();
    }
    return result;
  }

  private QueuedFrame pollNextLocked(boolean inKex) {
    if (inKex) {
      Iterator<QueuedFrame> it = controlQueue.iterator();
      while (it.hasNext()) {
        QueuedFrame f = it.next();
        if (f.kexAllowed || f.command == Session.SSH_MSG_DISCONNECT) {
          it.remove();
          return f;
        }
      }
      return null;
    }

    if (!controlQueue.isEmpty()) {
      return controlQueue.pollFirst();
    }

    while (!activeChannels.isEmpty()) {
      ChannelQueue cq = activeChannels.pollFirst();
      if (cq.frames.isEmpty()) {
        cq.inActiveRing = false;
        cq.deficit = 0;
        if (cq.waiters == 0) {
          channelQueues.remove(cq.channel);
        }
        continue;
      }
      cq.deficit = Math.min(2 * DRR_QUANTUM, cq.deficit + DRR_QUANTUM);
      QueuedFrame head = cq.frames.peekFirst();
      if (head.logicalSize <= cq.deficit || head.logicalSize > DRR_QUANTUM) {
        cq.frames.pollFirst();
        cq.queuedBytes = Math.max(0, cq.queuedBytes - head.logicalSize);
        cq.deficit = Math.max(0, cq.deficit - head.logicalSize);
        if (cq.notifyPending && cq.queuedBytes < channelQueueLimit) {
          cq.notifyPending = false;
          pendingWritableNotify = cq.channel;
        }
        if (cq.frames.isEmpty()) {
          cq.inActiveRing = false;
          cq.deficit = 0;
          if (cq.waiters == 0) {
            channelQueues.remove(cq.channel);
          }
        } else {
          // Rotate to tail after serving a frame so small interactive channels never starve.
          activeChannels.addLast(cq);
        }
        queueLock.notifyAll();
        return head;
      }
      // Head frame still exceeds deficit (only possible if > 2*DRR_QUANTUM); serve anyway above.
      activeChannels.addLast(cq);
    }
    return null;
  }

  private void failAll(Exception error) {
    List<Channel> toNotify = null;
    synchronized (queueLock) {
      if (failure == null) {
        failure = error;
      }
      for (QueuedFrame f : controlQueue) {
        f.error = error;
        f.completed = true;
      }
      controlQueue.clear();
      if (!channelQueues.isEmpty()) {
        toNotify = new ArrayList<>(channelQueues.size());
      }
      for (ChannelQueue cq : channelQueues.values()) {
        if (cq.notifyPending) {
          cq.notifyPending = false;
          toNotify.add(cq.channel);
        }
        for (QueuedFrame f : cq.frames) {
          f.error = error;
          f.completed = true;
        }
        cq.frames.clear();
        cq.queuedBytes = 0;
      }
      channelQueues.clear();
      activeChannels.clear();
      queueLock.notifyAll();
    }
    if (toNotify != null) {
      for (Channel ch : toNotify) {
        ch.notifyWritable();
      }
    }
  }

  void close() {
    Thread toStop;
    List<Channel> toNotify = null;
    synchronized (queueLock) {
      closed = true;
      toStop = writerThread;
      writerThread = null;
      for (QueuedFrame f : controlQueue) {
        f.completed = true;
      }
      controlQueue.clear();
      if (!channelQueues.isEmpty()) {
        toNotify = new ArrayList<>(channelQueues.size());
      }
      for (ChannelQueue cq : channelQueues.values()) {
        if (cq.notifyPending) {
          cq.notifyPending = false;
          toNotify.add(cq.channel);
        }
        for (QueuedFrame f : cq.frames) {
          f.completed = true;
        }
        cq.frames.clear();
        cq.queuedBytes = 0;
      }
      channelQueues.clear();
      activeChannels.clear();
      queueLock.notifyAll();
    }
    if (toNotify != null) {
      for (Channel ch : toNotify) {
        ch.notifyWritable();
      }
    }
    if (toStop != null && toStop != Thread.currentThread()) {
      toStop.interrupt();
    }
  }
}
