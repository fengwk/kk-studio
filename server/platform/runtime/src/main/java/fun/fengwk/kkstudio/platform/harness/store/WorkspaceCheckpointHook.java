package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.api.history.Entry;

/** Runs inside the PostgreSQL transaction that appended an Entry; must not perform external I/O. */
public interface WorkspaceCheckpointHook {
  void afterEntryInserted(PostgresqlHarnessTransaction tx, Entry entry);

  /** Runs after the callback succeeds and before the store transaction commits. */
  default void beforeCommit(PostgresqlHarnessTransaction tx) {}
}
