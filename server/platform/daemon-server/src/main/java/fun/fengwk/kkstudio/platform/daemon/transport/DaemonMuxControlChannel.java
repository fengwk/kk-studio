package fun.fengwk.kkstudio.platform.daemon.transport;

import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Serializes the asynchronous core's control offers into a bounded ordered byte stream. */
final class DaemonMuxControlChannel implements DaemonControlChannel {
  private static final int MAX_PENDING_FRAMES = 256;
  // The queue counts framed bytes, including the prefix on a maximum-size message.
  private static final int MAX_PENDING_BYTES =
      ControlFraming.MAX_OUTBOUND_BYTES + ControlFraming.PREFIX_BYTES;
  private final MuxSession mux;
  private final MuxStream stream;
  private final ScheduledExecutorService timers;
  private final Runnable terminate;
  private final boolean management;
  private final Queue<byte[]> frames = new ArrayDeque<>();
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private int pendingBytes;
  private boolean flushing;
  private boolean closed;

  DaemonMuxControlChannel(MuxSession mux, MuxStream stream, ScheduledExecutorService timers) {
    this(mux, stream, timers, true, mux::close);
  }

  DaemonMuxControlChannel(
      MuxSession mux,
      MuxStream stream,
      ScheduledExecutorService timers,
      boolean management,
      Runnable terminate) {
    this.mux = mux;
    this.management = management;
    this.terminate = terminate;
    this.stream = stream;
    this.timers = timers;
    Thread.startVirtualThread(this::writeLoop);
  }

  @Override
  public DaemonOfferResult offer(Envelope envelope) {
    lock.lock();
    try {
      if (closed || flushing) {
        return DaemonOfferResult.CLOSED;
      }
      if (ControlProtocolCodec.isManagement(envelope.getMessageType()) != management) {
        throw new IllegalArgumentException("Envelope does not belong on this stream");
      }
      byte[] bytes = ControlProtocolCodec.encodeFrame(envelope);
      if (frames.size() >= MAX_PENDING_FRAMES || pendingBytes + bytes.length > MAX_PENDING_BYTES) {
        return DaemonOfferResult.BUSY;
      }
      frames.add(bytes);
      pendingBytes += bytes.length;
      changed.signalAll();
      return DaemonOfferResult.ACCEPTED;
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void drain() {
    closeAfterFlush();
  }

  @Override
  public void closeAfterFlush() {
    lock.lock();
    try {
      if (closed || flushing) {
        return;
      }
      try {
        if (management) {
          mux.goAway(MuxException.NO_ERROR, "");
        }
        flushing = true;
        changed.signalAll();
      } catch (IOException error) {
        close();
      }
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void close() {
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      frames.clear();
      changed.signalAll();
    } finally {
      lock.unlock();
    }
    terminate.run();
  }

  private void writeLoop() {
    try {
      for (; ; ) {
        byte[] bytes;
        lock.lockInterruptibly();
        try {
          while (frames.isEmpty() && !closed && !flushing) {
            changed.await();
          }
          if (closed) {
            return;
          }
          bytes = frames.poll();
        } finally {
          lock.unlock();
        }
        if (bytes == null) {
          stream.output().close();
          return;
        }
        var timeout =
            timers.schedule(
                this::close, DaemonMuxSession.CONTROL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try {
          stream.output().write(bytes);
        } finally {
          timeout.cancel(false);
        }
        lock.lock();
        try {
          pendingBytes -= bytes.length;
        } finally {
          lock.unlock();
        }
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      close();
    } catch (IOException | RuntimeException error) {
      close();
    }
  }
}
