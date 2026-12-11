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

/** Serializes the asynchronous core's control offers into a bounded ordered byte stream. */
final class DaemonMuxControlChannel implements DaemonControlChannel {
  private static final int MAX_PENDING_FRAMES = 256;
  private final MuxSession mux;
  private final MuxStream stream;
  private final ScheduledExecutorService timers;
  private final Runnable terminate;
  private final boolean management;
  private final Queue<byte[]> frames = new ArrayDeque<>();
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
  public synchronized DaemonOfferResult offer(Envelope envelope) {
    if (closed || flushing) {
      return DaemonOfferResult.CLOSED;
    }
    if (ControlProtocolCodec.isManagement(envelope.getMessageType()) != management) {
      throw new IllegalArgumentException("Envelope does not belong on this stream");
    }
    byte[] bytes = ControlProtocolCodec.encodeFrame(envelope);
    if (frames.size() >= MAX_PENDING_FRAMES
        || pendingBytes + bytes.length > ControlFraming.MAX_OUTBOUND_BYTES) {
      return DaemonOfferResult.BUSY;
    }
    frames.add(bytes);
    pendingBytes += bytes.length;
    notifyAll();
    return DaemonOfferResult.ACCEPTED;
  }

  @Override
  public void drain() {
    closeAfterFlush();
  }

  @Override
  public synchronized void closeAfterFlush() {
    if (closed || flushing) {
      return;
    }
    try {
      if (management) {
        mux.goAway(MuxException.NO_ERROR, "");
      }
      flushing = true;
      notifyAll();
    } catch (IOException error) {
      close();
    }
  }

  @Override
  public void close() {
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      frames.clear();
      notifyAll();
    }
    terminate.run();
  }

  private void writeLoop() {
    try {
      for (; ; ) {
        byte[] bytes;
        synchronized (this) {
          while (frames.isEmpty() && !closed && !flushing) {
            wait();
          }
          if (closed) {
            return;
          }
          bytes = frames.poll();
          if (bytes == null) {
            stream.output().close();
            return;
          }
        }
        var timeout =
            timers.schedule(
                this::close, DaemonMuxSession.CONTROL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try {
          stream.output().write(bytes);
        } finally {
          timeout.cancel(false);
        }
        synchronized (this) {
          pendingBytes -= bytes.length;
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
