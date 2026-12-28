package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.CompactionChildSpawn;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.CompactionResolution;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Turn 计划的原子提交：在已锁定 Session / Thread / Claim 的当前事务内按低序 mutation 写入 TURN_START + Message + Command
 * markers + Thread 更新 + Driver 私有 Turn 状态与 Work（accepted / compaction），或 AssistantError + FAILED
 * TURN_END（rejected）。
 *
 * <p>本类只负责把已解析的计划落库并完成 claim；解析、锁序与状态分类由 {@link ThreadProcessor} 承担。
 */
final class TurnCommitter {

  private final DriverRegistry driverRegistry;

  TurnCommitter(DriverRegistry driverRegistry) {
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
  }

  /**
   * 在调用方事务内提交一次已解析的 turn plan。
   *
   * <p>accepted 与 compaction 都推进 head 与输入水位并完成 claim；rejected 追加失败边界、结算 Join，仅在仍保留合法 deferred
   * messages 时先请求 THREAD wake 再 complete。
   */
  void commit(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      TurnPlan plan,
      TurnResolution resolution) {
    Instant now = tx.now();
    CompactionStart compactionStart = null;
    TurnResolution.Accepted accepted = null;
    CompactionResolution compaction = null;
    TurnStartPayload candidateStart =
        (TurnStartPayload) plan.candidatePath().openTurnStart().orElseThrow().payload();
    TurnIdentity identity = candidateStart.identity();
    boolean launchBoundary =
        identity != null
            && thread.id().equals(candidateStart.ownerThreadId())
            && driverRegistry.of(identity).defersTurnStart(plan.reason());
    if (launchBoundary) {
      plan = deferLaunch(plan, now, identity, candidateStart);
    }
    if (resolution instanceof TurnResolution.Accepted acceptedTurn) {
      accepted = acceptedTurn;
    } else if (resolution instanceof TurnResolution.Compaction compactionTurn) {
      compaction = compactionTurn.resolution();
      compactionStart =
          CompactionChildSpawn.start(
              tx,
              thread,
              compaction,
              plan.preparation(),
              driverRegistry,
              candidateStart.identity(),
              candidateStart.settings());
    }
    List<Entry> candidateEntries = plan.candidateEntries();
    if (accepted != null && accepted.systemChange() != null) {
      candidateEntries =
          insertSystemChange(tx, plan, candidateEntries, accepted.systemChange(), now);
    }
    for (Entry entry : candidateEntries) {
      tx.entries().insert(withCreatedAt(withResolvedTurnStart(entry, plan, compactionStart), now));
    }
    markCommandsApplied(tx, plan);
    if (accepted != null) {
      advanceCommittedThread(tx, thread, plan, now);
      installAccepted(tx, plan, accepted, identity);
      WorkClaims.complete(tx, claim);
    } else if (compaction != null) {
      advanceCommittedThread(tx, thread, plan, now);
      WorkClaims.complete(tx, claim);
    } else {
      commitRejected(
          tx,
          claim,
          thread,
          plan,
          (TurnResolution.Rejected) resolution,
          now,
          launchBoundary,
          identity);
    }
  }

  /** 将候选 TURN_START 及其 USER 消息替换为回合间原生启动事实，后续通知保持原 ID 并续接父链。 */
  private static TurnPlan deferLaunch(
      TurnPlan plan, Instant now, TurnIdentity identity, TurnStartPayload start) {
    List<Entry> original = plan.candidateEntries();
    int startIndex = -1;
    for (int i = 0; i < original.size(); i++) {
      if (original.get(i).id().equals(plan.turnStartEntryId())) {
        startIndex = i;
        break;
      }
    }
    if (startIndex < 0) {
      throw new IllegalStateException("deferred launch requires a candidate TURN_START");
    }
    List<AgentMessage> input = new ArrayList<>();
    List<Entry> trailing = new ArrayList<>();
    for (int i = startIndex + 1; i < original.size(); i++) {
      Entry entry = original.get(i);
      if (entry.payload() instanceof MessagePayload message) {
        input.add(message.message());
      } else {
        trailing.add(entry);
      }
    }
    UUID launchId = plan.turnStartEntryId();
    List<Entry> candidates = new ArrayList<>(trailing.size() + 1);
    candidates.add(
        new Entry(
            launchId,
            plan.sessionId(),
            original.get(startIndex).parentEntryId(),
            NativeLaunchPayload.execution(identity, start.settings(), start.ownerThreadId(), input),
            now));
    for (Entry entry : trailing) {
      candidates.add(
          new Entry(
              entry.id(),
              entry.sessionId(),
              candidates.getLast().id(),
              entry.payload(),
              entry.createdAt()));
    }
    List<Entry> fullPath = new ArrayList<>();
    for (Entry entry : plan.candidatePath().entries()) {
      if (entry.id().equals(launchId)) {
        break;
      }
      fullPath.add(entry);
    }
    fullPath.addAll(candidates);
    return new TurnPlan(
        plan.threadId(),
        plan.sessionId(),
        plan.cutoffSequence(),
        plan.plannedCommands(),
        plan.consumedCommands(),
        plan.appliedEntryIds(),
        candidates,
        new EntryPath(fullPath),
        launchId,
        candidates.getLast().id(),
        plan.reason(),
        plan.preparation(),
        plan.preparationJson());
  }

