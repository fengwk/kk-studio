package fun.fengwk.kkstudio.ide.view;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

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

  IdeBindings(
      IdeCommandTransport transport, IdeBrowserUseAccess browserUse, IdeSnapshots snapshots) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.browserUse = Objects.requireNonNull(browserUse, "browserUse");
    this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
    this.snapshots.onSnapshot(this::retainSnapshot);
  }

  /** 本节点当前 READY 的 Daemon 进程身份；没有就绪连接时命令未发送。 */
  synchronized DaemonConnectionIdentity requireReady(EnvironmentId environmentId) {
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

  synchronized void bindUser(
      UUID userId, DaemonConnectionIdentity identity, UUID viewId, long epoch) {
    bindUser(userId, identity, viewId, epoch, null, false);
  }

  synchronized void bindUser(
      UUID userId,
      DaemonConnectionIdentity identity,
      UUID viewId,
      long epoch,
      @Nullable UUID chatSpaceId,
      boolean scopeKnown) {
    Objects.requireNonNull(userId, "userId");
    UserBindingKey key = new UserBindingKey(identity, viewId);
    UserBinding previous = userBindings.get(key);
    if (previous != null && !previous.userId().equals(userId)) {
      throw notFound();
    }
    if (previous != null && previous.epoch() == epoch) {
      if (previous.scopeKnown()
          && scopeKnown
          && !Objects.equals(previous.chatSpaceId(), chatSpaceId)) {
        throw notFound();
      }
      if (!previous.scopeKnown() && scopeKnown) {
        userBindings.put(key, new UserBinding(userId, epoch, chatSpaceId, true));
      }
      return;
    }
    if (previous == null || epoch > previous.epoch()) {
      userBindings.put(key, new UserBinding(userId, epoch, chatSpaceId, scopeKnown));
    }
  }

  synchronized void recoverUserIfUnbound(
      UUID userId, DaemonConnectionIdentity identity, UUID viewId, long epoch) {
    UUID known = boundUser(identity, viewId);
    if ((known == null || known.equals(userId))
        && transport
            .connectionIdentity(identity.environmentId())
            .filter(identity::equals)
            .isPresent()
        && snapshots
            .cachedView(identity, viewId)
            .filter(view -> view.bindingEpoch() == epoch)
            .isPresent()) {
      bindUser(userId, identity, viewId, epoch);
    }
  }

  /** 只在权威快照已确认此次开窗的绑定后建立归属，不预先认领同名 view。 */
  synchronized void confirmOpenUser(
      UUID userId,
      DaemonConnectionIdentity identity,
      IdeViewSnapshotStore.View view,
      UUID chatSpaceId) {
    requireCurrentOpenView(identity, view);
    bindUser(userId, identity, view.viewId(), view.bindingEpoch(), chatSpaceId, true);
  }

  void requireCurrentOpenView(DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {
    snapshots.requireCurrentGeneration(identity);
    if (snapshots
        .cachedView(identity, view.viewId())
        .filter(
            current -> IdeSnapshots.sameBinding(current, view) && current.state() == view.state())
        .isEmpty()) {
      throw IdeProtocol.staleBinding("IDE binding changed before publishing the open result");
    }
  }

  synchronized void evictGoneView(
      DaemonConnectionIdentity identity, IdeViewSnapshotStore.View expected) {
    UserBindingKey key = new UserBindingKey(identity, expected.viewId());
    if (snapshots
        .cachedView(identity, expected.viewId())
        .map(current -> IdeSnapshots.sameBinding(current, expected))
        .orElse(true)) {
      userBindings.remove(key);
    }
  }

  /** 本地无归属时，只能从视图登记的原物理连接恢复认证用户。 */
  void verifyOrRecoverViewUser(
      UUID userId, DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {
    UUID boundUser = boundUser(identity, view.viewId());
    if (boundUser != null) {
      if (!boundUser.equals(userId)) {
        throw notFound();
      }
      return;
    }
    UUID liveOwner =
        browserUse
            .authenticatedBoundProofs(
                view.eventNodeId(), view.connectionId(), view.browserSessionId())
            .map(IdeBrowserUseAccess.Proofs::userId)
            .orElseThrow(IdeBindings::notFound);
    synchronized (this) {
      snapshots.requireCurrentGeneration(identity);
      if (snapshots
          .cachedView(identity, view.viewId())
          .filter(current -> IdeSnapshots.sameBinding(current, view))
          .isEmpty()) {
        throw IdeProtocol.staleBinding("IDE view binding changed during user verification");
      }
      // 查询期间开窗或其他核验可能已确认归属；不得覆盖。
      bindUser(liveOwner, identity, view.viewId(), view.bindingEpoch());
      requireUser(userId, identity, view.viewId());
    }
  }

  synchronized UUID boundUser(DaemonConnectionIdentity identity, UUID viewId) {
    UserBinding binding = userBindings.get(new UserBindingKey(identity, viewId));
    return binding == null ? null : binding.userId();
  }

  synchronized UUID boundUser(DaemonConnectionIdentity identity, UUID viewId, long epoch) {
    UserBinding binding = userBindings.get(new UserBindingKey(identity, viewId));
    return binding == null || binding.epoch() != epoch ? null : binding.userId();
  }

  synchronized @Nullable AuthorizationScope authorizationScope(
      DaemonConnectionIdentity identity, UUID viewId, long epoch) {
    UserBinding binding = userBindings.get(new UserBindingKey(identity, viewId));
    if (binding == null || binding.epoch() != epoch || !binding.scopeKnown()) {
      return null;
    }
    return new AuthorizationScope(binding.chatSpaceId());
  }

  synchronized void requireSameScope(
      UUID userId,
      DaemonConnectionIdentity identity,
      UUID viewId,
      long epoch,
      @Nullable UUID chatSpaceId) {
    UserBinding binding = userBindings.get(new UserBindingKey(identity, viewId));
    if (binding == null || !binding.userId().equals(userId) || binding.epoch() != epoch) {
      if (chatSpaceId != null) {
        throw IdeProtocol.staleBinding("IDE view authorization scope is unknown or has changed");
      }
      return;
    }
    if (binding.scopeKnown()) {
      if (!Objects.equals(binding.chatSpaceId(), chatSpaceId)) {
        throw IdeProtocol.staleBinding("IDE view authorization scope is unknown or has changed");
      }
      return;
    }
    if (chatSpaceId != null) {
      throw IdeProtocol.staleBinding("IDE view authorization scope is unknown or has changed");
    }
    userBindings.put(
        new UserBindingKey(identity, viewId), new UserBinding(userId, epoch, null, true));
  }

  synchronized int trackedUserBindingCount() {
    return userBindings.size();
  }

  private synchronized void retainSnapshot(EnvironmentId environmentId) {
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

  private record UserBinding(
      UUID userId, long epoch, @Nullable UUID chatSpaceId, boolean scopeKnown) {}

  record AuthorizationScope(@Nullable UUID chatSpaceId) {}

  /** 一条已确认的 owner 绑定：READY 实例与权威快照中的视图。 */
  record Binding(DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {}
}
