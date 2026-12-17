package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;

import java.util.Objects;
import java.util.UUID;

/**
 * 一次 Model response turn 结束的 immutable durable 边界。
 *
 * <p>精确规则：COMPLETED 的 continueModel 可 true/false，reason 与 closeRequestId 必须 null；FAILED 必须
 * continueModel=false、reason=TURN_FAILED / OUTPUT_TRUNCATED / CONTENT_FILTERED /
 * EXECUTION_FAILED、closeRequestId null； STOPPED 必须 reason=USER_STOP 或
 * ACCESS_REVOKED、continueModel=false、closeRequestId 非 null；CANCELLED 必须 reason=HISTORY_CUT 或
 * CANCELLED、continueModel=false，closeRequestId 可为 null。
 *
 * <p>STOPPED 的 {@code closeRequestId} 是 Stop 幂等键：用户 Stop 使用客户端提供的值，系统撤权 Stop 使用内部生成的值。作用域按被引用的
 * TURN_START {@code ownerThreadId} 界定（Runtime 做 Session 级查找），raw 值可在不同 Thread 上独立复用。
 */
public record TurnEndPayload(
    UUID turnStartEntryId,
    TurnEndOutcome outcome,
    boolean continueModel,
    TurnEndReason reason,
    UUID closeRequestId)
    implements EntryPayload {

  public TurnEndPayload {
    Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    outcome = Objects.requireNonNull(outcome, "outcome");
    switch (outcome) {
      case COMPLETED -> {
        if (reason != null || closeRequestId != null) {
          throw new IllegalArgumentException(
              "completed turns must not carry reason or closeRequestId");
        }
      }
      case FAILED -> {
        if (reason != TurnEndReason.TURN_FAILED
            && reason != TurnEndReason.OUTPUT_TRUNCATED
            && reason != TurnEndReason.CONTENT_FILTERED
            && reason != TurnEndReason.EXECUTION_FAILED) {
          throw new IllegalArgumentException(
              "failed turns require an execution-failure or model-failure reason");
        }
        if (continueModel) {
          throw new IllegalArgumentException("continueModel must be false for failed turns");
        }
        if (closeRequestId != null) {
          throw new IllegalArgumentException("failed turns must not carry closeRequestId");
        }
      }
      case STOPPED -> {
        if (reason != TurnEndReason.USER_STOP && reason != TurnEndReason.ACCESS_REVOKED) {
          throw new IllegalArgumentException(
              "stopped turns require reason USER_STOP or ACCESS_REVOKED");
        }
        if (continueModel) {
          throw new IllegalArgumentException("continueModel must be false for stopped turns");
        }
        Objects.requireNonNull(closeRequestId, "closeRequestId");
      }
      case CANCELLED -> {
        if (reason != TurnEndReason.HISTORY_CUT && reason != TurnEndReason.CANCELLED) {
          throw new IllegalArgumentException(
              "cancelled turns require reason HISTORY_CUT or CANCELLED");
        }
        if (continueModel) {
          throw new IllegalArgumentException("continueModel must be false for cancelled turns");
        }
      }
    }
  }

  @Override
  public EntryType type() {
    return EntryType.TURN_END;
  }
}
