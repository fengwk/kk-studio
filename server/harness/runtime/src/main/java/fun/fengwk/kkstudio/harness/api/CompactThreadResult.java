package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.thread.ThreadState;

import java.util.Objects;
import java.util.UUID;

/** Durable acceptance of an independent compaction; only a summary plan has a child thread. */
public record CompactThreadResult(
    ThreadState thread, UUID controlId, UUID compactionStartEntryId, UUID childThreadId) {

  public CompactThreadResult {
    thread = Objects.requireNonNull(thread, "thread");
    controlId = Objects.requireNonNull(controlId, "controlId");
    compactionStartEntryId =
        Objects.requireNonNull(compactionStartEntryId, "compactionStartEntryId");
  }
}
