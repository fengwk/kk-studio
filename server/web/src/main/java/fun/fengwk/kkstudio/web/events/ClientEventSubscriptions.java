package fun.fengwk.kkstudio.web.events;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * 单条 events 流的订阅与推送状态：订阅句柄、两棵树投影状态、单帧溢出簿记、准入复核与资源帧入队。
 *
 * <p>与 {@link ClientEventConnection} 共用构造传入的 {@code closeLock}，订阅、溢出与延迟释放都由该锁保护；
 * 登录复核、授权失败与背压收尾经所属连接执行。
 */
@Slf4j
final class ClientEventSubscriptions {

  record ActiveSubscription(Subscription handle) {}

  private final ReentrantLock closeLock;
  private final ApplicationEventHub hub;
  private final EventFrameCodec codec;
  private final EventStreamSender sender;
  private final UUID userId;
  private final AtomicLong accessRevision;
  private final SpaceAccess chatSpaces;
  private final HarnessVisibility harnessVisibility;
  private final ChatSpaceTreeEventPublisher chatSpaceTreePublisher;
  private final ThreadTreeEventPublisher threadTreePublisher;
  private final Executor chatSpaceTreeExecutor;
  private final ClientEventConnection connection;
  private final Map<ResourceKey, ChatSpaceTreeEventPublisher.State> chatSpaceTreeStates =
      new HashMap<>();
  private final Map<ResourceKey, ThreadTreeEventPublisher.State> threadTreeStates = new HashMap<>();
  private final Map<ResourceKey, ActiveSubscription> subscriptions = new HashMap<>();

  /**
   * 单帧超限的 Thread 溢出簿记：记录本连接本订阅已按 {@code snapshot-ref} 逻辑交付的版本，同版本不重复提示，正常快照 或 unsubscribe 清除。只在
   * closeLock 内读写。
   */
  private final Map<ResourceKey, Long> overflowedSnapshotVersions = new HashMap<>();

  private final List<ActiveSubscription> pendingReleases = new ArrayList<>();
  private final List<Runnable> pendingAfterUnlock = new ArrayList<>();

  ClientEventSubscriptions(
      ReentrantLock closeLock,
      ApplicationEventHub hub,
      EventFrameCodec codec,
      EventStreamSender sender,
      UUID userId,
      AtomicLong accessRevision,
      SpaceAccess chatSpaces,
      HarnessVisibility harnessVisibility,
      ClientEventConnection.TreeProjection treeProjection,
      ClientEventConnection connection) {
    this.closeLock = closeLock;
    this.hub = hub;
    this.codec = codec;
    this.sender = sender;
    this.userId = userId;
    this.accessRevision = accessRevision;
    this.chatSpaces = chatSpaces;
    this.harnessVisibility = harnessVisibility;
    this.chatSpaceTreePublisher = treeProjection.chatSpaceTreePublisher();
    this.threadTreePublisher = treeProjection.threadTreePublisher();
    this.chatSpaceTreeExecutor = treeProjection.executor();
    this.connection = connection;
  }

  void subscribe(
      ResourceKey resource, UUID afterEntryId, String afterTreeVersion, String afterTreeCursor) {
    while (!connection.isClosed()) {
      long revision = accessRevision.get();
      StudioPrincipal actor = connection.recheckAuthentication();
      if (actor == null) {
        return;
      }
      final UUID treeRootId;
      final boolean readable;
      try {
        boolean threadTree = resource.kind() == ResourceKind.THREAD_TREE;
        treeRootId = threadTree ? visibleThreadRoot(actor, resource.id()) : null;
        readable = threadTree ? treeRootId != null : canRead(resource, actor);
      } catch (RuntimeException error) {
        connection.authorizationFailed(error);
        return;
      }
      lockClose();
      try {
        if (connection.isClosed()) {
          return;
        }
        if (!readable) {
          unsubscribe(resource);
          resourceNotFound(resource);
          return;
        }
        if (subscriptions.containsKey(resource)) {
          return;
        }
      } finally {
        unlockClose();
      }
      if (installSubscription(
          resource, treeRootId, afterEntryId, afterTreeVersion, afterTreeCursor, revision)) {
        return;
      }
    }
  }

