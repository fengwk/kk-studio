package fun.fengwk.kkstudio.web.events;

import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Sink;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;

import java.util.ArrayDeque;

/**
 * 本地订阅在激活前按入队顺序缓冲信号。激活时取出缓冲并按顺序调用 sink；实时投递也在锁外调用 sink。
 *
 * <p>调用方负责串行化激活与 sink 的入队操作，避免实时信号插入缓冲批次，并在同一锁下检查订阅是否仍有效。激活后的 Thread
 * 首个快照请求由独立方法在连接锁之外发起；订阅在此期间被取消或关闭时不发起请求。 {@link ClientEventSubscriptions} 与连接共用 closeLock；{@link
 * #markClosed()} 只丢弃尚未取出的缓冲， 不会取消已经离开订阅锁的投递。
 */
final class ApplicationEventLocalSubscription implements Subscription {

  private final ResourceKey resource;
  private final long cursor;
  private final int maxBufferedSignals;
  private final Sink sink;
  private final Release release;
  private final Runnable initialSnapshotRequest;
  private final Object lock = new Object();
  private boolean active;
  private boolean closed;
  private final ArrayDeque<Signal> pending = new ArrayDeque<>();

  /** pending 已折叠为单个 Resync：激活前不累积；只在 subscription lock 内读写。 */
  private boolean pendingCollapsed;

  ApplicationEventLocalSubscription(
      ResourceKey resource,
      long cursor,
      Sink sink,
      int maxBufferedSignals,
      Release release,
      Runnable initialSnapshotRequest) {
    this.resource = resource;
    this.cursor = cursor;
    this.sink = sink;
    this.maxBufferedSignals = maxBufferedSignals;
    this.release = release;
    this.initialSnapshotRequest = initialSnapshotRequest;
  }

  @Override
  public ResourceKey resource() {
    return resource;
  }

  @Override
  public long cursor() {
    return cursor;
  }

  @Override
  public void activate() {
    ArrayDeque<Signal> buffered;
    synchronized (lock) {
      if (closed) {
        return;
      }
      active = true;
      pendingCollapsed = false;
      buffered = new ArrayDeque<>(pending);
      pending.clear();
    }
    while (!buffered.isEmpty()) {
      sink.accept(buffered.poll());
    }
  }

  @Override
  public void requestInitialSnapshot() {
    synchronized (lock) {
      if (closed || !active) {
        return;
      }
    }
    initialSnapshotRequest.run();
  }

  @Override
  public void close() {
    release.release(this);
  }

  /** 由 hub 在资源锁内调用：标记关闭并丢弃缓冲。 */
  void markClosed() {
    synchronized (lock) {
      closed = true;
      pending.clear();
      pendingCollapsed = false;
    }
  }

  /** 投递信号；Canvas revision 信号过滤掉不晚于 ack cursor 的陈旧值。 */
  void deliver(Signal signal) {
    if (signal instanceof Signal.Version version) {
      if (Long.parseLong(version.version()) <= cursor) {
        return;
      }
    }
    synchronized (lock) {
      if (closed) {
        return;
      }
      if (!active) {
        // 激活前缓冲有界：溢出清空并折叠为单个 Resync（客户端整体快照恢复），之后不累积。
        if (pendingCollapsed) {
          return;
        }
        if (pending.size() >= maxBufferedSignals) {
          pending.clear();
          pending.add(new Signal.Resync());
          pendingCollapsed = true;
          return;
        }
        pending.add(signal);
        return;
      }
    }
    sink.accept(signal);
  }

  /** 订阅关闭回调：由 hub 实现资源释放语义。 */
  @FunctionalInterface
  interface Release {

    void release(ApplicationEventLocalSubscription subscription);
  }
}
