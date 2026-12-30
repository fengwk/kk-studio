package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContextProbe;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

/** 同一事务内的状态与执行身份投影。 */
final class ThreadStatusReader {
  private final DriverRegistry drivers;

  ThreadStatusReader(DriverRegistry drivers) {
    this.drivers = drivers;
  }

  record Current(EntryCurrentState entryState, ExecutionActivity activity) {}

  Current read(HarnessStore.Transaction tx, ThreadState thread) {
    var state = tx.entries().loadCurrent(thread.headEntryId());
    var queued = tx.commands().listQueued(thread.id());
    var context = new ThreadContextProbe(drivers).probe(tx, thread, state);
    return new Current(state, ExecutionActivity.read(tx, thread, drivers, state, queued, context));
  }
}