  /** The Hub may read/write its upstream lease here; do not hold the connection lock. */
  private boolean installSubscription(
      ResourceKey resource,
      UUID treeRootId,
      UUID afterEntryId,
      String afterTreeVersion,
      String afterTreeCursor,
      long revision) {
    ResourceKey routeResource =
        treeRootId == null ? resource : new ResourceKey(ResourceKind.THREAD_TREE, treeRootId);
    final Subscription handle;
    ActiveSubscription[] current = new ActiveSubscription[1];
    try {
      handle =
          hub.subscribe(
              routeResource,
              signal -> {
                if (resource.kind() == ResourceKind.CHAT_SPACE_TREE
                    && (signal instanceof Signal.ChatSpaceTreeChanged
                        || signal instanceof Signal.Resync)) {
                  try {
                    chatSpaceTreeExecutor.execute(
                        () -> processChatSpaceTreeHint(resource, current[0]));
                  } catch (RejectedExecutionException rejected) {
                    deliverSignal(resource, current[0], new Signal.Resync());
                  }
                } else if (resource.kind() == ResourceKind.THREAD_TREE
                    && (signal instanceof Signal.ThreadTreeChanged
                        || signal instanceof Signal.ThreadTreeRefreshRequested
                        || signal instanceof Signal.Resync)) {
                  boolean refresh = signal instanceof Signal.ThreadTreeRefreshRequested;
                  try {
                    chatSpaceTreeExecutor.execute(
                        () -> processThreadTreeHint(resource, current[0], refresh));
                  } catch (RejectedExecutionException rejected) {
                    deliverSignal(resource, current[0], new Signal.Resync());
                  }
                } else {
                  deliverSignal(resource, current[0], signal);
                }
              },
              afterEntryId);
    } catch (IllegalArgumentException error) {
      lockClose();
      try {
        if (!connection.isClosed()) {
          resourceNotFound(resource);
        }
      } finally {
        unlockClose();
      }
      return true;
    }
    ChatSpaceTreeEventPublisher.Initial treeInitial = null;
    ThreadTreeEventPublisher.Initial threadTreeInitial = null;
    StudioPrincipal treeActor = null;
    if (resource.kind() == ResourceKind.CHAT_SPACE_TREE
        || resource.kind() == ResourceKind.THREAD_TREE) {
      treeActor = connection.recheckAuthentication();
      if (treeActor == null) {
        handle.close();
        return true;
      }
      UUID authorizedRoot = treeRootId;
      if (resource.kind() == ResourceKind.THREAD_TREE) {
        try {
          authorizedRoot = visibleThreadRoot(treeActor, resource.id());
        } catch (RuntimeException error) {
          handle.close();
          connection.authorizationFailed(error);
          return true;
        }
        if (authorizedRoot == null || !authorizedRoot.equals(treeRootId)) {
          handle.close();
          resourceNotFound(resource);
          return true;
        }
      }
      try {
        if (resource.kind() == ResourceKind.CHAT_SPACE_TREE && chatSpaceTreePublisher != null) {
          treeInitial =
              chatSpaceTreePublisher.initialize(
                  treeActor.userId(), resource.id(), afterTreeVersion);
        } else if (resource.kind() == ResourceKind.THREAD_TREE && threadTreePublisher != null) {
          threadTreeInitial =
              threadTreePublisher.initialize(treeActor, treeRootId, afterTreeCursor);
        } else {
          throw new IllegalStateException("tree event publisher is unavailable");
        }
      } catch (RuntimeException error) {
        handle.close();
        log.warn("Tree baseline projection failed for {}", resource, error);
        enqueueResourceError(
            EventFrameCodec.TREE_SNAPSHOT_FAILED, "authoritative tree snapshot failed", resource);
        return true;
      }
    }
    ActiveSubscription installed = null;
    lockClose();
    try {
      if (!connection.isClosed()
          && accessRevision.get() == revision
          && !subscriptions.containsKey(resource)) {
        ActiveSubscription subscription = new ActiveSubscription(handle);
        current[0] = subscription;
        subscriptions.put(resource, subscription);
        if (treeInitial != null) {
          chatSpaceTreeStates.put(
              resource, chatSpaceTreePublisher.state(userId, resource.id(), treeInitial.current()));
        }
        if (threadTreeInitial != null) {
          threadTreeStates.put(
              resource,
              threadTreePublisher.state(
                  treeActor, treeRootId, threadTreeInitial.cursor(), threadTreeInitial.current()));
        }
        String treeCursor =
            treeInitial != null
                ? treeInitial.current().treeVersion()
                : threadTreeInitial == null ? null : threadTreeInitial.cursor();
        String ack =
            treeCursor == null
                ? codec.subscribed(resource, handle.cursor())
                : codec.subscribed(resource, treeCursor);
        if (!sender.enqueue(ack, admission(resource, subscription, null))) {
          connection.failBackpressure();
        } else {
          Signal initialSignal =
              treeInitial != null
                  ? treeInitial.resync()
                      ? new Signal.Resync()
                      : treeInitial.snapshot() != null
                          ? new Signal.ChatSpaceTreeSnapshot(treeInitial.snapshot())
                          : treeInitial.delta() != null
                              ? new Signal.ChatSpaceTreeDelta(treeInitial.delta())
                              : null
                  : threadTreeInitial != null
                      ? threadTreeInitial.resync()
                          ? new Signal.Resync()
                          : threadTreeInitial.snapshot() != null
                              ? new Signal.ThreadTreeSnapshot(
                                  threadTreeInitial.cursor(), threadTreeInitial.snapshot())
                              : threadTreeInitial.delta() != null
                                  ? new Signal.ThreadTreeDelta(threadTreeInitial.delta())
                                  : null
                      : null;
          if (initialSignal != null) {
            enqueueSignal(resource, subscription, initialSignal);
          }
          // Keep the buffered batch ahead of live deliveries through deliverSignal.
          handle.activate();
        }
        installed = subscription;
      }
    } finally {
      unlockClose();
    }
    if (installed == null) {
      handle.close();
      return false;
    }
    if (connection.isClosed()) {
      handle.close();
      return true;
    }
    handle.requestInitialSnapshot();
    return true;
  }

