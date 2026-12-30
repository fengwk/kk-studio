package fun.fengwk.kkstudio.harness.api.compaction;

import java.util.Objects;

/** Durable metadata for a parent COMPACTION_START coordination span. */
public record CompactionStart(
    CompactionMode mode,
    CompactionTrigger trigger,
    Long cutEntryId,
    Long childThreadId,
    Long joinInvocationId) {

  public static CompactionStart pending(CompactionTrigger trigger, Long cutEntryId) {
    return new CompactionStart(CompactionMode.SUMMARY, trigger, cutEntryId, null, null);
  }

  /** A requested native compaction has no summary cut, child, or join. */
  public static CompactionStart nativeRequest() {
    return new CompactionStart(
        CompactionMode.NATIVE, CompactionTrigger.USER_REQUEST, null, null, null);
  }

  public CompactionStart {
    if (cutEntryId != null && cutEntryId <= 0) {
      throw new IllegalArgumentException("cutEntryId must be positive");
    }
    if (childThreadId != null && childThreadId <= 0) {
      throw new IllegalArgumentException("childThreadId must be positive");
    }
    if (joinInvocationId != null && joinInvocationId <= 0) {
      throw new IllegalArgumentException("joinInvocationId must be positive");
    }
    mode = Objects.requireNonNull(mode, "mode");
    trigger = Objects.requireNonNull(trigger, "trigger");
    if (mode == CompactionMode.NATIVE) {
      if (trigger != CompactionTrigger.USER_REQUEST
          || cutEntryId != null
          || childThreadId != null
          || joinInvocationId != null) {
        throw new IllegalArgumentException(
            "native compaction requires USER_REQUEST and must not include summary run metadata");
      }
    } else {
      Objects.requireNonNull(cutEntryId, "cutEntryId");
      boolean allRunGroupNull = childThreadId == null && joinInvocationId == null;
      boolean allRunGroupNonNull = childThreadId != null && joinInvocationId != null;
      if (!allRunGroupNull && !allRunGroupNonNull) {
        throw new IllegalArgumentException(
            "childThreadId and joinInvocationId must either both be null or both be non-null");
      }
    }
  }
}
