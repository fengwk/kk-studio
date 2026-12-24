package fun.fengwk.kkstudio.ide.view;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * IDE 视图绑定的授权边界：READY 实例、事件节点已确认的 claim 意图，以及权威快照中的 owner 绑定。
 *
 * <p>任何写命令发出前都必须在这里通过三道检查：本节点当前 READY、事件节点精确确认同一 view/claim、快照中的 browserSession/epoch 仍是调用方的。检查失败一律
 * 失败关闭，绝不把“查不到”当成“可以新建”。
 */
final class IdeBindings {

  private final IdeCommandTransport transport;
  private final IdeBrowserUseAccess browserUse;
  private final IdeSnapshots snapshots;
  private final Map<UserBindingKey, UserBinding> userBindings = new HashMap<>();
  // 保护 userBindings；锁内会读取 Daemon 会话状态，可能等待会话锁。
  private final ReentrantLock lock = new ReentrantLock();

  IdeBindings(
      IdeCommandTransport transport, IdeBrowserUseAccess browserUse, IdeSnapshots snapshots) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.browserUse = Objects.requireNonNull(browserUse, "browserUse");
    this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
    this.snapshots.onSnapshot(this::retainSnapshot);
  }

  /** 本节点当前 READY 的 Daemon 进程身份；没有就绪连接时命令未发送。 */
  DaemonConnectionIdentity requireReady(EnvironmentId environmentId) {
    lock.lock();
    try {
      DaemonConnectionIdentity identity =
          transport
              .connectionIdentity(environmentId)
              .orElseThrow(
                  () ->
                      DomainException.unavailable(
                          "DAEMON_NOT_READY", "environment daemon is not ready"));
      evictOtherGenerations(identity);
      return identity;
    } finally {
      lock.unlock();
    }
  }

  /** 事件节点必须确认同一 view/claim 的浏览器使用意图。 */
  void requireIntent(
      UUID eventNodeId,
      UUID connectionId,
      UUID browserSessionId,
      EnvironmentId environmentId,
      UUID viewId,
      UUID claimId,
      UUID userId) {
    boolean matched;
    try {
      matched =
          browserUse.findExactIntent(
              eventNodeId, connectionId, browserSessionId, environmentId, viewId, claimId, userId);
    } catch (DomainException error) {
      if ("IDE_UNAVAILABLE".equals(error.reason()) || "DAEMON_NOT_READY".equals(error.reason())) {
        throw error;
      }
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser IDE usage intent is unavailable", error);
    } catch (RuntimeException error) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser IDE usage intent is unavailable", error);
    }
    if (!matched) {
      throw IdeProtocol.staleBinding("browser IDE usage intent is no longer confirmed");
    }
  }

  /** 从权威快照取调用方声明的那条绑定；缓存缺失时先读一次 Daemon 快照。 */
  Binding requireBinding(
      EnvironmentId environmentId,
      UUID viewId,
      UUID browserSessionId,
      long bindingEpoch,
      String expectedDaemonInstanceId,
      UUID userId) {
    DaemonConnectionIdentity identity = requireReady(environmentId);
    requireKnownUserIfPresent(userId, identity, viewId);
    requireExpectedInstance(identity, expectedDaemonInstanceId);
    IdeViewSnapshotStore.View view = snapshots.cachedView(identity, viewId).orElse(null);
    if (view == null) {
      view = snapshots.refresh(environmentId, identity).find(viewId).orElse(null);
    }
    if (view == null) {
      throw IdeProtocol.viewGone("IDE view is gone; open a new view before retrying");
    }
    if (!view.browserSessionId().equals(browserSessionId)) {
      throw IdeProtocol.viewOwnedByOther();
    }
    if (view.bindingEpoch() != bindingEpoch || view.bindingReleased()) {
      throw IdeProtocol.staleBinding("IDE view binding has been replaced");
    }
    view = confirmUser(identity, view, userId, OwnerEvidence.EXISTING);
    requireIntent(
        view.eventNodeId(),
        view.connectionId(),
        browserSessionId,
        environmentId,
        viewId,
        view.claimId(),
        userId);
    view = requireCurrentBinding(identity, view);
    if (view.bindingReleased()) {
      throw IdeProtocol.staleBinding("IDE view binding has been released");
    }
    return new Binding(identity, view);
  }

  private static void requireExpectedInstance(
      DaemonConnectionIdentity identity, String expectedDaemonInstanceId) {
    IdeInputs.requireCurrentInstance(
        expectedDaemonInstanceId, "expectedDaemonInstanceId is required", identity);
  }

  void requireKnownUserIfPresent(UUID userId, DaemonConnectionIdentity identity, UUID viewId) {
    UUID boundUser = boundUser(identity, viewId);
    if (boundUser != null && !boundUser.equals(userId)) {
      throw notFound();
    }
  }

  enum OwnerEvidence {
    /** Existing ownership, or the authenticated user of the original physical connection. */
    EXISTING,
    /** Caller checked a FIRST admission and its result, or an exact authenticated bound proof. */
    VERIFIED
  }

  /** Confirm ownership only against the current accepted binding; never infer it from an epoch. */
  IdeViewSnapshotStore.View confirmUser(
      DaemonConnectionIdentity identity,
      IdeViewSnapshotStore.View view,
      UUID userId,
      OwnerEvidence evidence) {
    Objects.requireNonNull(userId, "userId");
    UUID known = boundUser(identity, view.viewId());
    if (known != null && !known.equals(userId)) {
      throw notFound();
    }
    if (known == null && evidence == OwnerEvidence.EXISTING) {
      UUID originalUser =
          browserUse
              .authenticatedBoundProofs(
                  view.eventNodeId(), view.connectionId(), view.browserSessionId())
              .map(IdeBrowserUseAccess.Proofs::userId)
              .orElseThrow(IdeBindings::notFound);
      if (!originalUser.equals(userId)) {
        throw notFound();
      }
    }
    lock.lock();
    try {
      UserBindingKey key = new UserBindingKey(identity, view.viewId());
      UserBinding previous = userBindings.get(key);
      if (previous != null && !previous.userId().equals(userId)) {
        throw notFound();
      }
      IdeViewSnapshotStore.View current = requireCurrentBinding(identity, view);
      if (previous != null && current.bindingEpoch() < previous.epoch()) {
        throw IdeProtocol.staleBinding("IDE user binding has advanced");
      }
      if (previous == null || current.bindingEpoch() > previous.epoch()) {
        userBindings.put(key, new UserBinding(userId, current.bindingEpoch()));
      }
      return current;
    } finally {
      lock.unlock();
    }
  }

  private IdeViewSnapshotStore.View requireCurrentBinding(
      DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {
    snapshots.requireCurrentGeneration(identity);
    return snapshots
        .cachedView(identity, view.viewId())
        .filter(
            candidate ->
                candidate.state() == view.state() && IdeSnapshots.sameBinding(candidate, view))
        .orElseThrow(
            () -> IdeProtocol.staleBinding("IDE binding changed during user confirmation"));
  }

  void evictGoneView(DaemonConnectionIdentity identity, IdeViewSnapshotStore.View expected) {
    lock.lock();
    try {
      UserBindingKey key = new UserBindingKey(identity, expected.viewId());
      if (snapshots
          .cachedView(identity, expected.viewId())
          .map(current -> IdeSnapshots.sameBinding(current, expected))
          .orElse(true)) {
        userBindings.remove(key);
      }
    } finally {
      lock.unlock();
    }
  }

  UUID boundUser(DaemonConnectionIdentity identity, UUID viewId) {
    lock.lock();
    try {
      UserBinding binding = userBindings.get(new UserBindingKey(identity, viewId));
      return binding == null ? null : binding.userId();
    } finally {
      lock.unlock();
    }
  }

  UUID boundUser(DaemonConnectionIdentity identity, UUID viewId, long epoch) {
    lock.lock();
    try {
      UserBinding binding = userBindings.get(new UserBindingKey(identity, viewId));
      return binding == null || binding.epoch() != epoch ? null : binding.userId();
    } finally {
      lock.unlock();
    }
  }

  static void requireSameScope(IdeViewSnapshotStore.View view, UUID chatSpaceId) {
    if (!Objects.equals(view.chatSpaceId(), chatSpaceId)) {
      throw IdeProtocol.staleBinding("IDE view authorization scope has changed");
    }
  }

  int trackedUserBindingCount() {
    lock.lock();
    try {
      return userBindings.size();
    } finally {
      lock.unlock();
    }
  }

  private void retainSnapshot(EnvironmentId environmentId) {
    lock.lock();
    try {
      // 通知可能迟到，只按当前 READY 实例及其最新缓存清理。
      transport
          .connectionIdentity(environmentId)
          .ifPresent(
              current -> {
                evictOtherGenerations(current);
                userBindings
                    .keySet()
                    .removeIf(
                        key ->
                            key.identity().equals(current)
                                && snapshots.cachedView(current, key.viewId()).isEmpty());
              });
    } finally {
      lock.unlock();
    }
  }

  private void evictOtherGenerations(DaemonConnectionIdentity current) {
    EnvironmentId environmentId = current.environmentId();
    userBindings
        .keySet()
        .removeIf(
            key ->
                key.identity().environmentId().equals(environmentId)
                    && !key.identity().equals(current));
  }

  private static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }

  private record UserBindingKey(DaemonConnectionIdentity identity, UUID viewId) {
    private UserBindingKey {
      Objects.requireNonNull(identity, "identity");
      Objects.requireNonNull(viewId, "viewId");
    }
  }

  private record UserBinding(UUID userId, long epoch) {}

  /** 一条已确认的 owner 绑定：READY 实例与权威快照中的视图。 */
  record Binding(DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {}
}
