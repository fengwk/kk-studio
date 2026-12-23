package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

/** 同一事务内的状态与执行身份投影。 */
final class ThreadStatusReader {
  private final DriverRegistry drivers;

  ThreadStatusReader(DriverRegistry drivers) {
    this.drivers = drivers;
  }

  record Current(EntryCurrentState entryState, ExecutionActivity activity) {}

  Current read(HarnessStore.Transaction tx, ThreadState thread) {
    return new Current(
        tx.entries().loadCurrent(thread.headEntryId()),
        ExecutionActivity.read(tx, thread, drivers));
  }
}