  /** Install Driver-private state, then request only Work types registered by that Driver. */
  private void installAccepted(
      HarnessStore.Transaction tx,
      TurnPlan plan,
      TurnResolution.Accepted accepted,
      TurnIdentity identity) {
    AgentDriver driver = driverRegistry.of(Objects.requireNonNull(identity, "identity"));
    DriverCommits.installAccepted(
        tx,
        driver,
        plan.threadId(),
        plan.turnStartEntryId(),
        plan.candidateHeadEntryId(),
        accepted);
  }

  /** 把每条已消费 Command 的物化坐标写回 command 行。 */
  private static void markCommandsApplied(HarnessStore.Transaction tx, TurnPlan plan) {
    List<ThreadCommand> consumed = new ArrayList<>(plan.consumedCommands().size());
    for (ThreadCommand command : plan.consumedCommands()) {
      consumed.add(command.markApplied(plan.appliedEntryId(command.sequence())));
    }
    tx.commands().update(consumed);
  }

  private static ThreadState advanceCommittedThread(
      HarnessStore.Transaction tx, ThreadState thread, TurnPlan plan, Instant now) {
    ThreadState advanced =
        thread.advanceHeadAndInputThroughSequence(
            plan.candidateHeadEntryId(), nextWatermark(plan, thread), now);
    tx.threads().update(advanced);
    return advanced;
  }

  /** rejected：AssistantError + FAILED TURN_END，并结算 Join。 */
  private void commitRejected(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      TurnPlan plan,
      TurnResolution.Rejected rejected,
      Instant now,
      boolean launchBoundary,
      TurnIdentity identity) {
    UUID terminalId;
    if (launchBoundary) {
      terminalId = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  terminalId,
                  plan.sessionId(),
                  plan.candidateHeadEntryId(),
                  NativeTerminalPayload.execution(
                      Objects.requireNonNull(identity, "identity"),
                      thread.id(),
                      NativeTerminalStatus.FAILED,
                      rejected.error(),
                      List.of()),
                  now));
    } else {
      UUID errorEntryId = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  errorEntryId,
                  plan.sessionId(),
                  plan.candidateHeadEntryId(),
                  new AssistantErrorPayload(rejected.error(), null),
                  now));
      UUID turnEndId = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  turnEndId,
                  plan.sessionId(),
                  errorEntryId,
                  new TurnEndPayload(
                      plan.turnStartEntryId(),
                      TurnEndOutcome.FAILED,
                      false,
                      TurnEndReason.TURN_FAILED),
                  now));
      terminalId = turnEndId;
    }
    boolean requestThread = plan.hasDeferredUserMessages();
    ThreadState advanced =
        thread.advanceHeadAndInputThroughSequence(terminalId, nextWatermark(plan, thread), now);
    tx.threads().update(advanced);
    ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
        tx, advanced, terminalId, null, now, false, driverRegistry);
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
    if (requestThread) {
      tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    }
    tx.work().complete(claim);
  }

  /** INPUT 与分支内部指令推进输入水位；CONTINUATION / COMPACTION 不推进。 */
  private static long nextWatermark(TurnPlan plan, ThreadState thread) {
    if (plan.reason() == TurnStartReason.INPUT
        || plan.reason() == TurnStartReason.COMPACTION_BRANCH_INPUT) {
      return Math.max(thread.inputThroughSequence(), plan.cutoffSequence());
    }
    return thread.inputThroughSequence();
  }

  /** 在 TURN_START 前插入一条系统变更 Entry，并让它成为新 TURN_START 的父节点。 */
  private static List<Entry> insertSystemChange(
      HarnessStore.Transaction tx,
      TurnPlan plan,
      List<Entry> candidateEntries,
      SystemPayload systemChange,
      Instant now) {
    int turnStartIndex = -1;
    for (int i = 0; i < candidateEntries.size(); i++) {
      if (candidateEntries.get(i).id().equals(plan.turnStartEntryId())) {
        turnStartIndex = i;
        break;
      }
    }
    if (turnStartIndex < 0) {
      throw new IllegalStateException("candidate entries do not contain TURN_START");
    }
    Entry startEntry = candidateEntries.get(turnStartIndex);
    Entry systemEntry =
        new Entry(tx.nextId(), plan.sessionId(), startEntry.parentEntryId(), systemChange, now);
    List<Entry> result = new ArrayList<>(candidateEntries.size() + 1);
    result.addAll(candidateEntries.subList(0, turnStartIndex));
    result.add(systemEntry);
    result.add(
        new Entry(
            startEntry.id(),
            startEntry.sessionId(),
            systemEntry.id(),
            startEntry.payload(),
            startEntry.createdAt()));
    result.addAll(candidateEntries.subList(turnStartIndex + 1, candidateEntries.size()));
    return List.copyOf(result);
  }

  static Entry withCreatedAt(Entry entry, Instant createdAt) {
    return new Entry(
        entry.id(), entry.sessionId(), entry.parentEntryId(), entry.payload(), createdAt);
  }

  /** 插入前补齐 Driver 解析成功时的 compactionStart；rejected 保持 null。 */
  static Entry withResolvedTurnStart(Entry entry, TurnPlan plan, CompactionStart compactionStart) {
    if (!entry.id().equals(plan.turnStartEntryId())
        || !(entry.payload() instanceof TurnStartPayload start)) {
      return entry;
    }
    return new Entry(
        entry.id(),
        entry.sessionId(),
        entry.parentEntryId(),
        new TurnStartPayload(
            start.reason(),
            start.settings(),
            start.ownerThreadId(),
            compactionStart != null ? compactionStart : start.compaction(),
            start.identity()),
        entry.createdAt());
  }
}
