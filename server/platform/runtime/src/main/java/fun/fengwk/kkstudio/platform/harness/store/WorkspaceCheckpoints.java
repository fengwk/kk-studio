package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Shared work target and JDBC helpers for workspace checkpoint capture. */
public final class WorkspaceCheckpoints {
  public static final String STORAGE_DRIVER_ID = "workspace-checkpoint";

  static final String PENDING_PREDICATE = "commit_id is null and unavailable_reason is null";

  /**
   * Non-affine scheduling so any node can settle a capture (HostWorkspace routes cross-node and
   * offline hosts settle explicitly). Rank is placed after all existing Work types so requests
   * deferred to transaction end always follow business Work locks in lock-rank order.
   */
  public static final WorkTargetType WORK_TYPE =
      WorkTargetType.driver("WS_CHECKPOINT", false, 1000);

  private WorkspaceCheckpoints() {}

  public static PostgresqlDriverStorageFactory storageFactory() {
    return new PostgresqlDriverStorageFactory(
        STORAGE_DRIVER_ID,
        Set.of(WORK_TYPE),
        tx ->
            new PostgresqlDriverWorkStorage() {
              @Override
              public Optional<UUID> workOwner(UUID targetId) {
                return tx.queryOne(
                    "select thread_id from workspace_checkpoint where turn_end_entry_id = ?",
                    (rs, row) -> rs.getObject(1, UUID.class),
                    targetId);
              }

              @Override
              public boolean workTargetExists(UUID targetId) {
                return tx.queryOne(
                        "select exists (select 1 from workspace_checkpoint where turn_end_entry_id = ?)",
                        (rs, row) -> rs.getBoolean(1),
                        targetId)
                    .orElse(false);
              }
            });
  }

  static boolean isPendingThread(PostgresqlHarnessTransaction tx, UUID threadId) {
    return Boolean.TRUE.equals(
        tx.queryForObject(
            "select exists (select 1 from workspace_checkpoint where thread_id = ? and "
                + PENDING_PREDICATE
                + ")",
            Boolean.class,
            threadId));
  }

  static boolean isPendingEntry(PostgresqlHarnessTransaction tx, UUID turnEndEntryId) {
    return Boolean.TRUE.equals(
        tx.queryForObject(
            "select exists (select 1 from workspace_checkpoint where turn_end_entry_id = ? and "
                + PENDING_PREDICATE
                + ")",
            Boolean.class,
            turnEndEntryId));
  }
}
