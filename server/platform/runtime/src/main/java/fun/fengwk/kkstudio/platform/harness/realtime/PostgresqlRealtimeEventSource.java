package fun.fengwk.kkstudio.platform.harness.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * PostgreSQL realtime notification 的本地订阅与分发器。
 *
 * <p>本类不创建线程或连接。统一 LISTEN loop 在 {@link RealtimeBus} 解码后把 envelope 交给 {@link
 * #onEnvelope}，连接建立或重建后调用 {@link #onResync()}；本地产生的事件直接交给 {@link #onEvent}。合法 envelope 仅分发到对应
 * Thread。全局生命周期锁只保护 closed/map 与 subscriber 快照，用户回调由每个 subscriber 的独立关闭围栏管理并始终在全局锁外执行。
 */
public final class PostgresqlRealtimeEventSource implements RealtimeEventSource {

  public static final String CHANNEL = PostgresqlRealtimeChannel.NAME;

  private static final Logger log = LoggerFactory.getLogger(PostgresqlRealtimeEventSource.class);

  private final Map<UUID, List<Subscriber>> subscribersByThread = new HashMap<>();
  private final ReentrantLock lifecycleLock = new ReentrantLock();

  /**
   * Source-wide callback 完成围栏。唯一嵌套顺序是 Subscriber callbackLock -> sourceCallbackLock； source close
   * 会先逐个关闭 Subscriber 围栏，再单独等待本围栏，禁止反向持锁。
   */
  private final ReentrantLock sourceCallbackLock = new ReentrantLock();

  private final Condition sourceCallbacksChanged = sourceCallbackLock.newCondition();

  private final ThreadLocal<Integer> sourceCallbackDepth = ThreadLocal.withInitial(() -> 0);

  private boolean closed;
  private int activeSourceCallbacks;
  private boolean subscriberFencesClosed;

  @Override
  public AutoCloseable subscribe(
      UUID threadId, Consumer<RealtimeEvent> onEvent, Runnable onResync) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(onEvent, "onEvent");
    Objects.requireNonNull(onResync, "onResync");
    Subscriber subscriber = new Subscriber(threadId, onEvent, onResync);
    lifecycleLock.lock();
    try {
      if (closed) {
        throw new IllegalStateException("PostgresqlRealtimeEventSource is already closed");
      }
      subscribersByThread.computeIfAbsent(threadId, ignored -> new ArrayList<>()).add(subscriber);
    } finally {
      lifecycleLock.unlock();
    }
    return subscriber::close;
  }

  /** 分发已解码 envelope；调用方负责跨节点 origin 过滤。 */
  public void onEnvelope(RealtimeNotificationCodec.Envelope envelope) {
    Objects.requireNonNull(envelope, "envelope");
    List<Subscriber> subscribers;
    lifecycleLock.lock();
    try {
      if (closed) {
        return;
      }
      if (envelope instanceof RealtimeNotificationCodec.Envelope.Event event) {
        subscribers = snapshot(event.event().threadId());
      } else if (envelope instanceof RealtimeNotificationCodec.Envelope.Resync resync) {
        subscribers = snapshot(resync.threadId());
      } else {
        return;
      }
    } finally {
      lifecycleLock.unlock();
    }
    if (envelope instanceof RealtimeNotificationCodec.Envelope.Event event) {
      dispatchEvent(subscribers, event.event());
    } else {
      dispatchResync(subscribers);
    }
  }

  /** 直接把本地产生的事件投递给本机订阅方，不经过编解码或跨节点 transport。 */
  public void onEvent(RealtimeEvent event) {
    Objects.requireNonNull(event, "event");
    List<Subscriber> subscribers;
    lifecycleLock.lock();
    try {
      if (closed) {
        return;
      }
      subscribers = snapshot(event.threadId());
    } finally {
      lifecycleLock.unlock();
    }
    dispatchEvent(subscribers, event);
  }

  /** 由统一 listener 在显式建立或重建连接后触发全部本地订阅恢复。 */
  public void onResync() {
    List<Subscriber> subscribers;
    lifecycleLock.lock();
    try {
      if (closed) {
        return;
      }
      subscribers = snapshotAll();
    } finally {
      lifecycleLock.unlock();
    }
    dispatchResync(subscribers);
  }

  @Override
  public void close() {
    List<Subscriber> subscribers = List.of();
    boolean firstCloser = false;
    lifecycleLock.lock();
    try {
      if (!closed) {
        closed = true;
        subscribers = snapshotAll();
        subscribersByThread.clear();
        firstCloser = true;
      }
    } finally {
      lifecycleLock.unlock();
    }
    if (firstCloser) {
      for (Subscriber subscriber : subscribers) {
        subscriber.disable();
      }
      sourceCallbackLock.lock();
      try {
        subscriberFencesClosed = true;
        sourceCallbacksChanged.signalAll();
      } finally {
        sourceCallbackLock.unlock();
      }
      awaitCallbacks(sourceCallbackDepth.get());
    } else if (sourceCallbackDepth.get() > 0) {
      awaitSubscriberFences();
    } else {
      awaitCallbacks(0);
    }
  }

  /** 仅在 lifecycleLock 内调用，复制目标 Thread 当前 subscriber 快照。 */
  private List<Subscriber> snapshot(UUID threadId) {
    List<Subscriber> subscribers = subscribersByThread.get(threadId);
    if (subscribers == null) {
      return List.of();
    }
    return List.copyOf(subscribers);
  }

  /** 仅在 lifecycleLock 内调用，复制全部当前 subscriber 快照。 */
  private List<Subscriber> snapshotAll() {
    List<Subscriber> snapshot = new ArrayList<>();
    for (List<Subscriber> subscribers : subscribersByThread.values()) {
      snapshot.addAll(subscribers);
    }
    return List.copyOf(snapshot);
  }

  private static void dispatchEvent(List<Subscriber> subscribers, RealtimeEvent event) {
    for (Subscriber subscriber : subscribers) {
      subscriber.event(event);
    }
  }

  private static void dispatchResync(List<Subscriber> subscribers) {
    for (Subscriber subscriber : subscribers) {
      subscriber.resync();
    }
  }

  private void callbackStarted() {
    sourceCallbackLock.lock();
    try {
      activeSourceCallbacks++;
    } finally {
      sourceCallbackLock.unlock();
    }
    sourceCallbackDepth.set(sourceCallbackDepth.get() + 1);
  }

  private void callbackFinished() {
    int depth = sourceCallbackDepth.get() - 1;
    if (depth == 0) {
      sourceCallbackDepth.remove();
    } else {
      sourceCallbackDepth.set(depth);
    }
    sourceCallbackLock.lock();
    try {
      activeSourceCallbacks--;
      sourceCallbacksChanged.signalAll();
    } finally {
      sourceCallbackLock.unlock();
    }
  }

  private void awaitSubscriberFences() {
    boolean interrupted = false;
    sourceCallbackLock.lock();
    try {
      while (!subscriberFencesClosed) {
        try {
          sourceCallbacksChanged.await();
        } catch (InterruptedException ignored) {
          interrupted = true;
        }
      }
    } finally {
      sourceCallbackLock.unlock();
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void awaitCallbacks(int callbacksOwnedByCurrentThread) {
    boolean interrupted = false;
    sourceCallbackLock.lock();
    try {
      while (!subscriberFencesClosed || activeSourceCallbacks > callbacksOwnedByCurrentThread) {
        try {
          sourceCallbacksChanged.await();
        } catch (InterruptedException ignored) {
          interrupted = true;
        }
      }
    } finally {
      sourceCallbackLock.unlock();
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private final class Subscriber {

    private final UUID threadId;
    private final Consumer<RealtimeEvent> onEvent;
    private final Runnable onResync;
    private final ReentrantLock callbackLock = new ReentrantLock();
    private final Condition callbacksChanged = callbackLock.newCondition();
    private final ThreadLocal<Integer> callbackDepth = ThreadLocal.withInitial(() -> 0);

    private boolean closed;
    private int activeCallbacks;

    private Subscriber(UUID threadId, Consumer<RealtimeEvent> onEvent, Runnable onResync) {
      this.threadId = threadId;
      this.onEvent = onEvent;
      this.onResync = onResync;
    }

    private void event(RealtimeEvent event) {
      if (!startCallback()) {
        return;
      }
      try {
        onEvent.accept(event);
      } catch (RuntimeException error) {
        log.warn("realtime subscriber callback failed for threadId={}; skipping", threadId, error);
      } finally {
        finishCallback();
      }
    }

    private void resync() {
      if (!startCallback()) {
        return;
      }
      try {
        onResync.run();
      } catch (RuntimeException error) {
        log.warn("realtime resync callback failed for threadId={}; skipping", threadId, error);
      } finally {
        finishCallback();
      }
    }

    private void close() {
      disableAndAwaitCallbacks();
      lifecycleLock.lock();
      try {
        List<Subscriber> subscribers = subscribersByThread.get(threadId);
        if (subscribers == null) {
          return;
        }
        subscribers.remove(this);
        if (subscribers.isEmpty()) {
          subscribersByThread.remove(threadId);
        }
      } finally {
        lifecycleLock.unlock();
      }
    }

    private boolean startCallback() {
      callbackLock.lock();
      try {
        if (closed) {
          return false;
        }
        activeCallbacks++;
        callbackDepth.set(callbackDepth.get() + 1);
        PostgresqlRealtimeEventSource.this.callbackStarted();
        return true;
      } finally {
        callbackLock.unlock();
      }
    }

    private void finishCallback() {
      callbackLock.lock();
      try {
        int depth = callbackDepth.get() - 1;
        if (depth == 0) {
          callbackDepth.remove();
        } else {
          callbackDepth.set(depth);
        }
        activeCallbacks--;
        callbacksChanged.signalAll();
      } finally {
        callbackLock.unlock();
      }
      PostgresqlRealtimeEventSource.this.callbackFinished();
    }

    private void disable() {
      callbackLock.lock();
      try {
        closed = true;
      } finally {
        callbackLock.unlock();
      }
    }

    private void disableAndAwaitCallbacks() {
      boolean interrupted = false;
      callbackLock.lock();
      try {
        closed = true;
        if (callbackDepth.get() == 0) {
          while (activeCallbacks > 0) {
            try {
              callbacksChanged.await();
            } catch (InterruptedException ignored) {
              interrupted = true;
            }
          }
        }
      } finally {
        callbackLock.unlock();
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
