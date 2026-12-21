package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Environment 路由租约窄端口。
 *
 * <p>实现负责持久化围栏语义（{@code environment_id, cluster_node_id, lease_token}），核心只按返回值推进会话状态；实现可以抛出运行时异常表达
 * 基础设施不可用，核心会 fail-closed 处理。
 */
public interface DaemonLeaseStore {

  /** Read the route generation to fence a candidate Noise connection. */
  Optional<UUID> routeGeneration(EnvironmentId environmentId);

  /** Verify REGISTER and install a new generation; a null expectation means there was no row. */
  LeaseBindResult tryAcquire(
      EnvironmentId environmentId,
      String registrationToken,
      UUID daemonInstanceId,
      byte[] daemonPublicKey,
      UUID expectedGeneration,
      Duration leaseDuration);

  /** 将环境标记为 READY 并写入宿主 metadata；围栏失效返回 false。 */
  boolean markReady(
      EnvironmentId environmentId,
      UUID leaseToken,
      DaemonReadyMetadata readyMetadata,
      Duration leaseDuration);

  /** 续约路由租约；围栏失效返回 false。 */
  boolean heartbeat(EnvironmentId environmentId, UUID leaseToken, Duration leaseDuration);

  /** 运行状态实际变化后发布失效提示；READY 租约围栏失效返回 false。 */
  boolean runtimeStatusChanged(EnvironmentId environmentId, UUID leaseToken);

  /** Persist the complete negotiated capability set while the READY lease fence is current. */
  boolean updateNegotiatedCapabilities(
      EnvironmentId environmentId, UUID leaseToken, Set<String> enabledCapabilities);

  /** Clear the capability selection when its control channel closes, restoring unknown state. */
  boolean clearNegotiatedCapabilities(EnvironmentId environmentId, UUID leaseToken);

  /** Persist owner-visible capability configuration failures while the READY lease is current. */
  boolean updateCapabilityConfigurationProblems(
      EnvironmentId environmentId,
      UUID leaseToken,
      List<DaemonCapabilityConfigurationStatus> capabilityStatuses);

  /** 连接断开时回退为 CONNECTING 并保留重连宽限租约。 */
  boolean disconnect(EnvironmentId environmentId, UUID leaseToken, Duration graceDuration);

  /** 持有者主动放弃路由租约，围栏校验通过后清除持有者与租约，使任何节点都可立即抢占；围栏失效返回 false。 */
  boolean release(EnvironmentId environmentId, UUID leaseToken);

  /** 判定当前节点是否持有该 {@code leaseToken} 的有效 READY 租约（本地 INVOKE 准入围栏）。 */
  boolean holdsReadyLease(EnvironmentId environmentId, UUID leaseToken);

  /** 判定当前节点是否仍持有该活跃连接代币（同节点重复准入保护）。 */
  boolean hasActiveLeaseToken(EnvironmentId environmentId, UUID leaseToken);
}