  private void processChatSpaceTreeHint(ResourceKey resource, ActiveSubscription subscription) {
    final ChatSpaceTreeEventPublisher.State treeState;
    lockClose();
    try {
      if (connection.isClosed()
          || subscription == null
          || subscriptions.get(resource) != subscription) {
        return;
      }
      treeState = chatSpaceTreeStates.get(resource);
    } finally {
      unlockClose();
    }
    if (treeState == null) {
      return;
    }
    Signal signal;
    treeState.lock.lock();
    try {
      try {
        ChatSpaceTreeEventPublisher.Advance advance = chatSpaceTreePublisher.advance(treeState);
        signal =
            advance.resync()
                ? new Signal.Resync()
                : advance.delta() == null ? null : new Signal.ChatSpaceTreeDelta(advance.delta());
      } catch (RuntimeException error) {
        log.warn("ChatSpace tree projection failed for {}", resource, error);
        signal = new Signal.ChatSpaceTreeSnapshotFailed();
      }
      // Keep cursor advancement and frame enqueue in the same per-tree order.
      if (signal != null) {
        deliverSignal(resource, subscription, signal);
      }
    } finally {
      treeState.lock.unlock();
    }
  }

  private void processThreadTreeHint(
      ResourceKey resource, ActiveSubscription subscription, boolean refresh) {
    final ThreadTreeEventPublisher.State treeState;
    lockClose();
    try {
      if (connection.isClosed()
          || subscription == null
          || subscriptions.get(resource) != subscription) {
        return;
      }
      treeState = threadTreeStates.get(resource);
    } finally {
      unlockClose();
    }
    if (treeState == null) {
      return;
    }
    Signal signal;
    treeState.lock.lock();
    try {
      try {
        if (refresh) {
          ThreadTreeEventPublisher.Snapshot snapshot = threadTreePublisher.refresh(treeState);
          signal = new Signal.ThreadTreeSnapshot(snapshot.cursor(), snapshot.nodes());
        } else {
          ThreadTreeEventPublisher.Advance advance = threadTreePublisher.advance(treeState);
          signal =
              advance.resync()
                  ? new Signal.Resync()
                  : advance.delta() == null ? null : new Signal.ThreadTreeDelta(advance.delta());
        }
      } catch (RuntimeException error) {
        log.warn("Thread tree projection failed for {}", resource, error);
        signal = new Signal.ThreadTreeSnapshotFailed();
      }
      // Keep cursor advancement and frame enqueue in the same per-tree order.
      if (signal != null) {
        deliverSignal(resource, subscription, signal);
      }
    } finally {
      treeState.lock.unlock();
    }
  }

