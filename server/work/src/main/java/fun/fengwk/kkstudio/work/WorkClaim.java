package fun.fengwk.kkstudio.work;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.work.WorkState;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 一次成功 claim 的围栏凭据：后续续租、完成与重排都必须原样回传。 */
public record WorkClaim(
    Long targetId, long claimedWakeVersion, UUID leaseToken, Instant leaseUntil, Long routeKey) {

  public WorkClaim {
    if (routeKey != null) {
      DecimalLongs.requirePositive(routeKey, "routeKey");
    }
    targetId = DecimalLongs.requirePositive(targetId, "targetId");
    if (claimedWakeVersion <= 0) {
      throw new IllegalArgumentException("claimedWakeVersion must be positive");
    }
    leaseToken = WorkState.requireLeaseToken(leaseToken);
    leaseUntil = Objects.requireNonNull(leaseUntil, "leaseUntil");
  }

  /** 无路由键的 claim。 */
  public WorkClaim(Long targetId, long claimedWakeVersion, UUID leaseToken, Instant leaseUntil) {
    this(targetId, claimedWakeVersion, leaseToken, leaseUntil, null);
  }
}
