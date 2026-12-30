package fun.fengwk.kkstudio.harness.api.compaction;

import java.util.Objects;

/** A closed-history boundary and trigger for one compaction branch. */
public record CompactionPreparation(CompactionTrigger trigger, Long cutEntryId) {

  public CompactionPreparation {
    trigger = Objects.requireNonNull(trigger, "trigger");
    Objects.requireNonNull(cutEntryId, "cutEntryId");
  }

  /** The pending durable metadata written on the owner's COMPACTION_START Entry. */
  public CompactionStart pendingStart() {
    return CompactionStart.pending(trigger, cutEntryId);
  }
}
