package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;

import java.util.Objects;

/**
 * 父 Thread 一次压缩协调的终点（非 Turn 边界）：关闭由 {@code compactionStartEntryId} 引用的 COMPACTION_START。
 *
 * <p>{@code continueModel} 只表达自动摘要压缩后的模型续作意图（后续由真实 CONTINUATION Turn 承载），不携带 closeRequestId。
 */
public record CompactionEndPayload(
    Long compactionStartEntryId,
    TurnEndOutcome outcome,
    boolean continueModel,
    TurnEndReason reason)
    implements EntryPayload {

  public CompactionEndPayload {
    if (compactionStartEntryId != null && compactionStartEntryId <= 0) {
      throw new IllegalArgumentException("compactionStartEntryId must be positive");
    }
    Objects.requireNonNull(compactionStartEntryId, "compactionStartEntryId");
    outcome = Objects.requireNonNull(outcome, "outcome");
    switch (outcome) {
      case COMPLETED -> {
        if (reason != null) {
          throw new IllegalArgumentException("completed compactions must not carry reason");
        }
      }
      case FAILED -> {
        if (continueModel) {
          throw new IllegalArgumentException("failed compactions must not continue model");
        }
        if (reason != TurnEndReason.TURN_FAILED
            && reason != TurnEndReason.OUTPUT_TRUNCATED
            && reason != TurnEndReason.CONTENT_FILTERED) {
          throw new IllegalArgumentException("failed compactions require a failure reason");
        }
      }
      case STOPPED -> {
        if (continueModel) {
          throw new IllegalArgumentException("stopped compactions must not continue model");
        }
        if (reason != TurnEndReason.USER_STOP && reason != TurnEndReason.ACCESS_REVOKED) {
          throw new IllegalArgumentException(
              "stopped compactions require reason USER_STOP or ACCESS_REVOKED");
        }
      }
      case CANCELLED -> {
        if (continueModel) {
          throw new IllegalArgumentException("cancelled compactions must not continue model");
        }
        if (reason != TurnEndReason.HISTORY_CUT && reason != TurnEndReason.CANCELLED) {
          throw new IllegalArgumentException(
              "cancelled compactions require reason HISTORY_CUT or CANCELLED");
        }
      }
    }
  }

  @Override
  public EntryType type() {
    return EntryType.COMPACTION_END;
  }
}
