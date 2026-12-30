package fun.fengwk.kkstudio.harness.api.interaction;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.Objects;

/**
 * 等待环境候选：按 {@code (真实执行根, 所需环境)} 聚合的一组待领取 TOOL 调用；环境是否在线由调用方判断。
 *
 * <p>它是与 {@link PendingInteraction} 并列的只读事实，不复制待办台账、不落地持久等待状态。条目身份是 {@code rootThreadId +
 * environmentId}；{@code representativeCreatedAt}/{@code representativeInvocationId}
 * 只是组内最早的排序/游标代表，调用方不得把它当作可操作的 interaction 主键或审批目标。
 *
 * <p>候选只描述调用已 READY、TOOL Work 已到期且无有效执行 lease，不判断环境是否在线。
 */
public record PendingEnvironmentWait(
    Long rootThreadId,
    EnvironmentId environmentId,
    Instant representativeCreatedAt,
    Long representativeInvocationId,
    int waitingCount) {

  public PendingEnvironmentWait {
    if (rootThreadId != null && rootThreadId <= 0) {
      throw new IllegalArgumentException("rootThreadId must be positive");
    }
    if (representativeInvocationId != null && representativeInvocationId <= 0) {
      throw new IllegalArgumentException("representativeInvocationId must be positive");
    }
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(representativeCreatedAt, "representativeCreatedAt");
    Objects.requireNonNull(representativeInvocationId, "representativeInvocationId");
    if (waitingCount <= 0) {
      throw new IllegalArgumentException("waitingCount must be positive");
    }
  }
}
