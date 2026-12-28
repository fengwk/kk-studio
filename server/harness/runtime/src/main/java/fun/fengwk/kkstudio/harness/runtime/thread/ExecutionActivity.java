package fun.fengwk.kkstudio.harness.runtime.thread;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.IdentityPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.thread.ThreadLiveState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.driver.TurnDrivers;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
    boolean exits = hasUnconfirmedExit(tx.exits().loadUnconfirmed(thread.id()), shellJobs, live);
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
      if (identity == null && continuation) {
        identity = ownIdentity(state.referencedCompactionStartEntry(), thread.id());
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
        identity = ownIdentity(state.headIgnoringTrailingControlEntries(), thread.id());
      }
      if (identity == null) {
        identity = ownIdentity(state.referencedTurnStartEntry(), thread.id());
      }
      if (identity == null) {
        identity = ownIdentity(state.referencedCompactionStartEntry(), thread.id());
      }
    }
    return new ExecutionActivity(status, identity, live == null ? List.of() : live.jobs());
  }

  /**
   * 批量在同一事务快照内计算多个 Thread 的四态，顺序与输入一致。
   *
   * <p>所有持久事实与 Driver 存活执行均按批读取，不对单个 Thread 发 SQL；状态只经 {@link #evaluate} 判定，唤醒谓词集中在 {@link
   * ThreadInputDemand}。
   */
  public static List<ThreadRuntimeStatus> readStatuses(
      HarnessStore.Transaction tx, List<ThreadState> threads, DriverRegistry drivers) {
    return readBatch(tx, threads, drivers).stream().map(BatchActivity::status).toList();
  }

  /** Controls with pending input or unfinished execution, including between model calls. */
  public static Set<UUID> busyControls(
      HarnessStore.Transaction tx, List<ThreadState> threads, DriverRegistry drivers) {
    Set<UUID> controls = new HashSet<>();
    for (var activity : readBatch(tx, threads, drivers)) {
      if (activity.status() == ThreadRuntimeStatus.IDLE) {
        continue;
      }
      boolean hasInput = false;
      for (var command : activity.queued()) {
        if (command.payload() instanceof UserMessageCommandPayload message
            && message.identity() != null) {
          controls.add(message.identity().controlId());
          hasInput = true;
        }
      }
      var active = ownIdentity(activity.state().openTurnStartEntry(), activity.threadId());
      if (active == null) {
        active = ownIdentity(activity.state().openCompactionStartEntry(), activity.threadId());
      }
      Entry semanticHead = activity.state().headIgnoringTrailingControlEntries();
      if (active == null && (!hasInput || semanticHead.payload() instanceof NativeLaunchPayload)) {
        active = ownIdentity(semanticHead, activity.threadId());
      }
      if (active == null && (!hasInput || activity.state().continuationDue(activity.threadId()))) {
        active = ownIdentity(activity.state().referencedTurnStartEntry(), activity.threadId());
        if (active == null) {
          active =
              ownIdentity(activity.state().referencedCompactionStartEntry(), activity.threadId());
        }
      }
      if (active != null) {
        controls.add(active.controlId());
      }
    }
    return Set.copyOf(controls);
  }

  private record BatchActivity(
      UUID threadId,
      EntryCurrentState state,
      List<ThreadCommand> queued,
      ThreadRuntimeStatus status) {}

  private static List<BatchActivity> readBatch(
      HarnessStore.Transaction tx, List<ThreadState> threads, DriverRegistry drivers) {
    if (threads.isEmpty()) {
      return List.of();
    }
    List<UUID> threadIds = threads.stream().map(ThreadState::id).toList();
    List<UUID> headIds = threads.stream().map(ThreadState::headEntryId).distinct().toList();
    Map<UUID, EntryCurrentState> byHead = tx.entries().loadCurrentBatch(headIds);
    Map<UUID, EntryCurrentState> states = new HashMap<>();
    for (ThreadState thread : threads) {
      states.put(thread.id(), Objects.requireNonNull(byHead.get(thread.headEntryId())));
    }

    Map<AgentDriver, List<ThreadState>> byDriver = new LinkedHashMap<>();
    for (ThreadState thread : threads) {
      AgentDriver driver = TurnDrivers.driver(states.get(thread.id()), thread.id(), drivers);
      if (driver != null) {
        byDriver.computeIfAbsent(driver, key -> new ArrayList<>()).add(thread);
      }
    }
    Map<UUID, DriverExecution> liveByThread = new HashMap<>();
    for (var entry : byDriver.entrySet()) {
      liveByThread.putAll(
          entry
              .getKey()
              .liveExecutions(DriverCommits.storageOf(tx, entry.getKey().id()), entry.getValue()));
    }

    Map<UUID, List<ThreadCommand>> queuedByThread = new HashMap<>();
    for (ThreadCommand command : tx.commands().listQueuedBatch(threadIds)) {
      queuedByThread.computeIfAbsent(command.threadId(), key -> new ArrayList<>()).add(command);
    }
    Map<UUID, Long> afterByThread = new HashMap<>();
    for (ThreadState thread : threads) {
      afterByThread.put(thread.id(), thread.inputThroughSequence());
    }
    Set<UUID> unconsumed = tx.commands().threadsWithUnconsumedNotification(afterByThread);
    Set<UUID> ownerChildren = tx.joins().parentIdsWithIncompleteOwnerChild(threadIds);
    Map<UUID, Integer> childCounts = tx.joins().countIncompleteChildrenByParent(threadIds);
    Map<UUID, List<ShellJob>> shellsByThread = new HashMap<>();
    for (ShellJob job : tx.shellJobs().loadUnfinishedByThreads(threadIds)) {
      shellsByThread.computeIfAbsent(job.threadId(), key -> new ArrayList<>()).add(job);
    }
    Map<UUID, List<ExecutionExitFact>> exitsByThread = new HashMap<>();
    for (ExecutionExitFact fact : tx.exits().loadUnconfirmedByThreads(threadIds)) {
      exitsByThread.computeIfAbsent(fact.threadId(), key -> new ArrayList<>()).add(fact);
    }

    List<BatchActivity> result = new ArrayList<>(threads.size());
    for (ThreadState thread : threads) {
      UUID id = thread.id();
      EntryCurrentState state = states.get(id);
      DriverExecution live = liveByThread.get(id);
      Entry open = state.openTurnStartEntry();
      boolean openOwn =
          open != null
              && open.payload() instanceof TurnStartPayload start
              && id.equals(start.ownerThreadId());
      Entry openCompaction = state.openCompactionStartEntry();
      boolean compaction =
          openCompaction != null
              && openCompaction.payload() instanceof CompactionStartPayload start
              && id.equals(start.ownerThreadId());
      boolean continuation = state.continuationDue(id);
      List<ShellJob> shells = shellsByThread.getOrDefault(id, List.of());
      var queued = queuedByThread.getOrDefault(id, List.of());
      result.add(
          new BatchActivity(
              id,
              state,
              queued,
              evaluate(
                  new Facts(
                      thread.executionControl().isStopped(),
                      openOwn || compaction || (live != null && !live.waiting()),
                      continuation,
                      compaction || ownerChildren.contains(id),
                      ThreadInputDemand.hasQueuedDemand(queued, thread.kind())
                          || unconsumed.contains(id),
                      childCounts.getOrDefault(id, 0) + shells.size(),
                      live != null && live.waiting(),
                      hasUnconfirmedExit(
                          exitsByThread.getOrDefault(id, List.of()), shells, live)))));
    }
    return List.copyOf(result);
  }

  private static boolean hasUnconfirmedExit(
      List<ExecutionExitFact> unconfirmed, List<ShellJob> shellJobs, DriverExecution live) {
    return unconfirmed.stream()
        .anyMatch(
            fact ->
                (fact.kind() != ExecutionExitKind.JOB
                        || shellJobs.stream().noneMatch(job -> job.id().equals(fact.executionId())))
                    && (live == null
                        || (!live.executionId().equals(fact.executionId())
                            && !live.executionId().equals(fact.parentExecutionId()))));
  }

  private static DriverExecution liveExecution(
      HarnessStore.Transaction tx, ThreadState thread, AgentDriver driver) {
    return driver.liveExecution(DriverCommits.storageOf(tx, driver.id()), thread).orElse(null);
  }

  private static TurnIdentity ownIdentity(Entry entry, UUID threadId) {
    return entry != null
            && entry.payload() instanceof IdentityPayload start
            && threadId.equals(start.ownerThreadId())
        ? start.identity()
        : null;
  }
}
