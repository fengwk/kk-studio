package fun.fengwk.kkstudio.web.events;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO;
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
    // Written under closeLock; read around the writer's lock-free authority lookup.
    private volatile long trashAccessRevision;
    // Under closeLock. Null directory after overflow means HTTP invalidation-only mode.
    private ChatSpaceTreeDTO directory;
    private boolean hintPending;
    private boolean hintWorkerRunning;
    private ThreadTreeEventPublisher.State threadTree;
    private String overflowFingerprint;

    private ActiveSubscription(ResourceKey resource, UUID subscriptionId) {
      this.resource = resource;
      this.subscriptionId = subscriptionId;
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
        if (accessRevision.get() != revision) {
          continue;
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
    ActiveSubscription subscription = new ActiveSubscription(resource, subscriptionId);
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
    // Own the handle before doing projection I/O so close, unsubscribe and revocation can
    // detach it even while the initial read is in flight. The Hub still buffers all hints.
    connection.lockClose();
    try {
      if (connection.isClosed()
          || accessRevision.get() != revision
          || subscriptions.putIfAbsent(resource, subscription) != null) {
        connection.runAfterUnlock(subscription.handle::close);
        return false;
      }
    } finally {
      connection.unlockClose();
    }

    boolean activated = false;
    try {
      String treeCursor = null;
      Signal initialSignal =
          resource.kind() == ResourceKind.WORKBENCH_TABS ? new Signal.WorkbenchTabsChanged() : null;
      ChatSpaceTreeDTO directory = null;
      ThreadTreeEventPublisher.State threadTree = null;
      if (resource.kind() == ResourceKind.CHAT_SPACE_TREE
          || resource.kind() == ResourceKind.THREAD_TREE) {
        StudioPrincipal treeActor = connection.recheckAuthentication();
        if (treeActor == null || !isActive(subscription)) {
          return true;
        }
        if (resource.kind() == ResourceKind.THREAD_TREE) {
          Long authorizedRoot;
          try {
            authorizedRoot = visibleThreadRoot(treeActor, resource.id());
          } catch (RuntimeException error) {
            connection.authorizationFailed(error);
            return true;
          }
          if (!treeRootId.equals(authorizedRoot)) {
            deny(subscription);
            return true;
          }
        }
        try {
          if (resource.kind() == ResourceKind.CHAT_SPACE_TREE) {
            directory = chatSpaceTreePublisher.project(treeActor.userId(), resource.id());
            initialSignal = new Signal.ChatSpaceTreeSnapshot(directory);
          } else {
            var initial = threadTreePublisher.initialize(treeActor, treeRootId, afterTreeCursor);
            threadTree =
                threadTreePublisher.state(
                    treeActor, treeRootId, initial.cursor(), initial.current());
            treeCursor = initial.cursor();
            initialSignal = initialSignal(initial);
          }
        } catch (RuntimeException error) {
          if (subscriptionId != null && !checkAccess(subscription, null)) {
            return true;
          }
          log.warn("Tree baseline projection failed for {}", resource, error);
          connection.lockClose();
          try {
            if (detach(subscription)) {
              enqueueResourceError(
                  EventFrameCodec.TREE_SNAPSHOT_FAILED,
                  "authoritative tree snapshot failed",
                  resource,
                  subscriptionId);
            }
          } finally {
            connection.unlockClose();
          }
          return true;
        }
      }
      connection.lockClose();
      try {
        if (!isCurrent(subscription)) {
          return true;
        }
        if (accessRevision.get() != revision) {
          return false;
        }
        subscription.directory = directory;
        subscription.threadTree = threadTree;
        String ack =
            subscriptionId != null
                ? codec.directorySubscribed(resource, subscriptionId)
                : treeCursor == null
                    ? codec.subscribed(resource, 0L)
                    : codec.subscribed(resource, treeCursor);
        switch (sender.enqueue(ack, admission(subscription, null))) {
          case ACCEPTED -> {
            if (isCurrent(subscription)
                && (initialSignal == null || enqueueSignal(subscription, initialSignal))) {
              // Keep the buffered batch ahead of live deliveries through deliverSignal.
              subscription.handle.activate();
              activated = true;
            }
          }
          case CLOSED -> {}
          case BACKPRESSURE, TOO_LARGE -> connection.failBackpressure();
        }
      } finally {
        connection.unlockClose();
      }
      if (activated) {
        subscription.handle.requestInitialSnapshot();
      }
      return true;
    } finally {
      if (!activated) {
        connection.lockClose();
        try {
          detach(subscription);
        } finally {
          connection.unlockClose();
        }
      }
    }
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
    if (signal instanceof Signal.ChatSpaceTreeChanged
        || signal instanceof Signal.ChatSpaceTrashAccessChanged) {
      queueSpaceHint(subscription);
      return;
    }
    if (subscription.subscriptionId != null && signal instanceof Signal.Resync) {
      resetDirectory(subscription);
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
      return isCurrent(subscription);
    } finally {
      connection.unlockClose();
    }
  }

  private void queueSpaceHint(ActiveSubscription subscription) {
    connection.lockClose();
    try {
      if (!isCurrent(subscription)) {
        return;
      }
      if (subscription.resource.kind() == ResourceKind.CHAT_SPACE_TRASH) {
        subscription.trashAccessRevision++;
      }
      subscription.hintPending = true;
      if (!subscription.hintWorkerRunning) {
        subscription.hintWorkerRunning = true;
        // Hints can arrive during activate(). Do not query PostgreSQL or execute callbacks
        // while holding the connection (or sender) lock.
        connection.runAfterUnlock(() -> submitSpaceHintWorker(subscription));
      }
    } finally {
      connection.unlockClose();
    }
  }

  private void submitSpaceHintWorker(ActiveSubscription subscription) {
    try {
      treeExecutor.execute(() -> processSpaceHints(subscription));
    } catch (RejectedExecutionException rejected) {
      if (subscription.resource.kind() == ResourceKind.CHAT_SPACE_TREE) {
        resetDirectory(subscription);
      } else {
        connection.lockClose();
        try {
          if (isCurrent(subscription)) {
            connection.failBackpressure();
          }
        } finally {
          connection.unlockClose();
        }
      }
    }
  }

  private void processSpaceHints(ActiveSubscription subscription) {
    boolean trash = subscription.resource.kind() == ResourceKind.CHAT_SPACE_TRASH;
    try {
      while (true) {
        ChatSpaceTreeDTO before;
        connection.lockClose();
        try {
          if (!isCurrent(subscription)) {
            return;
          }
          if (!subscription.hintPending) {
            subscription.hintWorkerRunning = false;
            return;
          }
          subscription.hintPending = false;
          before = subscription.directory;
          if (!trash && before == null) {
            enqueueSnapshotRef(subscription, null, admission(subscription, null));
            continue;
          }
        } finally {
          connection.unlockClose();
        }
        if (trash) {
          if (!checkAccess(subscription, null)) {
            return;
          }
        } else {
          projectDirectoryChange(subscription, before);
        }
      }
    } catch (RuntimeException error) {
      if (trash) {
        connection.authorizationFailed(error);
      } else if (checkAccess(subscription, null)) {
        log.warn("ChatSpace directory update failed for {}", subscription.resource, error);
        resetDirectory(subscription);
      }
    }
  }

  private void projectDirectoryChange(ActiveSubscription subscription, ChatSpaceTreeDTO before) {
    // Directory visibility is all-or-nothing membership; an unrelated access hint does not
    // invalidate this projection. Every frame still checks current membership at send time.
    var current = chatSpaceTreePublisher.project(userId, subscription.resource.id());
    var delta = ChatSpaceTreeEventPublisher.diff(before, current);
    connection.lockClose();
    try {
      if (isCurrent(subscription)
          && delta != null
          && enqueueSignal(subscription, new Signal.ChatSpaceTreeDelta(delta))
          && subscription.directory != null) {
        subscription.directory = current;
      }
    } finally {
      connection.unlockClose();
    }
  }

  private boolean isCurrent(ActiveSubscription subscription) {
    return !connection.isClosed() && subscriptions.get(subscription.resource) == subscription;
  }

  private void resetDirectory(ActiveSubscription subscription) {
    connection.lockClose();
    try {
      if (detach(subscription)) {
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
      ActiveSubscription subscription = subscriptions.get(resource);
      if (subscription != null) {
        detach(subscription);
      }
    } finally {
      connection.unlockClose();
    }
  }

  /** Caller holds closeLock; never discard frames of a successor subscription. */
  private boolean detach(ActiveSubscription subscription) {
    if (!subscriptions.remove(subscription.resource, subscription)) {
      return false;
    }
    sender.discardMatching(guard -> ((FrameAdmission) guard).subscription == subscription);
    connection.runAfterUnlock(subscription.handle::close);
    return true;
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

  private void resourceNotFound(ResourceKey resource, UUID subscriptionId) {
    enqueueResourceError(
        EventFrameCodec.RESOURCE_NOT_FOUND, "Resource not found", resource, subscriptionId);
  }

  private void deny(ActiveSubscription subscription) {
    connection.lockClose();
    try {
      if (detach(subscription)) {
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
      case WORKBENCH_TABS, CHAT_SPACES, ENVIRONMENTS -> null;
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
      return checkAccess(subscription, eventRoot);
    }
  }

  private boolean checkAccess(ActiveSubscription subscription, Long eventRoot) {
    while (isActive(subscription)) {
      long revision = accessRevision.get();
      long trashRevision = subscription.trashAccessRevision;
      StudioPrincipal actor = connection.recheckAuthentication();
      if (actor == null) {
        return false;
      }
      final boolean readable;
      try {
        readable =
            eventRoot == null
                ? canRead(subscription.resource, actor)
                : harnessVisibility.canReadExecutionRoot(actor, eventRoot);
      } catch (RuntimeException error) {
        connection.authorizationFailed(error);
        return false;
      }
      connection.lockClose();
      try {
        if (!isCurrent(subscription)) {
          return false;
        }
        // Demotion uses the same-space change hint, not the global access-revoked channel.
        if (revision != accessRevision.get() || trashRevision != subscription.trashAccessRevision) {
          continue;
        }
        if (!readable && eventRoot == null && detach(subscription)) {
          resourceNotFound(subscription.resource, subscription.subscriptionId);
        }
        return readable;
      } finally {
        connection.unlockClose();
      }
    }
    return false;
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
      case WORKBENCH_TABS, CHAT_SPACES, ACTOR_THREADS, INTERACTIONS, ENVIRONMENTS -> true;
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
