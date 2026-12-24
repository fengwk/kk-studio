package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

/** PostgreSQL tests compare SQL selection with the exact runtime revocation entry point. */
public final class RevocationIdentityTestAccess {
  private RevocationIdentityTestAccess() {}

  public static TurnIdentity read(
      HarnessStore.Transaction tx, ThreadState thread, DriverRegistry drivers) {
    return TurnAdmission.currentForRevocation(tx, thread, drivers);
  }
}
