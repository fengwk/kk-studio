package fun.fengwk.kkstudio.web.events;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** closeLock 保护订阅索引、目录基线和溢出状态；投影读取不持有连接锁。 */
@Slf4j
final class ClientEventSubscriptions {

  /** 回调和排队帧按实例识别订阅，不能仅凭资源键匹配重订后的订阅。 */
  private static final class ActiveSubscription {
    private final ResourceKey resource;
    private Subscription handle;
    private final UUID subscriptionId;
    private final long accessRevision;
    // Under closeLock. Null directory after overflow means HTTP invalidation-only mode.
    private ChatSpaceTreeDTO directory;
    private boolean directoryDirty;
    private boolean directoryReading;
    private ThreadTreeEventPublisher.State threadTree;
    private String overflowFingerprint;

    private ActiveSubscription(ResourceKey resource, UUID subscriptionId, long accessRevision) {
      this.resource = resource;
      this.subscriptionId = subscriptionId;
      this.accessRevision = accessRevision;
    }
  }

  private final ApplicationEventHub hub;
  private final EventFrameCodec codec;
  private final EventStreamSender sender;
  private final Long userId;
  private final AtomicLong accessRevision;
  private final SpaceAccess chatSpaces;
  private final HarnessVisibility harnessVisibility;
  private final ChatSpaceTreeEventPublisher chatSpaceTreePublisher;
  private final ThreadTreeEventPublisher threadTreePublisher;
  private final Executor treeExecutor;
  private final ClientEventConnection connection;
  private final Map<ResourceKey, ActiveSubscription> subscriptions = new HashMap<>();

  ClientEventSubscriptions(
      ApplicationEventHub hub,
      EventFrameCodec codec,
      EventStreamSender sender,
      Long userId,
      AtomicLong accessRevision,
      SpaceAccess chatSpaces,
      HarnessVisibility harnessVisibility,
      ClientEventConnection.TreeProjection treeProjection,
      ClientEventConnection connection) {
    this.hub = hub;
    this.codec = codec;
    this.sender = sender;
    this.userId = userId;
    this.accessRevision = accessRevision;
    this.chatSpaces = chatSpaces;
    this.harnessVisibility = harnessVisibility;
    this.chatSpaceTreePublisher = treeProjection.chatSpaceTreePublisher();
    this.threadTreePublisher = treeProjection.threadTreePublisher();
    this.treeExecutor = treeProjection.executor();
    this.connection = connection;
  }

  void subscribe(
      ResourceKey resource, Long afterEntryId, UUID subscriptionId, String afterTreeCursor) {
    while (!connection.isClosed()) {
      long revision = accessRevision.get();
      StudioPrincipal actor = connection.recheckAuthentication();
      if (actor == null) {
        return;
      }
      final Long treeRootId;
      final boolean readable;
      try {
        boolean threadTree = resource.kind() == ResourceKind.THREAD_TREE;
        treeRootId = threadTree ? visibleThreadRoot(actor, resource.id()) : null;
        readable = threadTree ? treeRootId != null : canRead(resource, actor);
      } catch (RuntimeException error) {
        connection.authorizationFailed(error);
        return;
      }
      connection.lockClose();
      try {
        if (connection.isClosed()) {
          return;
        }
        if (!readable) {
          unsubscribe(resource);
          resourceNotFound(resource, subscriptionId);
          return;
        }
        var current = subscriptions.get(resource);
        if (current != null) {
          if (subscriptionId == null || subscriptionId.equals(current.subscriptionId)) {
            return;
          }
          unsubscribe(resource);
        }
      } finally {
        connection.unlockClose();
      }
      if (installSubscription(
          resource, treeRootId, afterEntryId, subscriptionId, afterTreeCursor, revision)) {
        return;
      }
    }
  }

