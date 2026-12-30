package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

/** Resolves the execution root's Session for a Thread from persisted Thread state. */
public final class ExecutionRootSession {

  private ExecutionRootSession() {}

  /** A root Thread uses its own Session; a child requires its persisted execution-root Thread. */
  public static Long resolve(HarnessStore.Transaction tx, ThreadState thread) {
    Long rootThreadId = thread.rootThreadId();
    if (rootThreadId.equals(thread.id())) {
      return thread.sessionId();
    }
    return tx.threads()
        .find(rootThreadId)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "thread " + thread.id() + " lost its execution root " + rootThreadId))
        .sessionId();
  }
}
