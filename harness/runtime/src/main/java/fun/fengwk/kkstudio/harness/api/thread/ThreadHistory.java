package fun.fengwk.kkstudio.harness.api.thread;

import fun.fengwk.kkstudio.harness.api.history.EntryPath;

import java.util.Objects;

/** A thread's durable state and complete entry path, read without runtime projections. */
public record ThreadHistory(ThreadState thread, EntryPath path) {

  public ThreadHistory {
    thread = Objects.requireNonNull(thread, "thread");
    path = Objects.requireNonNull(path, "path");
    if (!thread.headEntryId().equals(path.head().id())) {
      throw new IllegalArgumentException("entry path must end at the thread head");
    }
  }
}
