package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.thread.ThreadState;

import java.util.Objects;

/** Durable acceptance of an independent compaction; only a summary plan has a child thread. */
public record CompactThreadResult(
    ThreadState thread, Long controlId, Long compactionStartEntryId, Long childThreadId) {

  public CompactThreadResult {
    if (controlId != null && controlId <= 0) {
      throw new IllegalArgumentException("controlId must be positive");
    }
    if (compactionStartEntryId != null && compactionStartEntryId <= 0) {
      throw new IllegalArgumentException("compactionStartEntryId must be positive");
    }
    if (childThreadId != null && childThreadId <= 0) {
      throw new IllegalArgumentException("childThreadId must be positive");
    }
    thread = Objects.requireNonNull(thread, "thread");
    controlId = Objects.requireNonNull(controlId, "controlId");
    compactionStartEntryId =
        Objects.requireNonNull(compactionStartEntryId, "compactionStartEntryId");
  }
}
