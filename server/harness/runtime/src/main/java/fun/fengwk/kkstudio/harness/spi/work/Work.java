package fun.fengwk.kkstudio.harness.spi.work;

import fun.fengwk.kkstudio.common.work.WorkState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次 Work mailbox target 的持久化当前调度状态。
 *
 * <p>调度跃迁由 {@link WorkState} 实现；本类型保留 Harness typed target 与环境边界。环境亲和性仅允许在 targetType 声明 {@link
 * WorkTargetType#environmentAffinity()} 时非空。
 */
public record Work(
    WorkTarget target,
    Instant availableAt,
    long wakeVersion,
    UUID leaseToken,
    Instant leaseUntil,
    EnvironmentId requiredEnvironmentId) {

  public Work {
    target = Objects.requireNonNull(target, "target");
    if (requiredEnvironmentId != null && !target.type().environmentAffinity()) {
      throw new IllegalArgumentException(
          "requiredEnvironmentId must be null for target type " + target.type());
    }
    new WorkState(
        availableAt,
        wakeVersion,
        leaseToken,
        leaseUntil,
        requiredEnvironmentId == null ? null : requiredEnvironmentId.value());
  }

  /** 把公共调度状态映射为 Harness typed Work；target 与环境由调用方提供。 */
  public static Work from(WorkTarget target, WorkState state) {
    Objects.requireNonNull(state, "state");
    return new Work(
        target,
        state.availableAt(),
        state.wakeVersion(),
        state.leaseToken(),
        state.leaseUntil(),
        state.requiredEnvironmentId() == null
            ? null
            : EnvironmentId.of(state.requiredEnvironmentId()));
  }
}
