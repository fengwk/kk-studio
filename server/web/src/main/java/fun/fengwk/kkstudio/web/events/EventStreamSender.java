package fun.fengwk.kkstudio.web.events;

import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.websocket.api.StatusCode;

import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Bounded application queue. Only the per-stream writer waits for Mux credit or outbound admission.
 */
@Slf4j
final class EventStreamSender {
  private record Event(byte[] payload, BooleanSupplier admission) {}

  private final MuxStream stream;
  private final ApplicationEventSettings settings;
  private final ScheduledExecutorService scheduler;
  private final Thread reader;
  private final ArrayDeque<Event> queued = new ArrayDeque<>();
  private long queuedBytes;
  private Event current;
  private boolean writing;
  private boolean finished;
  private boolean started;
  private byte[] terminalError;

  EventStreamSender(
      MuxStream stream,
      ApplicationEventSettings settings,
      ScheduledExecutorService scheduler,
      Thread reader) {
    this.stream = stream;
    this.settings = settings;
    this.scheduler = scheduler;
    this.reader = reader;
  }

  synchronized void start() {
    started = true;
    Thread.startVirtualThread(this::sendLoop);
  }

  boolean enqueue(String frame) {
    return enqueue(frame, null);
  }

  synchronized boolean enqueue(String frame, BooleanSupplier admission) {
    if (finished || queued.size() + (current == null ? 0 : 1) >= settings.queueCapacity()) {
      return false;
    }
    byte[] bytes = utf8(frame);
    if (bytes.length > settings.maxBytes() - queuedBytes) {
      return false;
    }
    queued.addLast(new Event(bytes, admission));
    queuedBytes += bytes.length;
    notifyAll();
    return true;
  }

  boolean exceedsFrameBudget(String frame) {
    return utf8(frame).length > settings.maxBytes();
  }

  synchronized void discardMatching(Predicate<BooleanSupplier> matches) {
    queued.removeIf(
        event -> {
          if (event.admission() == null || !matches.test(event.admission())) {
            return false;
          }
          queuedBytes -= event.payload().length;
          return true;
        });
    if (!writing
        && current != null
        && current.admission() != null
        && matches.test(current.admission())) {
      clearCurrent();
    }
  }

  synchronized void discard() {
    queued.clear();
    queuedBytes = current == null ? 0 : current.payload().length;
    if (!writing) {
      clearCurrent();
    }
  }

  synchronized void fail(String frame, int closeCode, String reason) {
    if (finished) {
      return;
    }
    finished = true;
    discard();
    byte[] error = utf8(frame);
    if (closeCode == StatusCode.TRY_AGAIN_LATER) {
      reset(MuxException.CANCEL, reason);
    } else if (error.length <= settings.maxBytes()) {
      terminalError = error;
    } else {
      reset(MuxException.INTERNAL_ERROR, reason);
    }
    notifyAll();
  }

  synchronized void finish() {
    finished = true;
    discard();
    if (!started) {
      reset(MuxException.CANCEL, "events ended before start");
    }
    notifyAll();
  }

  private void sendLoop() {
    try {
      OutputStream output = stream.output();
      while (true) {
        Event event;
        synchronized (this) {
          while (queued.isEmpty() && !finished) {
            wait();
          }
          if (finished) {
            break;
          }
          event = current = queued.removeFirst();
        }
        boolean allowed = event.admission() == null || event.admission().getAsBoolean();
        synchronized (this) {
          if (current != event) {
            continue;
          }
          if (!allowed) {
            clearCurrent();
            continue;
          }
          writing = true;
        }
        try {
          write(output, event.payload());
        } finally {
          synchronized (this) {
            clearCurrent();
          }
        }
      }
      if (terminalError != null) {
        write(output, terminalError);
      }
      output.close();
      if (terminalError != null) {
        reader.interrupt();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      reset(MuxException.CANCEL, "events writer interrupted");
    } catch (IOException ended) {
      reset(MuxException.CANCEL, "events write ended");
    } catch (RuntimeException failure) {
      log.warn("Browser events writer failed", failure);
      reset(MuxException.INTERNAL_ERROR, "events write failed");
    } finally {
      synchronized (this) {
        finished = true;
        discard();
      }
    }
  }

  private void write(OutputStream output, byte[] payload) throws IOException {
    // A timeout resets the stream (and unblocks both directions), not the WebSocket carrier.
    var timeout =
        scheduler.schedule(
            () -> reset(MuxException.TIMEOUT, EventFrameCodec.BACKPRESSURE),
            settings.sendTimeoutMillis(),
            TimeUnit.MILLISECONDS);
    try {
      byte[] frame =
          ByteBuffer.allocate(Math.addExact(Integer.BYTES, payload.length))
              .putInt(payload.length)
              .put(payload)
              .array();
      output.write(frame);
    } finally {
      timeout.cancel(false);
    }
  }

  private void clearCurrent() {
    if (current != null) {
      queuedBytes -= current.payload().length;
      current = null;
    }
    writing = false;
  }

  private void reset(int code, String reason) {
    try {
      stream.reset(code, reason);
    } catch (IOException ended) {
      log.debug("Browser events stream already ended", ended);
    }
  }

  private static byte[] utf8(String frame) {
    return frame.getBytes(StandardCharsets.UTF_8);
  }
}
