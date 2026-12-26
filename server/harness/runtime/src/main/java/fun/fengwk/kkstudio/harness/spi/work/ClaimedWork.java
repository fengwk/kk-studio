package fun.fengwk.kkstudio.harness.spi.work;

import fun.fengwk.kkstudio.common.work.WorkState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 已 claim Work 行的不可变快照：target、leaseToken 与 claimedWakeVersion 随 claim 回传给 {@link
 * fun.fengwk.kkstudio.harness.spi.store.WorkStore#complete(ClaimedWork)} / {@link
 * fun.fengwk.kkstudio.harness.spi.store.WorkStore#reschedule(ClaimedWork, java.time.Duration)}
 * 等操作以核对归属，并携带 lease horizon 与可选环境亲和性（{@code requiredEnvironmentId} 仅允许声明环境亲和性的类型非空）。
 */
public record ClaimedWork(
    WorkTarget target,
    long claimedWakeVersion,
    UUID leaseToken,
    Instant leaseUntil,
    EnvironmentId requiredEnvironmentId) {

  public ClaimedWork {
    target = Objects.requireNonNull(target, "target");
    if (claimedWakeVersion <= 0) {
      throw new IllegalArgumentException("claimedWakeVersion must be positive");
    }
    leaseToken = WorkState.requireLeaseToken(leaseToken);
    leaseUntil = Objects.requireNonNull(leaseUntil, "leaseUntil");
    if (requiredEnvironmentId != null && !target.type().environmentAffinity()) {
      throw new IllegalArgumentException(
          "requiredEnvironmentId must be null for target type " + target.type());
    }
  }

  /** 4 参数便捷构造：不指定环境亲和性（{@code requiredEnvironmentId} 为 null）。 */
  public ClaimedWork(
      WorkTarget target, long claimedWakeVersion, UUID leaseToken, Instant leaseUntil) {
    this(target, claimedWakeVersion, leaseToken, leaseUntil, null);
  }
}
