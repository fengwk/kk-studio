package fun.fengwk.kkstudio.harness.runtime.execution;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.driver.FinalAnswerEntry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 执行代次的登记、确认与确认后的祖先结算。
 *
 * <p>{@link #register} 与 {@link #confirm} 不获取树锁或新的事实行锁，调用方必须已经持有 Thread 锁。 {@link
 * #lockAncestorChain} 是确认后结算的独立入口，必须作为该事务的第一把锁。确认不要求 Work 仍存在，因此 Stop 删除 Work 后迟到的真实 ACK 仍可落账。
 */
public final class ExecutionExitLedger {

  private ExecutionExitLedger() {}

  /** 登记一次尚未退出的本地或远端执行。重复登记相同身份是幂等的。 */
  public static ExecutionExitFact register(
      HarnessStore.Transaction tx,
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      Long parentExecutionId,
      EnvironmentId environmentId) {
    return register(
        tx,
        executionId,
        threadId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        null,
        false,
        null);
  }

  /**
   * Register a real execution with its explicit owning TURN_START; never resolve it from a current
   * head.
   */
  public static ExecutionExitFact register(
      HarnessStore.Transaction tx,
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      Long parentExecutionId,
      EnvironmentId environmentId,
      Long turnStartEntryId) {
    Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    return register(
        tx,
        executionId,
        threadId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        turnStartEntryId,
        true,
        null);
  }

  /** Persist the exact wire capability before an INVOKE can be sent. */
  public static ExecutionExitFact registerCapability(
      HarnessStore.Transaction tx,
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      Long parentExecutionId,
      EnvironmentId environmentId,
      String capability) {
    return register(
        tx,
        executionId,
        threadId,
        invocationId,
        attempt,
        ownerLeaseToken,
        ExecutionExitKind.REMOTE,
        parentExecutionId,
        environmentId,
        null,
        false,
        Objects.requireNonNull(capability, "capability"));
  }

  private static ExecutionExitFact register(
      HarnessStore.Transaction tx,
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      Long parentExecutionId,
      EnvironmentId environmentId,
      Long turnStartEntryId,
      boolean explicitAssociation,
      String capability) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(threadId, "threadId");
    Long association = turnStartEntryId;
    if (kind == ExecutionExitKind.REMOTE) {
      ExecutionExitFact parent =
          tx.exits()
              .find(Objects.requireNonNull(parentExecutionId, "parentExecutionId"))
              .orElseThrow(
                  () -> new IllegalArgumentException("remote parent execution does not exist"));
      if (explicitAssociation && !Objects.equals(turnStartEntryId, parent.turnStartEntryId())) {
        throw new IllegalArgumentException("remote execution must inherit its parent's TURN_START");
      }
      association = parent.turnStartEntryId();
    }
    if (association != null) {
      Long validatedAssociation = association;
      Entry start =
          tx.entries()
              .find(validatedAssociation)
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "turnStartEntryId " + validatedAssociation + " does not exist"));
      if (!(start.payload() instanceof HistoryStartPayload payload)
          || !threadId.equals(payload.ownerThreadId())) {
        throw new IllegalArgumentException(
            "turnStartEntryId must identify an execution start owned by the execution thread");
      }
    }
    Instant now = tx.now();
    return tx.exits()
        .register(
            new ExecutionExitFact(
                new ExecutionIdentity(
                    executionId,
                    threadId,
                    association,
                    invocationId,
                    attempt,
                    ownerLeaseToken,
                    kind,
                    parentExecutionId,
                    environmentId,
                    capability),
                ExecutionExitState.UNCONFIRMED,
                now,
                null,
                null,
                null));
  }

  /**
   * 用调用方冻结的完整身份确认退出。存储先读取真实行并比对身份，不符时拒绝且不改行；事实不存在时返回 empty。 重复的相同证据幂等；已确认后的不同证据是冲突，不静默保留。
   *
   * <p>{@link Confirmation#changed()} 只在本次事务把未确认事实推进到终态时为 true，重复 ACK 为 false，确认后的结算不得重复推进。
   */
  public static Optional<Confirmation> confirm(
      HarnessStore.Transaction tx,
      ExecutionExitFact expected,
      ExecutionExitState state,
      Instant confirmedAt) {
    Objects.requireNonNull(tx, "tx");
    boolean changed =
        tx.exits()
            .find(expected.executionId())
            .map(stored -> !stored.state().confirmed())
            .orElse(false);
    return tx.exits()
        .confirm(expected, state, confirmedAt)
        .map(fact -> new Confirmation(fact, changed));
  }

  /**
   * 用用户显式放弃证据解除收敛阻塞。放弃不是退出；重复放弃幂等，真实确认后的放弃是冲突。
   *
   * <p>{@link Confirmation#changed()} 只在本次事务把 UNCONFIRMED 推进到 ABANDONED 时为 true。
   */
  public static Optional<Confirmation> abandon(
      HarnessStore.Transaction tx, ExecutionExitFact expected, Instant abandonedAt) {
    Objects.requireNonNull(tx, "tx");
    boolean changed =
        tx.exits()
            .find(expected.executionId())
            .map(stored -> stored.state() == ExecutionExitState.UNCONFIRMED)
            .orElse(false);
    return tx.exits().abandon(expected, abandonedAt).map(fact -> new Confirmation(fact, changed));
  }

  /** 一次确认的结果：冻结后的真实事实，以及本次是否真正改变了退出证据。 */
  public record Confirmation(ExecutionExitFact fact, boolean changed) {
    public Confirmation {
      Objects.requireNonNull(fact, "fact");
    }
  }

  /** 当前 Thread 是否仍有未确认退出的具体执行。查询不依赖 Invocation 行是否还在。 */
  public static boolean hasUnconfirmed(HarnessStore.Transaction tx, Long threadId) {
    return !Objects.requireNonNull(tx, "tx").exits().loadUnconfirmed(threadId).isEmpty();
  }

  /** 当前 Thread 是否仍有只有放弃、尚无真实退出证据的具体执行。 */
  public static boolean hasAbandoned(HarnessStore.Transaction tx, Long threadId) {
    return !Objects.requireNonNull(tx, "tx").exits().loadAbandoned(threadId).isEmpty();
  }

  /**
   * 在确认事务的第一个操作中锁定执行树、祖先 Session 与 Thread。确认失败或 Thread 未停止时，这些锁不产生额外写入。
   *
   * @return 目标 Thread 的加锁读结果，未取得该行则为空；仅可在当前事务且该行未被后续修改时复用
   */
  public static Optional<ThreadState> lockAncestorChain(
      HarnessStore.Transaction tx, Long threadId) {
    Objects.requireNonNull(tx, "tx");
    ThreadTreeLocks.lockForThread(tx, threadId);
    List<Long> chain = tx.threads().findAncestorChain(threadId);
    List<ThreadState> snapshots = new ArrayList<>();
    Set<Long> sessionIds = new LinkedHashSet<>();
    for (Long ancestorId : chain) {
      ThreadState ancestor = tx.threads().find(ancestorId).orElse(null);
      if (ancestor == null) {
        break;
      }
      snapshots.add(ancestor);
      sessionIds.add(ancestor.sessionId());
    }
    for (Long sessionId : sessionIds.stream().sorted().toList()) {
      tx.sessions().lockForKeyShare(sessionId);
    }
    snapshots.sort(Comparator.comparing(ThreadState::id));
    Optional<ThreadState> target = Optional.empty();
    for (ThreadState snapshot : snapshots) {
      var locked = tx.threads().lock(snapshot.id());
      if (snapshot.id().equals(threadId)) {
        target = locked;
      }
    }
    return target;
  }

  /**
   * 快路径推进：调用方已确认本 Thread 为 RUNNABLE 且没有未完成 Join，只需在确认真正改变事实时递增本 Thread version。
   *
   * <p>不进入 {@link #settleClosedTurn} 或任何祖先/父 Thread 结算，因此快路径不会因 Join 逻辑反向获取树锁。
   */
  public static void advanceFastPath(
      HarnessStore.Transaction tx, Long threadId, Confirmation confirmation) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(confirmation, "confirmation");
    if (!confirmation.changed()) {
      return;
    }
    ThreadState thread = tx.threads().find(threadId).orElse(null);
    if (thread == null) {
      return;
    }
    tx.threads().update(thread.touchVersion(tx.now()));
    deleteDeliveredJob(tx, confirmation.fact());
  }

  /**
   * 退出确认后的持久推进：确认真正改变事实时先递增本 Thread version；RUNNABLE Thread 若已物化普通终态则在同一事务内补结算 Join，仍有未完成 Join 时请求
   * THREAD Work，无 Join 则不安排任何推进；STOPPED Thread 递归结算已收敛祖先。重复 ACK 不触碰任何状态。
   */
  public static void advanceAfterConfirmation(
      HarnessStore.Transaction tx,
      Long threadId,
      Confirmation confirmation,
      DriverRegistry drivers) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(confirmation, "confirmation");
    if (!confirmation.changed()) {
      return;
    }
    ThreadState thread = tx.threads().find(threadId).orElse(null);
    if (thread == null) {
      return;
    }
    ThreadState observed = thread.touchVersion(tx.now());
    tx.threads().update(observed);
    deleteDeliveredJob(tx, confirmation.fact());
    if (thread.executionControl() == ThreadExecutionControl.RUNNABLE) {
      if (settleClosedTurn(tx, observed, drivers)) {
        return;
      }
      if (hasActionableIncompleteJoin(tx, observed.id())
          || releasesLocalOperationBarrier(tx, confirmation.fact())) {
        tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
      }
      return;
    }
    settleStoppedAncestors(tx, threadId, drivers);
  }

  /** 回执已投递的后台 shell 只为退出围栏保留任务行；围栏解除后删除。 */
  private static void deleteDeliveredJob(HarnessStore.Transaction tx, ExecutionExitFact fact) {
    if (fact.kind() == ExecutionExitKind.JOB) {
      tx.shellJobs()
          .lockForUpdate(fact.executionId())
          .filter(job -> job.deliveryCommandSequence() != null)
          .ifPresent(job -> tx.shellJobs().delete(job.id()));
    }
  }

  private static boolean releasesLocalOperationBarrier(
      HarnessStore.Transaction tx, ExecutionExitFact fact) {
    // The wake from the managed scope's exit may have been consumed waiting for this child.
    return fact.kind() == ExecutionExitKind.REMOTE
        && tx.exits()
            .find(fact.parentExecutionId())
            .filter(
                parent ->
                    parent.kind() == ExecutionExitKind.LOCAL_EXECUTION
                        && parent.state().confirmed())
            .isPresent()
        && !hasUnconfirmed(tx, fact.threadId());
  }

  /** 只有源命令已应用、可在后续处理中结算的 Join 才需要 THREAD wake；未应用源命令不得抢先唤醒。 */
  private static boolean hasActionableIncompleteJoin(HarnessStore.Transaction tx, Long threadId) {
    for (ThreadJoin join : tx.joins().loadIncomplete(threadId)) {
      ThreadCommand source =
          tx.commands().find(join.childThreadId(), join.sourceCommandSequence()).orElse(null);
      if (source != null && source.appliedEntryId() != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * 普通终态已经物化、只因未确认执行挡住 Join 时，在最后一次确认的同一事务内补结算。边界只取本 Thread 当前路径上属于自己的最近终态，允许其后追加
   * SETTINGS/NOTIFICATION 等尾部控制 Entry；不借用其它 Thread 的历史。
   */
  public static boolean settleClosedTurn(
      HarnessStore.Transaction tx, ThreadState thread, DriverRegistry drivers) {
    if (tx.joins().loadIncomplete(thread.id()).isEmpty()) {
      return false;
    }
    EntryPath path = tx.entries().loadPath(thread.headEntryId());
    if (path.openTurnStart().isPresent() || path.openCompactionStart().isPresent()) {
      return false;
    }
    Entry terminal = path.headIgnoringTrailingControlEntries();
    if (terminal.payload() instanceof CompactionEndPayload end) {
      Entry source = tx.entries().find(end.compactionStartEntryId()).orElseThrow();
      if (end.outcome() != TurnEndOutcome.FAILED
          || !(source.payload() instanceof CompactionStartPayload compaction)
          || !thread.id().equals(compaction.ownerThreadId())) {
        return false;
      }
      ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
          tx, thread, terminal.id(), null, tx.now(), false, drivers);
      return true;
    }
    if (!(terminal.payload() instanceof TurnEndPayload end)) {
      if (terminal.payload() instanceof NativeTerminalPayload terminalFact
          && thread.id().equals(terminalFact.ownerThreadId())) {
        ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
            tx, thread, terminal.id(), null, tx.now(), false, drivers);
        return true;
      }
      return false;
    }
    int terminalIndex = path.entries().indexOf(terminal);
    Entry start = null;
    int startIndex = -1;
    for (int i = 0; i < path.entries().size(); i++) {
      Entry entry = path.entries().get(i);
      if (entry.id().equals(end.turnStartEntryId())) {
        start = entry;
        startIndex = i;
      }
    }
    if (!(start != null
        && start.payload() instanceof TurnStartPayload turn
        && thread.id().equals(turn.ownerThreadId()))) {
      return false;
    }
    // continueModel 是尚未完成的机械续作，不能把这一轮 TURN_END 当成委派终态。
    if (end.continueModel()) {
      return false;
    }
    // 正常关闭与退出补结算共用 Driver 的 finalAnswerEntry 规则；尾部关系由 Driver 声明而非核心按 Driver 名或展示键猜测。
    List<Entry> turnEntries = path.entries().subList(startIndex + 1, terminalIndex);
    Long finalAnswerEntryId =
        turn.identity() == null
            ? FinalAnswerEntry.resolve(end.outcome(), end.continueModel(), turnEntries)
            : drivers
                .of(turn.identity())
                .finalAnswerEntry(end.outcome(), end.continueModel(), turnEntries);
    ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
        tx, thread, terminal.id(), finalAnswerEntryId, tx.now(), false, drivers);
    return true;
  }

  private static void settleStoppedAncestors(
      HarnessStore.Transaction tx, Long threadId, DriverRegistry drivers) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(threadId, "threadId");
    for (Long ancestorId : tx.threads().findAncestorChain(threadId)) {
      ThreadState thread = tx.threads().find(ancestorId).orElse(null);
      if (thread == null || !thread.executionControl().isStopped()) {
        return;
      }
      // 停止边界的先后由当前 head 的历史路径确定；回执时间与 数字 ID 顺序都不能表达 Entry 历史先后。
      // 纯停止锚点是 STOP 控制 Entry，在途 Turn 收尾锚点是 STOPPED TURN_END，其后均允许尾部通知 / SETTINGS。
      Entry terminal =
          tx.entries().loadPath(thread.headEntryId()).headIgnoringTrailingControlEntries();
      boolean stopBoundary =
          terminal.payload() instanceof StopPayload
              || (terminal.payload() instanceof TurnEndPayload end
                  && end.outcome() == TurnEndOutcome.STOPPED);
      if (!stopBoundary) {
        return;
      }
      StoppedThreadReceipt receipt =
          tx.stops().findByBoundary(thread.id(), terminal.id()).orElse(null);
      if (receipt == null) {
        return;
      }
      ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
          tx, thread, receipt.stopBoundaryEntryId(), null, tx.now(), true, drivers);
    }
  }
}