  /** The Hub may read/write its upstream lease here; do not hold the connection lock. */
  private boolean installSubscription(
      ResourceKey resource,
      Long treeRootId,
      Long afterEntryId,
      UUID subscriptionId,
      String afterTreeCursor,
      long revision) {
    ResourceKey routeResource =
        treeRootId == null ? resource : new ResourceKey(ResourceKind.THREAD_TREE, treeRootId);
    ActiveSubscription subscription = new ActiveSubscription(resource, subscriptionId, revision);
    try {
      // Hub buffers signals until activate(), after the handle and projection are installed.
      subscription.handle =
          hub.subscribe(routeResource, signal -> onSignal(subscription, signal), afterEntryId);
    } catch (IllegalArgumentException error) {
      connection.lockClose();
      try {
        if (!connection.isClosed()) {
          resourceNotFound(resource, subscriptionId);
        }
      } finally {
        connection.unlockClose();
      }
      return true;
    }
    String treeCursor = null;
    Signal initialSignal = null;
    if (resource.kind() == ResourceKind.CHAT_SPACE_TREE
        || resource.kind() == ResourceKind.THREAD_TREE) {
      StudioPrincipal treeActor = connection.recheckAuthentication();
      if (treeActor == null) {
        subscription.handle.close();
        return true;
      }
      if (resource.kind() == ResourceKind.THREAD_TREE) {
        Long authorizedRoot;
        try {
          authorizedRoot = visibleThreadRoot(treeActor, resource.id());
        } catch (RuntimeException error) {
          subscription.handle.close();
          connection.authorizationFailed(error);
          return true;
        }
        if (authorizedRoot == null || !authorizedRoot.equals(treeRootId)) {
          subscription.handle.close();
          resourceNotFound(resource);
          return true;
        }
      }
      try {
        if (resource.kind() == ResourceKind.CHAT_SPACE_TREE && chatSpaceTreePublisher != null) {
          subscription.directory =
              chatSpaceTreePublisher.project(treeActor.userId(), resource.id());
          initialSignal = new Signal.ChatSpaceTreeSnapshot(subscription.directory);
        } else if (resource.kind() == ResourceKind.THREAD_TREE && threadTreePublisher != null) {
          var initial = threadTreePublisher.initialize(treeActor, treeRootId, afterTreeCursor);
          subscription.threadTree =
              threadTreePublisher.state(treeActor, treeRootId, initial.cursor(), initial.current());
          treeCursor = initial.cursor();
          initialSignal = initialSignal(initial);
        } else {
          throw new IllegalStateException("tree event publisher is unavailable");
        }
      } catch (RuntimeException error) {
        subscription.handle.close();
        log.warn("Tree baseline projection failed for {}", resource, error);
        if (subscriptionId != null) {
          if (revision != accessRevision.get()) {
            return false;
          }
          try {
            if (!canRead(resource, treeActor)) {
              resourceNotFound(resource, subscriptionId);
              return true;
            }
          } catch (RuntimeException authorizationError) {
            connection.authorizationFailed(authorizationError);
            return true;
          }
        }
        enqueueResourceError(
            EventFrameCodec.TREE_SNAPSHOT_FAILED,
            "authoritative tree snapshot failed",
            resource,
            subscriptionId);
        return true;
      }
    }
    connection.lockClose();
    try {
      if (connection.isClosed()
          || accessRevision.get() != revision
          || subscriptions.putIfAbsent(resource, subscription) != null) {
        connection.runAfterUnlock(subscription.handle::close);
        return false;
      }
      String ack =
          subscriptionId != null
              ? codec.directorySubscribed(resource, subscriptionId)
              : treeCursor == null
                  ? codec.subscribed(resource, 0L)
                  : codec.subscribed(resource, treeCursor);
      var ackResult = sender.enqueue(ack, admission(subscription, null));
      if (ackResult == EventStreamSender.Result.ACCEPTED) {
        if (initialSignal != null) {
          enqueueSignal(subscription, initialSignal);
        }
        // Keep the buffered batch ahead of live deliveries through deliverSignal.
        subscription.handle.activate();
      } else if (ackResult != EventStreamSender.Result.CLOSED) {
        connection.failBackpressure();
      }
    } finally {
      connection.unlockClose();
    }
    subscription.handle.requestInitialSnapshot();
    return true;
  }

