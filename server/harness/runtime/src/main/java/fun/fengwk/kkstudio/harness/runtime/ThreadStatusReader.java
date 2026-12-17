package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContextProbe;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;

/** Unlocked runtime facts shared by the execution tree and thread-status read models. */
final class ThreadStatusReader {
  private final ThreadContextProbe probe;

  ThreadStatusReader(DriverRegistry driverRegistry) {
    this.probe = new ThreadContextProbe(driverRegistry);
  }

  record Current(
      EntryCurrentState entryState,
      List<ThreadCommand> queued,
      ThreadRuntimeStatus runtimeStatus) {}

  Current read(HarnessStore.Transaction tx, ThreadState thread) {
    var queued = tx.commands().listQueued(thread.id());
    var entryState = tx.entries().loadCurrent(thread.headEntryId());
    var context = probe.probe(tx, thread, entryState);
    var status =
        ThreadSnapshot.evaluateRuntimeStatus(
            thread.executionControl(),
            ThreadContext.liveStateOf(context),
            entryState,
            thread.id(),
            queued,
            ThreadInputDemand.hasUnconsumedNotification(tx, thread),
            tx.joins().countIncompleteChildren(thread.id()),
            tx.joins().hasIncompleteOwnerChild(thread.id()),
            !tx.exits().loadUnconfirmed(thread.id()).isEmpty());
    return new Current(entryState, queued, status);
  }
}