  private void deliverSignal(ResourceKey resource, ActiveSubscription subscription, Signal signal) {
    lockClose();
    try {
      if (connection.isClosed()
          || subscription == null
          || subscriptions.get(resource) != subscription) {
        return;
      }
      if (!enqueueSignal(resource, subscription, signal)
          && signal instanceof Signal.ThreadSnapshot) {
        // The publisher advances its cursor only after successful enqueue.
        throw new IllegalStateException("thread snapshot was not queued");
      }
    } finally {
      unlockClose();
    }
  }

  void unsubscribe(ResourceKey resource) {
    ActiveSubscription released = null;
    lockClose();
    try {
      ActiveSubscription subscription = subscriptions.get(resource);
      if (subscription != null) {
        sender.discardMatching(guard -> ((FrameAdmission) guard).subscription == subscription);
        released = detach(resource);
        if (closeLock.getHoldCount() > 1) {
          pendingReleases.add(released);
          released = null;
        }
      }
    } finally {
      unlockClose();
    }
    if (released != null) {
      releaseSubscriptions(List.of(released));
    }
  }

  private ActiveSubscription detach(ResourceKey resource) {
    overflowedSnapshotVersions.remove(resource);
    chatSpaceTreeStates.remove(resource);
    threadTreeStates.remove(resource);
    return subscriptions.remove(resource);
  }

  /** 获取与连接共用的 closeLock；返回时调用方持有该锁，必须通过 {@link #unlockClose()} 释放。 */
  void lockClose() {
    closeLock.lock();
  }

  /** 在当前线程仍持有外层 closeLock 时，把必须在锁外执行的动作推迟到最外层 {@link #unlockClose()}。 */
  void runAfterUnlock(Runnable action) {
    pendingAfterUnlock.add(action);
  }

  /** 释放 closeLock；最外层释放后，先执行延迟动作，再在锁外逐个释放持锁期间延迟的订阅。 */
  void unlockClose() {
    List<ActiveSubscription> released = List.of();
    List<Runnable> actions = List.of();
    if (closeLock.getHoldCount() == 1) {
      if (!pendingReleases.isEmpty()) {
        released = List.copyOf(pendingReleases);
        pendingReleases.clear();
      }
      if (!pendingAfterUnlock.isEmpty()) {
        actions = List.copyOf(pendingAfterUnlock);
        pendingAfterUnlock.clear();
      }
    }
    closeLock.unlock();
    for (Runnable action : actions) {
      action.run();
    }
    releaseSubscriptions(released);
  }

