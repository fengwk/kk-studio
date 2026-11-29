package fun.fengwk.kkstudio.ide;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * IDE 视图绑定的授权边界：READY 实例、事件节点已确认的 claim 意图，以及权威快照中的 owner 绑定。
 *
 * <p>任何写命令发出前都必须在这里通过三道检查：本节点当前 READY、事件节点精确确认同一 view/claim、快照中的 browserSession/epoch 仍是调用方的。检查失败一律
 * 失败关闭，绝不把“查不到”当成“可以新建”。
 */
final class IdeBindings {

  private final IdeCommandTransport transport;
  private final IdeBrowserUseGateway browserUse;
  private final IdeSnapshots snapshots;
  private final ConcurrentMap<UserBindingKey, UUID> userBindings = new ConcurrentHashMap<>();
  private final ConcurrentMap<UserBindingKey, Integer> inFlightCreates = new ConcurrentHashMap<>();

  IdeBindings(
      IdeCommandTransport transport, IdeBrowserUseGateway browserUse, IdeSnapshots snapshots) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.browserUse = Objects.requireNonNull(browserUse, "browserUse");
    this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
    this.snapshots.onSnapshot(this::retainSnapshot);
  }

  /** 本节点当前 READY 的 Daemon 进程身份；没有就绪连接时命令未发送。 */
  DaemonConnectionIdentity requireReady(EnvironmentId environmentId) {
    DaemonConnectionIdentity identity =
        transport
            .connectionIdentity(environmentId)
            .orElseThrow(
                () ->
                    DomainException.unavailable(
                        "DAEMON_NOT_READY", "environment daemon is not ready"));
    evictOtherGenerations(identity);
    return identity;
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
    if (view.bindingEpoch() != bindingEpoch) {
      throw IdeProtocol.staleBinding("IDE view binding has been replaced");
    }
    requireIntent(
        view.eventNodeId(),
        view.connectionId(),
        browserSessionId,
        environmentId,
        viewId,
        view.claimId(),
        userId);
    return new Binding(identity, view);
  }

  private static void requireExpectedInstance(
      DaemonConnectionIdentity identity, String expectedDaemonInstanceId) {
    IdeInputs.requireCurrentInstance(
        expectedDaemonInstanceId, "expectedDaemonInstanceId is required", identity);
  }

  void requireUser(UUID userId, DaemonConnectionIdentity identity, UUID viewId) {
    UUID boundUser = boundUser(identity, viewId);
    if (boundUser == null || !boundUser.equals(userId)) {
      throw notFound();
    }
  }

  void requireKnownUserIfPresent(UUID userId, DaemonConnectionIdentity identity, UUID viewId) {
    UUID boundUser = boundUser(identity, viewId);
    if (boundUser != null && !boundUser.equals(userId)) {
      throw notFound();
    }
  }

  void bindUser(UUID userId, DaemonConnectionIdentity identity, UUID viewId) {
    Objects.requireNonNull(userId, "userId");
    UUID previous = userBindings.putIfAbsent(new UserBindingKey(identity, viewId), userId);
    if (previous != null && !previous.equals(userId)) {
      throw notFound();
    }
  }

  void recoverUserIfUnbound(UUID userId, DaemonConnectionIdentity identity, UUID viewId) {
    Objects.requireNonNull(userId, "userId");
    userBindings.putIfAbsent(new UserBindingKey(identity, viewId), userId);
  }

  void beginCreate(UUID userId, DaemonConnectionIdentity identity, UUID viewId) {
    UserBindingKey key = new UserBindingKey(identity, viewId);
    inFlightCreates.merge(key, 1, Integer::sum);
    try {
      bindUser(userId, identity, viewId);
    } catch (RuntimeException error) {
      decrementInFlight(key);
      throw error;
    }
  }

  void endCreate(DaemonConnectionIdentity identity, UUID viewId, boolean accepted) {
    UserBindingKey key = new UserBindingKey(identity, viewId);
    decrementInFlight(key);
    if (!accepted
        && !inFlightCreates.containsKey(key)
        && snapshots.cachedView(identity, viewId).isEmpty()) {
      userBindings.remove(key);
    }
  }

  void evictView(DaemonConnectionIdentity identity, UUID viewId) {
    UserBindingKey key = new UserBindingKey(identity, viewId);
    if (!inFlightCreates.containsKey(key)) {
      userBindings.remove(key);
    }
  }

  /**
   * 核验已有视图的用户归属：本节点已有绑定时直接按绑定判定；切主或节点重启导致本地尚未记录时，优先向视图登记的事件节点核实物理连接的认证用户， 事件连接已下线时仅允许持有同一 {@code
   * browserSessionId} 的恢复方继续校验。
   */
  void verifyOrRecoverViewUser(
      UUID userId,
      DaemonConnectionIdentity identity,
      IdeViewSnapshotStore.View view,
      UUID browserSessionId) {
    UUID boundUser = boundUser(identity, view.viewId());
    if (boundUser != null) {
      if (!boundUser.equals(userId)) {
        throw notFound();
      }
      return;
    }
    Optional<UUID> liveOwner = authenticatedOwner(view);
    if (liveOwner.isPresent()) {
      recoverUserIfUnbound(liveOwner.get(), identity, view.viewId());
      if (!liveOwner.get().equals(userId)) {
        throw notFound();
      }
      return;
    }
    if (!view.browserSessionId().equals(browserSessionId)) {
      throw notFound();
    }
  }

  private Optional<UUID> authenticatedOwner(IdeViewSnapshotStore.View view) {
    try {
      return browserUse
          .authenticatedBoundProofs(
              view.eventNodeId(), view.connectionId(), view.browserSessionId())
          .map(IdeBrowserUseGateway.Proofs::userId);
    } catch (RuntimeException ignored) {
      return Optional.empty();
    }
  }

  UUID boundUser(DaemonConnectionIdentity identity, UUID viewId) {
    return userBindings.get(new UserBindingKey(identity, viewId));
  }

  int trackedUserBindingCount() {
    return userBindings.size();
  }

  private void retainSnapshot(
      DaemonConnectionIdentity identity, IdeViewSnapshotStore.Snapshot snapshot) {
    evictOtherGenerations(identity);
    userBindings
        .keySet()
        .removeIf(
            key ->
                key.identity().equals(identity)
                    && snapshot.find(key.viewId()).isEmpty()
                    && !inFlightCreates.containsKey(key));
  }

  private void evictOtherGenerations(DaemonConnectionIdentity current) {
    EnvironmentId environmentId = current.environmentId();
    userBindings
        .keySet()
        .removeIf(
            key ->
                key.identity().environmentId().equals(environmentId)
                    && !key.identity().equals(current)
                    && !inFlightCreates.containsKey(key));
  }

  private void decrementInFlight(UserBindingKey key) {
    inFlightCreates.computeIfPresent(key, (ignored, count) -> count > 1 ? count - 1 : null);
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

  /** 一条已确认的 owner 绑定：READY 实例与权威快照中的视图。 */
  record Binding(DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {}
}