  private static Signal initialSignal(ThreadTreeEventPublisher.Initial initial) {
    if (initial.resync()) {
      return new Signal.Resync();
    }
    if (initial.snapshot() != null) {
      return new Signal.ThreadTreeSnapshot(initial.cursor(), initial.snapshot());
    }
    return initial.delta() == null ? null : new Signal.ThreadTreeDelta(initial.delta());
  }

  private void onSignal(ActiveSubscription subscription, Signal signal) {
    Runnable hint;
    if (subscription.subscriptionId != null) {
      onDirectoryHint(subscription, signal);
      return;
    }
    if (subscription.threadTree != null
        && (signal instanceof Signal.ThreadTreeChanged
            || signal instanceof Signal.ThreadTreeRefreshRequested
            || signal instanceof Signal.Resync)) {
      hint =
          () ->
              processThreadTreeHint(
                  subscription, signal instanceof Signal.ThreadTreeRefreshRequested);
    } else {
      deliverSignal(subscription, signal);
      return;
    }
    try {
      treeExecutor.execute(hint);
    } catch (RejectedExecutionException rejected) {
      deliverSignal(
          subscription,
          signal instanceof Signal.ThreadTreeRefreshRequested
              ? new Signal.ThreadTreeSnapshotFailed()
              : new Signal.Resync());
    }
  }

  private boolean isActive(ActiveSubscription subscription) {
    connection.lockClose();
    try {
      return !connection.isClosed() && subscriptions.get(subscription.resource) == subscription;
    } finally {
      connection.unlockClose();
    }
  }

  private void onDirectoryHint(ActiveSubscription subscription, Signal signal) {
    connection.lockClose();
    try {
      if (!isCurrent(subscription)) {
        return;
      }
      if (signal instanceof Signal.Resync) {
        resetDirectory(subscription);
      } else if (signal instanceof Signal.ChatSpaceTreeChanged) {
        subscription.directoryDirty = true;
        if (!subscription.directoryReading) {
          subscription.directoryReading = true;
          connection.runAfterUnlock(
              () -> {
                try {
                  treeExecutor.execute(() -> projectDirectoryChanges(subscription));
                } catch (RejectedExecutionException rejected) {
                  resetDirectory(subscription);
                }
              });
        }
      }
    } finally {
      connection.unlockClose();
    }
  }

  private void projectDirectoryChanges(ActiveSubscription subscription) {
    while (true) {
      ChatSpaceTreeDTO before;
      connection.lockClose();
      try {
        if (!isCurrent(subscription)) {
          return;
        }
        if (subscription.accessRevision != accessRevision.get()) {
          resetDirectory(subscription);
          return;
        }
        if (!subscription.directoryDirty) {
          subscription.directoryReading = false;
          return;
        }
        subscription.directoryDirty = false;
        before = subscription.directory;
        if (before == null) {
          enqueueSnapshotRef(subscription, null, admission(subscription, null));
          continue;
        }
      } finally {
        connection.unlockClose();
      }

      ChatSpaceTreeDTO current;
      ChatSpaceTreeEventPublisher.Delta delta;
      try {
        current = chatSpaceTreePublisher.project(userId, subscription.resource.id());
        delta = ChatSpaceTreeEventPublisher.diff(before, current);
      } catch (RuntimeException error) {
        log.warn("ChatSpace tree projection failed for {}", subscription.resource, error);
        resetDirectory(subscription);
        return;
      }
      connection.lockClose();
      try {
        if (!isCurrent(subscription)) {
          return;
        }
        if (subscription.accessRevision != accessRevision.get()) {
          resetDirectory(subscription);
          return;
        }
        if (delta != null
            && enqueueSignal(subscription, new Signal.ChatSpaceTreeDelta(delta))
            && subscription.directory != null) {
          subscription.directory = current;
        }
      } finally {
        connection.unlockClose();
      }
    }
  }

