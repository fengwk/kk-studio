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
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Bounded application queue. Only the per-stream writer waits for Mux credit or outbound admission.
 */
@Slf4j
final class EventStreamSender {
  /** Matches the browser's hard MuxMessageDecoder frame limit. */
  static final long BROWSER_MAX_FRAME_BYTES = 16L * 1024 * 1024;

  private record Event(byte[] payload, BooleanSupplier admission) {}

  private final MuxStream stream;
  private final ApplicationEventSettings settings;
  private final ScheduledExecutorService scheduler;
  private final Thread reader;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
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

  void start() {
    lock.lock();
    try {
      started = true;
      Thread.startVirtualThread(this::sendLoop);
    } finally {
      lock.unlock();
    }
  }

  Result enqueue(String frame) {
    return enqueue(frame, null);
  }

  enum Result {
    ACCEPTED,
    TOO_LARGE,
    BACKPRESSURE,
    CLOSED
  }

  Result enqueue(String frame, BooleanSupplier admission) {
    return offer(Optional.of(utf8(frame)), admission);
  }

  Result enqueueEvent(Consumer<OutputStream> writer, BooleanSupplier admission) {
    lock.lock();
    try {
      if (finished) {
        return Result.CLOSED;
      }
    } finally {
      lock.unlock();
    }
    return offer(EventFrameBuffer.encode(frameByteBudget(), writer), admission);
  }

  private long frameByteBudget() {
    return Math.min(settings.maxBytes(), BROWSER_MAX_FRAME_BYTES);
  }

  private Result offer(Optional<byte[]> payload, BooleanSupplier admission) {
    lock.lock();
    try {
      if (finished) {
        return Result.CLOSED;
      }
      if (payload.isEmpty() || payload.get().length > frameByteBudget()) {
        return Result.TOO_LARGE;
      }
      byte[] bytes = payload.get();
      if (queued.size() + (current == null ? 0 : 1) >= settings.queueCapacity()
          || bytes.length > settings.maxBytes() - queuedBytes) {
        return Result.BACKPRESSURE;
      }
      queued.addLast(new Event(bytes, admission));
      queuedBytes += bytes.length;
      changed.signalAll();
      return Result.ACCEPTED;
    } finally {
      lock.unlock();
    }
  }

  void discardMatching(Predicate<BooleanSupplier> matches) {
    lock.lock();
    try {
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
    } finally {
      lock.unlock();
    }
  }

  void discard() {
    lock.lock();
    try {
      discardLocked();
    } finally {
      lock.unlock();
    }
  }

  private void discardLocked() {
    queued.clear();
    queuedBytes = current == null ? 0 : current.payload().length;
    if (!writing) {
      clearCurrent();
    }
  }

  void fail(String frame, int closeCode, String reason) {
    lock.lock();
    try {
      if (finished) {
        return;
      }
      finished = true;
      discardLocked();
      byte[] error = utf8(frame);
      if (closeCode == StatusCode.TRY_AGAIN_LATER) {
        reset(MuxException.CANCEL, reason);
      } else if (error.length <= frameByteBudget()) {
        terminalError = error;
      } else {
        reset(MuxException.INTERNAL_ERROR, reason);
      }
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  void finish() {
    lock.lock();
    try {
      finished = true;
      discardLocked();
      if (!started) {
        reset(MuxException.CANCEL, "events ended before start");
      }
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  private void sendLoop() {
    try {
      OutputStream output = stream.output();
      while (true) {
        Event event;
        lock.lock();
        try {
          while (queued.isEmpty() && !finished) {
            changed.await();
          }
          if (finished) {
            break;
          }
          event = current = queued.removeFirst();
        } finally {
          lock.unlock();
        }
        boolean allowed = event.admission() == null || event.admission().getAsBoolean();
        lock.lock();
        try {
          if (current != event) {
            continue;
          }
          if (!allowed) {
            clearCurrent();
            continue;
          }
          writing = true;
        } finally {
          lock.unlock();
        }
        try {
          write(output, event.payload());
        } finally {
          lock.lock();
          try {
            clearCurrent();
          } finally {
            lock.unlock();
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
      lock.lock();
      try {
        finished = true;
        discardLocked();
      } finally {
        lock.unlock();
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