  /**
   * Explicit refresh does not create a subscription; Hub calls happen outside the connection lock.
   */
  void refresh(ResourceKey resource) {
    StudioPrincipal actor = connection.isClosed() ? null : connection.recheckAuthentication();
    if (actor == null) {
      return;
    }
    boolean thread = resource.kind() == ResourceKind.THREAD;
    boolean threadTree = resource.kind() == ResourceKind.THREAD_TREE;
    final ActiveSubscription subscription;
    RuntimeException authorizationFailure = null;
    lockClose();
    try {
      if (connection.isClosed()) {
        return;
      }
      if (!thread && !threadTree) {
        enqueueResourceError(
            EventFrameCodec.INVALID_REFRESH_RESOURCE,
            "refresh is not supported for this resource",
            resource);
        return;
      }
      subscription = subscriptions.get(resource);
      if (subscription == null) {
        enqueueResourceError(
            EventFrameCodec.RESOURCE_NOT_SUBSCRIBED,
            "resource is not subscribed on this connection",
            resource);
        return;
      }
      final boolean readable;
      try {
        readable = canRead(resource, actor);
      } catch (RuntimeException error) {
        authorizationFailure = error;
        return;
      }
      if (!readable) {
        deny(resource, subscription);
        return;
      }
    } finally {
      unlockClose();
      if (authorizationFailure != null) {
        connection.authorizationFailed(authorizationFailure);
      }
    }
    boolean requested =
        thread
            ? hub.requestThreadSnapshot(subscription.handle())
            : hub.requestThreadTreeSnapshot(subscription.handle());
    if (requested) {
      return;
    }
    lockClose();
    try {
      if (!connection.isClosed() && subscriptions.get(resource) == subscription) {
        enqueueResourceError(
            thread ? EventFrameCodec.THREAD_SNAPSHOT_FAILED : EventFrameCodec.TREE_SNAPSHOT_FAILED,
            thread
                ? "thread snapshot could not be requested"
                : "resource refresh could not be requested",
            resource);
      }
    } finally {
      unlockClose();
    }
  }

  private void resourceNotFound(ResourceKey resource) {
    enqueueResourceError(EventFrameCodec.RESOURCE_NOT_FOUND, "Resource not found", resource);
  }

  private void deny(ResourceKey resource, ActiveSubscription subscription) {
    lockClose();
    try {
      if (!connection.isClosed() && subscriptions.get(resource) == subscription) {
        unsubscribe(resource);
        resourceNotFound(resource);
      }
    } finally {
      unlockClose();
    }
  }

  private void enqueueResourceError(String code, String message, ResourceKey resource) {
    if (!sender.enqueue(codec.error(code, message, resource))) {
      connection.failBackpressure();
    }
  }

  /**
   * 资源信号编码为帧后入队。
   *
   * <p>完整快照本身超出单帧 UTF-8 预算时只对该资源改发 {@code snapshot-ref}（Thread 带真实 DTO
   * version，执行树不带），订阅与事件流保持。Thread 同版本不重复提示；后续可发送快照照常投递。队列容量或字节预算耗尽时以 BACKPRESSURE 重置流。
   *
   * @return 该资源是否已接受本次投递（正常帧或 {@code snapshot-ref}，含同版本去重）；真实失败或已关闭时为 {@code false}，Thread
   *     发布器据此决定是否推进订阅游标
   */
  private boolean enqueueSignal(
      ResourceKey resource, ActiveSubscription subscription, Signal signal) {
    Signal delivered = signal;
    String frame;
    if (delivered instanceof Signal.ThreadSnapshotFailed) {
      frame =
          codec.error(
              EventFrameCodec.THREAD_SNAPSHOT_FAILED,
              "authoritative thread snapshot failed",
              resource);
    } else if (delivered instanceof Signal.Resync) {
      frame = codec.resync(resource);
    } else if (delivered instanceof Signal.ThreadTreeSnapshotFailed
        || delivered instanceof Signal.ChatSpaceTreeSnapshotFailed) {
      String message =
          delivered instanceof Signal.ThreadTreeSnapshotFailed
              ? "authoritative thread-tree snapshot failed"
              : "authoritative chat-space tree snapshot failed";
      frame = codec.error(EventFrameCodec.TREE_SNAPSHOT_FAILED, message, resource);
    } else {
      frame = codec.event(resource, delivered);
    }
    BooleanSupplier guard = admission(resource, subscription, delivered);
    if (!sender.enqueue(frame, guard)) {
      if (sender.exceedsFrameBudget(frame) && isOversizedSnapshotFrame(delivered)) {
        return enqueueSnapshotRef(resource, delivered, guard);
      }
      connection.failBackpressure();
      return false;
    }
    if (isOversizedSnapshotFrame(delivered)) {
      // 正常快照已交付：该资源不处于溢出提示状态。
      overflowedSnapshotVersions.remove(resource);
    }
    return true;
  }

