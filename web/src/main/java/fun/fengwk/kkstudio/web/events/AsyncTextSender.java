package fun.fengwk.kkstudio.web.events;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** 每 Session 的有界串行异步文本与 ping 发送队列。 */
final class AsyncTextSender {

  private final Session session;
  private final int capacity;
  private final long maxBytes;
  private final long sendTimeoutMillis;
  private final ScheduledExecutorService scheduler;
  private final Executor admissionExecutor;
  private final Object lock = new Object();
  private final ArrayDeque<Outbound> queue;
  private long queuedBytes;
  private boolean draining;
  private Outbound current;
  private boolean currentCommitted;
  private boolean failed;
  private int closeCode = StatusCode.SERVER_ERROR;
  private String closeReason = "event channel send failed";

  private record Outbound(String text, int bytes, BooleanSupplier admission) {
    private static Outbound ping() {
      return new Outbound(null, 0, null);
    }

    private boolean isPing() {
      return text == null;
    }
  }

  AsyncTextSender(
      Session session,
      int capacity,
      long maxBytes,
      long sendTimeoutMillis,
      ScheduledExecutorService scheduler) {
    this(session, capacity, maxBytes, sendTimeoutMillis, scheduler, Runnable::run);
  }

  AsyncTextSender(
      Session session,
      int capacity,
      long maxBytes,
      long sendTimeoutMillis,
      ScheduledExecutorService scheduler,
      Executor admissionExecutor) {
    this.session = Objects.requireNonNull(session, "session");
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    this.admissionExecutor = Objects.requireNonNull(admissionExecutor, "admissionExecutor");
    if (capacity <= 0) {
      throw new IllegalArgumentException("capacity must be positive");
    }
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("maxBytes must be positive");
    }
    if (sendTimeoutMillis <= 0) {
      throw new IllegalArgumentException("sendTimeoutMillis must be positive");
    }
    this.capacity = capacity;
    this.maxBytes = maxBytes;
    this.sendTimeoutMillis = sendTimeoutMillis;
    this.queue = new ArrayDeque<>(capacity);
  }

  boolean enqueue(String text) {
    return enqueue(text, null);
  }

  /** A null guard denotes a control frame without sensitive resource data. */
  boolean enqueue(String text, BooleanSupplier admission) {
    Objects.requireNonNull(text, "text");
    return enqueue(new Outbound(text, utf8Bytes(text), admission));
  }

  boolean enqueuePing() {
    return enqueue(Outbound.ping());
  }

  private boolean enqueue(Outbound frame) {
    boolean startDrain;
    synchronized (lock) {
      if (failed
          || queue.size() + (current != null ? 1 : 0) >= capacity
          || queuedBytes + (current != null ? current.bytes() : 0L) + frame.bytes() > maxBytes) {
        return false;
      }
      queue.add(frame);
      queuedBytes += frame.bytes();
      startDrain = !draining;
      if (startDrain) {
        draining = true;
      }
    }
    if (startDrain) {
      drain();
    }
    return true;
  }

  void discardMatching(Predicate<BooleanSupplier> filter) {
    Objects.requireNonNull(filter, "filter");
    synchronized (lock) {
      queue.removeIf(
          frame -> {
            if (frame.admission() == null || !filter.test(frame.admission())) {
              return false;
            }
            queuedBytes -= frame.bytes();
            return true;
          });
      if (current != null
          && !currentCommitted
          && current.admission() != null
          && filter.test(current.admission())) {
        releaseCurrentLocked();
      }
    }
  }

  void fail(String errorFrame, int code, String reason) {
    Objects.requireNonNull(errorFrame, "errorFrame");
    boolean startDrain;
    synchronized (lock) {
      if (failed) {
        return;
      }
      failed = true;
      if (current != null && !currentCommitted) {
        releaseCurrentLocked();
      }
      closeCode = code;
      closeReason = reason;
      queue.clear();
      queuedBytes = 0;
      Outbound terminal = new Outbound(errorFrame, utf8Bytes(errorFrame), null);
      queue.add(terminal);
      queuedBytes = terminal.bytes();
      startDrain = !draining;
      if (startDrain) {
        draining = true;
      }
    }
    if (startDrain) {
      drain();
    }
  }

  void discard() {
    synchronized (lock) {
      if (failed) {
        return;
      }
      failed = true;
      if (current != null && !currentCommitted) {
        releaseCurrentLocked();
      }
      queue.clear();
      queuedBytes = 0;
    }
  }

  void close(int code, String reasonText) {
    Objects.requireNonNull(reasonText, "reasonText");
    synchronized (lock) {
      failed = true;
      if (current != null && !currentCommitted) {
        releaseCurrentLocked();
      }
      closeCode = code;
      closeReason = reasonText;
      queue.clear();
      queuedBytes = 0;
    }
    closeSession();
  }

  boolean exceedsFrameBudget(String text) {
    return utf8Bytes(text) > maxBytes;
  }

  boolean isFailed() {
    synchronized (lock) {
      return failed;
    }
  }

  private void drain() {
    Outbound frame;
    synchronized (lock) {
      frame = queue.poll();
      if (frame == null) {
        draining = false;
        releaseCurrentLocked();
      } else {
        current = frame;
        currentCommitted = false;
        queuedBytes -= frame.bytes();
      }
    }
    if (frame == null) {
      closeIfFailed();
      return;
    }
    BooleanSupplier admission = frame.admission();
    if (admission != null) {
      try {
        // Do not capture the payload in the worker: discardMatching can release it during JDBC.
        admissionExecutor.execute(() -> checkAdmission(admission));
      } catch (RuntimeException error) {
        sendFailed(error);
      }
      return;
    }
    sendFrame(frame);
  }

  private void checkAdmission(BooleanSupplier admission) {
    final boolean active;
    synchronized (lock) {
      active = current != null;
    }
    boolean allowed;
    try {
      allowed = active && admission.getAsBoolean();
    } catch (Throwable error) {
      sendFailed(error);
      return;
    }
    Outbound frame;
    synchronized (lock) {
      // This worker owns the drain; no new head can be picked while it checks the old one.
      frame = allowed ? current : null;
      if (!allowed) {
        releaseCurrentLocked();
      }
    }
    if (frame == null) {
      drain();
    } else {
      sendFrame(frame);
    }
  }

  /** Schedule timeout before a final locked commit immediately preceding Jetty's send call. */
  private void sendFrame(Outbound frame) {
    AtomicBoolean completed = new AtomicBoolean(false);
    ScheduledFuture<?> timeoutTask;
    try {
      timeoutTask = scheduleTimeout(completed);
    } catch (Throwable error) {
      completed.set(true);
      sendFailed(error);
      return;
    }

    Callback callback =
        new Callback() {
          @Override
          public void succeed() {
            if (completed.compareAndSet(false, true)) {
              cancelTimeout(timeoutTask);
              synchronized (lock) {
                if (current == frame) {
                  releaseCurrentLocked();
                }
              }
              drain();
            }
          }

          @Override
          public void fail(Throwable error) {
            if (completed.compareAndSet(false, true)) {
              cancelTimeout(timeoutTask);
              sendFailed(error);
            }
          }
        };

    boolean committed;
    synchronized (lock) {
      committed = current == frame && !completed.get();
      if (committed) {
        currentCommitted = true;
      } else if (current == frame) {
        releaseCurrentLocked();
      }
    }
    if (!committed) {
      cancelTimeout(timeoutTask);
      completed.set(true);
      drain();
      return;
    }
    try {
      if (frame.isPing()) {
        session.sendPing(ByteBuffer.allocate(0), callback);
      } else {
        session.sendText(frame.text(), callback);
      }
    } catch (Throwable error) {
      if (completed.compareAndSet(false, true)) {
        cancelTimeout(timeoutTask);
        sendFailed(error);
      }
    }
  }

  private void releaseCurrentLocked() {
    current = null;
    currentCommitted = false;
  }

  private ScheduledFuture<?> scheduleTimeout(AtomicBoolean completed) {
    return scheduler.schedule(
        () -> {
          if (completed.compareAndSet(false, true)) {
            sendFailed(
                new TimeoutException(
                    "event channel send timed out after " + sendTimeoutMillis + "ms"));
          }
        },
        sendTimeoutMillis,
        TimeUnit.MILLISECONDS);
  }

  private static void cancelTimeout(ScheduledFuture<?> timeoutTask) {
    if (timeoutTask != null) {
      timeoutTask.cancel(false);
    }
  }

  private void sendFailed(Throwable error) {
    synchronized (lock) {
      failed = true;
      releaseCurrentLocked();
      queue.clear();
      queuedBytes = 0;
    }
    closeSession();
  }

  private void closeIfFailed() {
    if (isFailed()) {
      closeSession();
    }
  }

  private void closeSession() {
    session.close(closeCode, closeReason, Callback.NOOP);
  }

  private static int utf8Bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }
}