  private boolean isCurrent(ActiveSubscription subscription) {
    return !connection.isClosed() && subscriptions.get(subscription.resource) == subscription;
  }

  private void resetDirectory(ActiveSubscription subscription) {
    connection.lockClose();
    try {
      if (isCurrent(subscription)) {
        unsubscribe(subscription.resource);
        enqueueFrame(codec.resync(subscription.resource, subscription.subscriptionId), null);
      }
    } finally {
      connection.unlockClose();
    }
  }

  private void processThreadTreeHint(ActiveSubscription subscription, boolean refresh) {
    if (!isActive(subscription)) {
      return;
    }
    var treeState = subscription.threadTree;
    Signal signal;
    treeState.lock.lock();
    try {
      try {
        if (refresh) {
          ThreadTreeEventPublisher.Snapshot snapshot = threadTreePublisher.refresh(treeState);
          signal = new Signal.ThreadTreeSnapshot(snapshot.cursor(), snapshot.nodes());
        } else {
          ThreadTreeEventPublisher.Delta delta = threadTreePublisher.advance(treeState);
          signal = delta == null ? null : new Signal.ThreadTreeDelta(delta);
        }
      } catch (RuntimeException error) {
        log.warn("Thread tree projection failed for {}", subscription.resource, error);
        signal = new Signal.ThreadTreeSnapshotFailed();
      }
      // Keep cursor advancement and frame enqueue in the same per-tree order.
      if (signal != null) {
        deliverSignal(subscription, signal);
      }
    } finally {
      treeState.lock.unlock();
    }
  }

  private void deliverSignal(ActiveSubscription subscription, Signal signal) {
    connection.lockClose();
    try {
      if (connection.isClosed() || subscriptions.get(subscription.resource) != subscription) {
        return;
      }
      if (!enqueueSignal(subscription, signal) && signal instanceof Signal.ThreadSnapshot) {
        // The publisher advances its cursor only after successful enqueue.
        throw new IllegalStateException("thread snapshot was not queued");
      }
    } finally {
      connection.unlockClose();
    }
  }

