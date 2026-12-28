package fun.fengwk.kkstudio.harness.runtime.thread;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.thread.ThreadLiveState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.driver.TurnDrivers;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 同一事务内读取的执行活动。IDLE 或 STOPPED 不携带身份；没有执行身份的内部线程（如维护压缩分支）也允许身份为空。 jobs 当前仅包含 Driver 的任务，尚不投影子 Join。
 */
public record ExecutionActivity(
    ThreadRuntimeStatus status, TurnIdentity identity, List<JobView> jobs) {
  public ExecutionActivity {
    Objects.requireNonNull(status, "status");
    jobs = List.copyOf(jobs);
  }

  public boolean converged() {
    return status == ThreadRuntimeStatus.IDLE;
  }

  /** 判定所需的全部事实；只在同一事务内有效。 */
  public record Facts(
      boolean stopped,
      boolean activeStep,
      boolean continuationDue,
      boolean ownerCompaction,
      boolean inputDemand,
      int liveChildJobs,
      boolean driverWaiting,
      boolean unconfirmedExit) {}

  public static ThreadRuntimeStatus evaluate(Facts f) {
    if (f.activeStep()) {
      return ThreadRuntimeStatus.RUNNING;
    }
    boolean pending = f.continuationDue() || f.ownerCompaction() || f.inputDemand();
    boolean liveJobs = f.liveChildJobs() > 0 || f.driverWaiting();
    if (f.stopped()) {
      if (liveJobs || f.unconfirmedExit()) {
        return ThreadRuntimeStatus.EXIT_PENDING;
      }
      return f.ownerCompaction() ? ThreadRuntimeStatus.RUNNING : ThreadRuntimeStatus.IDLE;
    }
    if (liveJobs) {
      return pending ? ThreadRuntimeStatus.RUNNING : ThreadRuntimeStatus.WAITING;
    }
    if (f.unconfirmedExit()) {
      return ThreadRuntimeStatus.EXIT_PENDING;
    }
    return pending ? ThreadRuntimeStatus.RUNNING : ThreadRuntimeStatus.IDLE;
  }

  /** 在同一事务内读取；不获取领域锁、不缓存，包含本事务刚写入的事实。 */
  public static ExecutionActivity read(
      HarnessStore.Transaction tx, ThreadState thread, DriverRegistry drivers) {
    EntryCurrentState state = tx.entries().loadCurrent(thread.headEntryId());
    var queued = tx.commands().listQueued(thread.id());
    var context = new ThreadContextProbe(drivers).probe(tx, thread, state);
    return read(tx, thread, drivers, state, queued, context);
  }

  /** 复用同一快照内已读取并分类的事实。 */
  public static ExecutionActivity read(
      HarnessStore.Transaction tx,
      ThreadState thread,
      DriverRegistry drivers,
      EntryCurrentState state,
      List<ThreadCommand> queued,
      ThreadContext context) {
    var driver = TurnDrivers.driver(state, thread.id(), drivers);
    var live = driver == null ? null : liveExecution(tx, thread, driver);
    ThreadLiveState flow = ThreadContext.liveStateOf(context);
    boolean active =
        switch (flow) {
          case DRIVER_ACTIVE, DRIVER_RESPONSE_PENDING, TOOL_ACTIVE, TOOL_TERMINAL_PENDING -> true;
          case IDLE_OR_HISTORICAL, CONTINUATION_DUE -> false;
        };
    boolean continuation = flow == ThreadLiveState.CONTINUATION_DUE;
    Entry open = state.openTurnStartEntry();
    Entry openCompaction = state.openCompactionStartEntry();
    boolean compaction =
        openCompaction != null
            && openCompaction.payload() instanceof CompactionStartPayload start
            && thread.id().equals(start.ownerThreadId());
    var shellJobs = tx.shellJobs().loadUnfinished(thread.id());
    boolean exits =
        tx.exits().loadUnconfirmed(thread.id()).stream()
            .anyMatch(
                fact ->
                    (fact.kind() != ExecutionExitKind.JOB
                            || shellJobs.stream()
                                .noneMatch(job -> job.id().equals(fact.executionId())))
                        && (live == null
                            || (!live.executionId().equals(fact.executionId())
                                && !live.executionId().equals(fact.parentExecutionId()))));
    // 自有步骤尚未关闭时，即便 Driver 已清理私有状态，Stop 仍需完成公共步骤收尾，不能报告 IDLE。
    var status =
        evaluate(
            new Facts(
                thread.executionControl().isStopped(),
                active
                    || compaction
                    || (open != null
                        && open.payload() instanceof TurnStartPayload start
                        && thread.id().equals(start.ownerThreadId()))
                    || (live != null && !live.waiting()),
                continuation,
                compaction || tx.joins().hasIncompleteOwnerChild(thread.id()),
                ThreadInputDemand.hasInputDemand(tx, thread, queued),
                tx.joins().countIncompleteChildren(thread.id()) + shellJobs.size(),
                live != null && live.waiting(),
                exits));
    TurnIdentity identity = null;
    if (!thread.executionControl().isStopped() && status != ThreadRuntimeStatus.IDLE) {
      identity = ownIdentity(open, thread.id());
      if (identity == null) {
        identity = ownIdentity(openCompaction, thread.id());
      }
      if (identity == null && continuation) {
        identity = ownIdentity(state.referencedTurnStartEntry(), thread.id());
      }
      if (identity == null
          && continuation
          && state.headIgnoringTrailingControlEntries().payload()
              instanceof CompactionEndPayload end) {
        identity =
            ownIdentity(tx.entries().find(end.compactionStartEntryId()).orElseThrow(), thread.id());
      }
      if (identity == null && live != null) {
        identity =
            ownIdentity(tx.entries().find(live.turnStartEntryId()).orElseThrow(), thread.id());
      }
      if (identity == null) {
        for (var command : queued) {
          if (command.payload() instanceof UserMessageCommandPayload message
              && message.identity() != null) {
            identity = message.identity();
            break;
          }
        }
      }
      if (identity == null) {
        identity = ownIdentity(state.referencedTurnStartEntry(), thread.id());
      }
    }
    return new ExecutionActivity(status, identity, live == null ? List.of() : live.jobs());
  }

  private static DriverExecution liveExecution(
      HarnessStore.Transaction tx, ThreadState thread, AgentDriver driver) {
    return driver.liveExecution(DriverCommits.storageOf(tx, driver.id()), thread).orElse(null);
  }

  private static TurnIdentity ownIdentity(Entry entry, UUID threadId) {
    return entry != null
            && entry.payload() instanceof HistoryStartPayload start
            && threadId.equals(start.ownerThreadId())
        ? start.identity()
        : null;
  }
}