  /** Large projections fall back to the resource's authoritative HTTP snapshot. */
  private static boolean isOversizedSnapshotFrame(Signal signal) {
    return signal instanceof Signal.ThreadSnapshot
        || signal instanceof Signal.ThreadTreeSnapshot
        || signal instanceof Signal.ChatSpaceTreeSnapshot
        || signal instanceof Signal.ChatSpaceTreeDelta
        || signal instanceof Signal.ThreadTreeDelta;
  }

  /**
   * 按资源提示“快照放不进单帧”：Thread 携带快照的真实 DTO version，执行树不带 version。
   *
   * <p>同一订阅内重复的相同 Thread 版本只提示一次；提示入队成功即视为该资源的逻辑交付，客户端据此回读 HTTP 权威事实并重新基准，因此不暂停订阅、不清空后续事实。version
   * 一律取快照的真实 DTO 值，严格 codec 拒绝缺失值，不在此合成或回退任何替代值。
   *
   * @return ref 已入队或同版本已逻辑交付时为 {@code true}；入队失败（已以 BACKPRESSURE 收尾）时为 {@code false}
   */
  private boolean enqueueSnapshotRef(ResourceKey resource, Signal signal, BooleanSupplier guard) {
    Long version = null;
    if (signal instanceof Signal.ThreadSnapshot snapshot) {
      version = snapshot.snapshot().getVersion();
      if (version != null && version.equals(overflowedSnapshotVersions.get(resource))) {
        return true; // 同一版本已逻辑交付：不重复提示，也不制造 HTTP 回读循环。
      }
    }
    // 严格 codec 要求 Thread 必须携带真实 version；缺失即编码错误，不在此合成或回退任何替代值。
    if (!sender.enqueue(codec.snapshotRef(resource, version), guard)) {
      connection.failBackpressure();
      return false;
    }
    if (version != null) {
      overflowedSnapshotVersions.put(resource, version);
    }
    return true;
  }

  void reviewSubscriptions() {
    final Map<ResourceKey, ActiveSubscription> current;
    lockClose();
    try {
      if (connection.isClosed()) {
        return;
      }
      current = Map.copyOf(subscriptions);
    } finally {
      unlockClose();
    }
    StudioPrincipal actor = connection.recheckAuthentication();
    if (actor == null) {
      return;
    }
    try {
      for (var entry : current.entrySet()) {
        if (!canRead(entry.getKey(), actor)) {
          deny(entry.getKey(), entry.getValue());
        }
      }
    } catch (RuntimeException error) {
      connection.authorizationFailed(error);
    }
  }