  void unsubscribe(ResourceKey resource) {
    connection.lockClose();
    try {
      ActiveSubscription subscription = subscriptions.remove(resource);
      if (subscription != null) {
        sender.discardMatching(guard -> ((FrameAdmission) guard).subscription == subscription);
        connection.runAfterUnlock(subscription.handle::close);
      }
    } finally {
      connection.unlockClose();
    }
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
    connection.lockClose();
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
      if (thread) {
        // Refresh requests a full snapshot. Even an unchanged projection must get a response.
        subscription.overflowFingerprint = null;
      }
    } finally {
      connection.unlockClose();
    }
    final boolean readable;
    try {
      readable = canRead(resource, actor);
    } catch (RuntimeException error) {
      connection.authorizationFailed(error);
      return;
    }
    if (!readable) {
      deny(subscription);
      return;
    }
    boolean requested =
        thread
            ? hub.requestThreadSnapshot(subscription.handle)
            : hub.requestThreadTreeSnapshot(subscription.handle);
    if (requested) {
      return;
    }
    connection.lockClose();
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
      connection.unlockClose();
    }
  }

  private void resourceNotFound(ResourceKey resource) {
    resourceNotFound(resource, null);
  }

  private void resourceNotFound(ResourceKey resource, UUID subscriptionId) {
    enqueueResourceError(
        EventFrameCodec.RESOURCE_NOT_FOUND, "Resource not found", resource, subscriptionId);
  }

  private void deny(ActiveSubscription subscription) {
    connection.lockClose();
    try {
      if (!connection.isClosed() && subscriptions.get(subscription.resource) == subscription) {
        unsubscribe(subscription.resource);
        resourceNotFound(subscription.resource, subscription.subscriptionId);
      }
    } finally {
      connection.unlockClose();
    }
  }

  private void enqueueResourceError(String code, String message, ResourceKey resource) {
    enqueueResourceError(code, message, resource, null);
  }

  private void enqueueResourceError(
      String code, String message, ResourceKey resource, UUID subscriptionId) {
    switch (sender.enqueue(codec.error(code, message, resource, subscriptionId))) {
      case ACCEPTED, CLOSED -> {}
      case BACKPRESSURE, TOO_LARGE -> connection.failBackpressure();
    }
  }

  /**
   * 资源信号编码为帧后入队。
   *
   * <p>完整快照本身超出单帧 UTF-8 预算时只对该资源改发 {@code snapshot-ref}（Thread 带真实 DTO
   * version，执行树不带），订阅与事件流保持；非快照事件超预算时改发该资源 resync。Thread 同投影不重复提示；后续可发送快照照常投递。队列容量或字节预算耗尽时以
   * BACKPRESSURE 重置流。
   *
   * @return 该资源是否已接受本次投递（正常帧或 {@code snapshot-ref}，含同投影去重）；真实失败或已关闭时为 {@code false}，Thread
   *     发布器据此决定是否推进订阅游标
   */
  private boolean enqueueSignal(ActiveSubscription subscription, Signal signal) {
    ResourceKey resource = subscription.resource;
    BooleanSupplier guard = admission(subscription, signal);
    String frame;
    if (signal instanceof Signal.ThreadSnapshotFailed) {
      frame =
          codec.error(
              EventFrameCodec.THREAD_SNAPSHOT_FAILED,
              "authoritative thread snapshot failed",
              resource);
    } else if (signal instanceof Signal.Resync) {
      frame = codec.resync(resource);
    } else if (signal instanceof Signal.ThreadTreeSnapshotFailed) {
      frame =
          codec.error(
              EventFrameCodec.TREE_SNAPSHOT_FAILED,
              "authoritative thread-tree snapshot failed",
              resource);
    } else {
      return switch (sender.enqueueEvent(
          codec.event(resource, signal, subscription.subscriptionId), guard)) {
        case ACCEPTED -> {
          if (signal instanceof Signal.ThreadSnapshot) {
            subscription.overflowFingerprint = null;
          }
          yield true;
        }
        case CLOSED -> false;
        case BACKPRESSURE -> {
          connection.failBackpressure();
          yield false;
        }
        case TOO_LARGE -> isOversizedSnapshotFrame(signal)
            ? enqueueSnapshotRef(subscription, signal, guard)
            : enqueueFrame(codec.resync(resource), guard);
      };
    }
    return enqueueFrame(frame, guard);
  }

  private boolean enqueueFrame(String frame, BooleanSupplier guard) {
    return switch (sender.enqueue(frame, guard)) {
      case ACCEPTED -> true;
      case CLOSED -> false;
      case BACKPRESSURE, TOO_LARGE -> {
        connection.failBackpressure();
        yield false;
      }
    };
  }

  /** Large projections fall back to the resource's authoritative HTTP snapshot. */
  private static boolean isOversizedSnapshotFrame(Signal signal) {
    return signal instanceof Signal.ThreadSnapshot
        || signal instanceof Signal.ThreadTreeSnapshot
        || signal instanceof Signal.ChatSpaceTreeSnapshot
        || signal instanceof Signal.ChatSpaceTreeDelta
        || signal instanceof Signal.ThreadTreeDelta;
  }

  /** 同一投影只提示一次；显式 refresh 要求全量响应，不能由在途增量消耗。 */
  private boolean enqueueSnapshotRef(
      ActiveSubscription subscription, Signal signal, BooleanSupplier guard) {
    Long version = null;
    String fingerprint = null;
    if (signal instanceof Signal.ThreadSnapshot snapshot) {
      version = snapshot.snapshot().getThread().getVersion();
      fingerprint = codec.fingerprint(snapshot);
      if (fingerprint.equals(subscription.overflowFingerprint)) {
        return true;
      }
    }
    switch (sender.enqueue(
        codec.snapshotRef(subscription.resource, version, fingerprint, subscription.subscriptionId),
        guard)) {
      case CLOSED -> {
        return false;
      }
      case BACKPRESSURE, TOO_LARGE -> {
        connection.failBackpressure();
        return false;
      }
      case ACCEPTED -> {}
    }
    subscription.directory = null;
    subscription.overflowFingerprint = fingerprint;
    return true;
  }

  void reviewSubscriptions() {
    final List<ActiveSubscription> current;
    connection.lockClose();
    try {
      if (connection.isClosed()) {
        return;
      }
      current = List.copyOf(subscriptions.values());
    } finally {
      connection.unlockClose();
    }
    StudioPrincipal actor = connection.recheckAuthentication();
    if (actor == null) {
      return;
    }
    try {
      for (var subscription : current) {
        if (!canRead(subscription.resource, actor)) {
          deny(subscription);
        } else if (subscription.subscriptionId != null
            && subscription.accessRevision != accessRevision.get()) {
          resetDirectory(subscription);
        }
      }
    } catch (RuntimeException error) {
      connection.authorizationFailed(error);
    }
  }

  private BooleanSupplier admission(ActiveSubscription subscription, Signal signal) {
    return switch (subscription.resource.kind()) {
      case THREAD, THREAD_TREE, CHAT_SPACE, CHAT_SPACE_TREE, CHAT_SPACE_TRASH -> new FrameAdmission(
          subscription, null);
      case ACTOR_THREADS -> new FrameAdmission(
          subscription,
          signal instanceof Signal.ActorThreadsChanged changed ? changed.rootThreadId() : null);
      case INTERACTIONS -> signal instanceof Signal.InteractionsChanged changed
          ? new FrameAdmission(subscription, changed.rootThreadId())
          : null;
      case CHAT_SPACES, ENVIRONMENTS -> null;
    };
  }

  private final class FrameAdmission implements BooleanSupplier {
    private final ActiveSubscription subscription;
    private final Long eventRoot;

    private FrameAdmission(ActiveSubscription subscription, Long eventRoot) {
      this.subscription = subscription;
      this.eventRoot = eventRoot;
    }

    @Override
    public boolean getAsBoolean() {
      while (true) {
        long revision = accessRevision.get();
        if (!isActive(subscription)) {
          return false;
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
          } else if (!canRead(subscription.resource, actor)) {
            deny(subscription);
            return false;
          }
        } catch (RuntimeException error) {
          connection.authorizationFailed(error);
          return false;
        }
        // A notice arriving during the authority read invalidates its positive result.
        // Recheck membership before deciding whether to deny or rebuild a directory baseline.
        if (accessRevision.get() == revision) {
          if (subscription.subscriptionId != null && subscription.accessRevision != revision) {
            resetDirectory(subscription);
            return false;
          }
          return subscription.subscriptionId == null || isActive(subscription);
        }
      }
    }
  }

  private Long visibleThreadRoot(StudioPrincipal actor, Long threadId) {
    HarnessVisibility.VisibleThread visible =
        harnessVisibility.visibleThreads(actor, List.of(threadId)).get(threadId);
    return visible == null ? null : visible.root().rootId();
  }

  private boolean canRead(ResourceKey resource, StudioPrincipal actor) {
    return switch (resource.kind()) {
      case THREAD, THREAD_TREE -> harnessVisibility
          .visibleThreads(actor, List.of(resource.id()))
          .containsKey(resource.id());
      case CHAT_SPACE_TRASH -> chatSpaces.isMember(actor.userId(), resource.id())
          && chatSpaceTreePublisher.isOwner(actor.userId(), resource.id());
      case CHAT_SPACE, CHAT_SPACE_TREE -> chatSpaces.isMember(actor.userId(), resource.id());
      case CHAT_SPACES, ACTOR_THREADS, INTERACTIONS, ENVIRONMENTS -> true;
    };
  }

  /** 在 closeLock 内清空全部订阅状态；句柄在最外层解锁之后逐个释放。 */
  void detachAll() {
    subscriptions
        .values()
        .forEach(subscription -> connection.runAfterUnlock(subscription.handle::close));
    subscriptions.clear();
  }
}
