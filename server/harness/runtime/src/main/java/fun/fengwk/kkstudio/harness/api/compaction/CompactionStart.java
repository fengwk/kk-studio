package fun.fengwk.kkstudio.harness.api.compaction;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;

import java.util.Objects;
import java.util.UUID;

/** Frozen metadata for a COMPACTION owner turn. */
public record CompactionStart(
    CompactionMode mode,
    CompactionTrigger trigger,
    ExecutionSelection execution,
    Long outputBudget,
    UUID cutEntryId,
    UUID childThreadId,
    UUID joinInvocationId) {

  /** Summary-shaped constructor retained for callers that construct the complete summary value. */
  public CompactionStart(
      CompactionTrigger trigger,
      ExecutionSelection execution,
      Long outputBudget,
      UUID cutEntryId,
      UUID childThreadId,
      UUID joinInvocationId) {
    this(
        CompactionMode.SUMMARY,
        trigger,
        execution,
        outputBudget,
        cutEntryId,
        childThreadId,
        joinInvocationId);
  }

  public static CompactionStart pending(CompactionTrigger trigger, UUID cutEntryId) {
    return new CompactionStart(CompactionMode.SUMMARY, trigger, null, null, cutEntryId, null, null);
  }

  /** A requested native compaction has no summary cut, child, or output budget. */
  public static CompactionStart nativeRequest() {
    return new CompactionStart(
        CompactionMode.NATIVE, CompactionTrigger.USER_REQUEST, null, null, null, null, null);
  }

  public CompactionStart {
    mode = Objects.requireNonNull(mode, "mode");
    trigger = Objects.requireNonNull(trigger, "trigger");
    if (mode == CompactionMode.NATIVE) {
      if (trigger != CompactionTrigger.USER_REQUEST
          || execution != null
          || outputBudget != null
          || cutEntryId != null
          || childThreadId != null
          || joinInvocationId != null) {
        throw new IllegalArgumentException(
            "native compaction requires USER_REQUEST and must not include summary run metadata");
      }
    } else {
      Objects.requireNonNull(cutEntryId, "cutEntryId");
      boolean allRunGroupNull =
          execution == null
              && outputBudget == null
              && childThreadId == null
              && joinInvocationId == null;
      boolean allRunGroupNonNull =
          execution != null
              && outputBudget != null
              && childThreadId != null
              && joinInvocationId != null;
      if (!allRunGroupNull && !allRunGroupNonNull) {
        throw new IllegalArgumentException(
            "execution, outputBudget, childThreadId, and joinInvocationId must either all be null "
                + "or all be non-null");
      }
      if (allRunGroupNonNull && outputBudget <= 0L) {
        throw new IllegalArgumentException("outputBudget must be positive");
      }
    }
  }
}