  private BooleanSupplier admission(
      ResourceKey resource, ActiveSubscription subscription, Signal signal) {
    return switch (resource.kind()) {
      case THREAD, THREAD_TREE, CANVAS, CHAT_SPACE, CHAT_SPACE_TREE -> new FrameAdmission(
          resource, subscription, null);
      case ACTOR_THREADS -> new FrameAdmission(
          resource,
          subscription,
          signal instanceof Signal.ActorThreadsChanged changed ? changed.rootThreadId() : null);
      case INTERACTIONS -> signal instanceof Signal.InteractionsChanged changed
          ? new FrameAdmission(resource, subscription, changed.rootThreadId())
          : null;
      case CHAT_SPACES, ENVIRONMENTS -> null;
    };
  }

  private final class FrameAdmission implements BooleanSupplier {
    private final ResourceKey resource;
    private final ActiveSubscription subscription;
    private final UUID eventRoot;

    private FrameAdmission(ResourceKey resource, ActiveSubscription subscription, UUID eventRoot) {
      this.resource = resource;
      this.subscription = subscription;
      this.eventRoot = eventRoot;
    }

    @Override
    public boolean getAsBoolean() {
      while (true) {
        long revision = accessRevision.get();
        lockClose();
        try {
          if (connection.isClosed() || subscriptions.get(resource) != subscription) {
            return false;
          }
        } finally {
          unlockClose();
        }
        StudioPrincipal actor = connection.recheckAuthentication();
        if (actor == null) {
          return false;
        }
        try {
          if (eventRoot != null) {
            if (!harnessVisibility.canReadExecutionRoot(actor, eventRoot)) {
              return false;
            }
          } else if (!canRead(resource, actor)) {
            deny(resource, subscription);
            return false;
          }
        } catch (RuntimeException error) {
          connection.authorizationFailed(error);
          return false;
        }
        // A notice arriving during the authority read invalidates its positive result.
        // Retry instead of losing a tree delta on an unrelated access change.
        if (accessRevision.get() == revision) {
          return true;
        }
      }
    }
  }

  private UUID visibleThreadRoot(StudioPrincipal actor, UUID threadId) {
    HarnessVisibility.VisibleThread visible =
        harnessVisibility.visibleThreads(actor, List.of(threadId)).get(threadId);
    return visible == null ? null : visible.root().rootId();
  }

  private boolean canRead(ResourceKey resource, StudioPrincipal actor) {
    return switch (resource.kind()) {
      case THREAD, THREAD_TREE -> harnessVisibility
          .visibleThreads(actor, List.of(resource.id()))
          .containsKey(resource.id());
      case CANVAS -> chatSpaces
          .visiblePlacement(actor.userId(), ItemKind.CANVAS, resource.id())
          .isPresent();
      case CHAT_SPACE, CHAT_SPACE_TREE -> chatSpaces.isMember(actor.userId(), resource.id());
      case CHAT_SPACES -> true;
      case ACTOR_THREADS, INTERACTIONS, ENVIRONMENTS -> true;
    };
  }

  /** 在 closeLock 内清空全部订阅状态并返回需在锁外释放的句柄；持锁重入时延迟到最外层 unlock。 */
  List<ActiveSubscription> detachAll() {
    List<ActiveSubscription> released = List.copyOf(subscriptions.values());
    subscriptions.clear();
    chatSpaceTreeStates.clear();
    threadTreeStates.clear();
    overflowedSnapshotVersions.clear();
    if (closeLock.getHoldCount() > 1) {
      pendingReleases.addAll(released);
      return List.of();
    }
    return released;
  }

  void releaseSubscriptions(List<ActiveSubscription> released) {
    Throwable fatal = null;
    for (ActiveSubscription subscription : released) {
      try {
        subscription.handle().close();
      } catch (RuntimeException | Error error) {
        if (fatal == null) {
          fatal = error;
        } else {
          fatal.addSuppressed(error);
        }
      }
    }
    if (fatal instanceof RuntimeException runtime) {
      throw runtime;
    }
    if (fatal instanceof Error error) {
      throw error;
    }
  }
}
