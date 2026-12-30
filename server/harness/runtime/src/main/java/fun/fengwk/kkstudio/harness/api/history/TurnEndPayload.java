package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;

import java.util.Objects;

/**
 * 一次 Model response turn 结束的 immutable durable 边界。
 *
 * <p>精确规则：COMPLETED 的 continueModel 可 true/false，reason 必须为 null；FAILED 必须
 * continueModel=false、reason=TURN_FAILED / OUTPUT_TRUNCATED / CONTENT_FILTERED；STOPPED 必须
 * reason=USER_STOP 或 ACCESS_REVOKED、continueModel=false；CANCELLED 必须 reason=HISTORY_CUT 或
 * CANCELLED、continueModel=false。
 *
 * <p>Stop 幂等身份只由 {@code harness_thread_stop_receipt} 的 {@code (threadId, stopRequestId)}
 * 回执表达，TURN_END 不重复携带。
 */
public record TurnEndPayload(
    Long turnStartEntryId, TurnEndOutcome outcome, boolean continueModel, TurnEndReason reason)
    implements EntryPayload {

  public TurnEndPayload {
    if (turnStartEntryId != null && turnStartEntryId <= 0) {
      throw new IllegalArgumentException("turnStartEntryId must be positive");
    }
    Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    outcome = Objects.requireNonNull(outcome, "outcome");
    switch (outcome) {
      case COMPLETED -> {
        if (reason != null) {
          throw new IllegalArgumentException("completed turns must not carry reason");
        }
      }
      case FAILED -> {
        if (reason != TurnEndReason.TURN_FAILED
            && reason != TurnEndReason.OUTPUT_TRUNCATED
            && reason != TurnEndReason.CONTENT_FILTERED) {
          throw new IllegalArgumentException("failed turns require a model-failure reason");
        }
        if (continueModel) {
          throw new IllegalArgumentException("continueModel must be false for failed turns");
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
