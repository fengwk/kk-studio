package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Shared work target and JDBC helpers for workspace checkpoint capture. */
public final class WorkspaceCheckpoints {
  public static final String STORAGE_DRIVER_ID = "workspace-checkpoint";

  /** Environment-affine scheduling for turn-end snapshots; ranks after THREAD and TOOL work. */
  public static final WorkTargetType WORK_TYPE = WorkTargetType.driver("WS_CHECKPOINT", true, 40);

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

  static DurableWorkStore workStore(PostgresqlHarnessTransaction tx, String targetType) {
    return new DurableWorkStore(targetType, new PostgresqlDurableWorkJdbc(tx), tx::notifyChannel);
  }
}
