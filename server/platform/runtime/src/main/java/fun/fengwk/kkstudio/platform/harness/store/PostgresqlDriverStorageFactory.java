package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** Registers a Driver's transaction-bound private view and the Work target types it owns. */
public record PostgresqlDriverStorageFactory(
    String driverId,
    Set<WorkTargetType> workTypes,
    Function<PostgresqlHarnessTransaction, ? extends PostgresqlDriverWorkStorage> open) {
  public PostgresqlDriverStorageFactory {
    if (driverId == null || !driverId.matches("[a-z][a-z0-9-]{0,31}")) {
      throw new IllegalArgumentException("Invalid Driver ID: " + driverId);
    }
    workTypes = Set.copyOf(workTypes);
    if (workTypes.contains(WorkTargetType.THREAD) || workTypes.contains(WorkTargetType.TOOL)) {
      throw new IllegalArgumentException("Driver cannot own core Work types");
    }
    Objects.requireNonNull(open, "open");
  }
}
