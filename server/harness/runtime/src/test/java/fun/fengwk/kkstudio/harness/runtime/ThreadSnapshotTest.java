package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.approveTool;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assistantEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.cancelTool;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.markRunningTool;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.runtime;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedContinuationChain;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedOpenTurn;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedThreadAt;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedToolBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.turnEndEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageCommand;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageEntry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.generation.FailureProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathTestMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver.FakeLockedDriverState;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link ThreadSnapshot#runtimeStatus()} 统一四态运行时状态投影测试。
 *
 * <p>使用 {@link InMemoryBuiltinHarnessStore} 种子读取真实本地上下文，并构造直接子 Join 与输入需求事实验证快照投影。 真正破坏不变量的形状（例如
 * Model 不属于本 Thread）才 fail-closed。
 */
class ThreadSnapshotTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
  }

  @Test
  void stoppedExecutionControlDoesNotDirectlyOverwriteStatus() {
    // 测试意图：executionControl 与 status 正交；Thread 本地处于空闲时即使被 STOPPED，status 仍为 IDLE。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    markActive(baseline.threadId(), ThreadExecutionControl.STOPPED);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(ThreadExecutionControl.STOPPED, snapshot.thread().executionControl());
    assertEquals(ThreadRuntimeStatus.IDLE, snapshot.runtimeStatus());
  }

  @Test
  void idleLifecycleMapsToIdleStatus() {
    // 测试意图：本地无活跃上下文且无未完成直接子任务时投影为 IDLE。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    assertEquals(
        ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(baseline.threadId()).runtimeStatus());
  }

  @Test
  void activeLifecycleWithModelMapsToRunningStatus() {
    // 测试意图：Driver generation 活动属于未结束流程，投影为 RUNNING。
    HarnessRuntimeTestSupport.TurnBaseline baseline = seedOpenTurn(store);
    HarnessRuntime active = runtimeWithActivity(baseline, DriverActivity.ACTIVE);
    assertEquals(
        ThreadRuntimeStatus.RUNNING, active.getThreadSnapshot(baseline.threadId()).runtimeStatus());
  }

  @Test
  void activeLifecycleWithTerminalModelMapsToRunning() {
    // 测试意图：终态但结果尚未物化的 Driver generation 属于待 apply 流程，投影为 RUNNING。
    HarnessRuntimeTestSupport.TurnBaseline baseline = seedOpenTurn(store);
    HarnessRuntime pending = runtimeWithActivity(baseline, DriverActivity.RESPONSE_PENDING);
    assertEquals(
        ThreadRuntimeStatus.RUNNING,
        pending.getThreadSnapshot(baseline.threadId()).runtimeStatus());
  }

  @Test
  void activeLifecycleWithToolsMapsToRunning() {
    // 测试意图：审批、问卷、运行中及就绪工具均属于本地未结束流程，投影为 RUNNING。
    HarnessRuntimeTestSupport.MultiToolBaseline waitingApproval = seedToolBaseline(store, 4);
    approveTool(store, waitingApproval.toolIds().get(1));
    approveTool(store, waitingApproval.toolIds().get(2));
    markRunningTool(store, waitingApproval.toolIds().get(2));
    setWaitingApproval(store, waitingApproval.toolIds().get(3));
    assertEquals(
        ThreadRuntimeStatus.RUNNING,
        runtime.getThreadSnapshot(waitingApproval.threadId()).runtimeStatus());

    HarnessRuntimeTestSupport.MultiToolBaseline running = seedToolBaseline(store, 3);
    approveTool(store, running.toolIds().get(1));
    approveTool(store, running.toolIds().get(2));
    markRunningTool(store, running.toolIds().get(2));
    assertEquals(
        ThreadRuntimeStatus.RUNNING, runtime.getThreadSnapshot(running.threadId()).runtimeStatus());

    HarnessRuntimeTestSupport.ToolBaseline ready = seedToolBaseline(store);
    assertEquals(
        ThreadRuntimeStatus.RUNNING, runtime.getThreadSnapshot(ready.threadId()).runtimeStatus());
  }

  @Test
  void activeLifecycleWithTerminalToolsMapsToRunning() {
    // 测试意图：全部 sibling 都已终态但 outcome 尚未物化属于待 apply 流程，投影为 RUNNING。
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    cancelTool(store, baseline);
    assertEquals(
        ThreadRuntimeStatus.RUNNING,
        runtime.getThreadSnapshot(baseline.threadId()).runtimeStatus());
  }

  @Test
  void activeLifecycleWithContinuationMapsToRunning() {
    // 测试意图：head 为 continueModel=true 且归属本 Thread 的 TURN_END 时属于续作流程，投影为 RUNNING。
    HarnessRuntimeTestSupport.ContinuationBaseline baseline = seedContinuationChain(store, true);
    assertEquals(
        ThreadRuntimeStatus.RUNNING,
        runtime.getThreadSnapshot(baseline.threadId()).runtimeStatus());
  }

  @Test
  void runnableWithoutLocalContextOrQueuedCommandsMapsToIdleStatus() {
    // 测试意图：执行控制 RUNNABLE 但本地没有 Model/Tool/continuation，且没有排队命令与未完成子任务时投影为 IDLE。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    markActive(baseline.threadId(), ThreadExecutionControl.RUNNABLE);
    assertEquals(
        ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(baseline.threadId()).runtimeStatus());
  }

  @Test
  void acceptingUserCommandMakesThreadRunning() {
    // 测试意图：存在排队命令属于未结束流程，投影为 RUNNING。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    runtime.acceptCommands(
        new AcceptCommandsCommand(
            new AcceptCommandsTarget.Thread(baseline.threadId()),
            List.of(userMessageCommand(TestIds.id(1), "queued"))),
        AcceptancePreflight.IDENTITY);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(1, snapshot.queuedCommands().size());
    assertEquals(ThreadRuntimeStatus.RUNNING, snapshot.runtimeStatus());
  }

  @Test
  void waitingThreadWithLocalTurnEndDoesNotExposeCompletedOutcome() {
    // 测试意图：非 IDLE outcome 不得声明 COMPLETED；本地回合虽已到达 TURN_END，但子任务未完成时 outcome 为 null。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot base = completedTurnSnapshot(baseline);
    assertEquals(
        TurnEndOutcome.COMPLETED,
        ThreadSnapshot.evaluateOutcome(base.runtimeStatus(), base.entryState()));
    ThreadSnapshot waitingWithTurnEnd =
        new ThreadSnapshot(
            base.thread(),
            EntryCurrentState.from(fullPath(base)),
            new EntrySlice(null, fullPath(base).entries()),
            List.of(),
            null,
            List.of(),
            List.of(),
            List.of(),
            ThreadRuntimeStatus.WAITING,
            null,
            List.of());
    assertEquals(ThreadRuntimeStatus.WAITING, waitingWithTurnEnd.runtimeStatus());
    assertNull(
        ThreadSnapshot.evaluateOutcome(
            waitingWithTurnEnd.runtimeStatus(), waitingWithTurnEnd.entryState()));
  }

  @Test
  void generationOwnedByAnotherThreadIsRejected() {
    // 测试意图：generation 仅是中立诊断投影，但仍必须校验其 TURN_START/request head 归属；
    // 把另一个 Thread 的 generation 塞进本快照必须 fail-closed，而不是降级为 IDLE。
    HarnessRuntimeTestSupport.TurnBaseline owner = seedOpenTurn(store);
    HarnessRuntime active = runtimeWithGeneration(owner);
    ThreadSnapshot ownerSnapshot = active.getThreadSnapshot(owner.threadId());
    UUID otherThreadId = seedThreadAt(store, ownerSnapshot.thread().headEntryId());
    ThreadSnapshot otherSnapshot = runtime.getThreadSnapshot(otherThreadId);
    assertThrows(
        IllegalStateException.class,
        () ->
            new ThreadSnapshot(
                otherSnapshot.thread(),
                EntryCurrentState.from(fullPath(otherSnapshot)),
                new EntrySlice(null, fullPath(otherSnapshot).entries()),
                List.of(),
                ownerSnapshot.generation(),
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
  }

  private enum InvalidGenerationScope {
    CLOSED_TURN,
    FOREIGN_TURN
  }

  @ParameterizedTest
  @EnumSource(InvalidGenerationScope.class)
  void generationNotBelongingToOpenTurnIsRejected(InvalidGenerationScope invalidScope) {
    HarnessRuntimeTestSupport.TurnBaseline baseline = seedOpenTurn(store);
    ThreadSnapshot active = runtimeWithGeneration(baseline).getThreadSnapshot(baseline.threadId());
    GenerationProjection original = active.generation();
    GenerationProjection candidate =
        new GenerationProjection(
            original.generationId(),
            invalidScope == InvalidGenerationScope.FOREIGN_TURN
                ? UUID.randomUUID()
                : original.turnStartEntryId(),
            original.requestHeadEntryId(),
            original.status(),
            original.attempt(),
            original.sequence(),
            original.outputContents(),
            original.error(),
            original.resultEntryId(),
            original.createdAt(),
            original.updatedAt(),
            original.failures());
    ThreadSnapshot basis =
        invalidScope == InvalidGenerationScope.CLOSED_TURN
            ? completedTurnSnapshot(seedBaseline(store))
            : active;
    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> withGeneration(basis, candidate));
    String expected =
        switch (invalidScope) {
          case CLOSED_TURN -> "requires an open TURN_START";
          case FOREIGN_TURN -> "does not belong to thread";
        };
    assertTrue(error.getMessage().contains(expected));
  }

  @Test
  void generationRequestHeadNotOnPathRaisesIseInSnapshot() {
    HarnessRuntimeTestSupport.TurnBaseline baseline = seedOpenTurn(store);
    UUID offPath = UUID.randomUUID();
    GenerationProjection generation =
        new GenerationProjection(
            TestIds.id(700),
            baseline.turnStartEntryId(),
            offPath,
            GenerationStatus.RUNNING,
            1,
            1,
            List.of(),
            null,
            null,
            T5,
            T5,
            List.of());
    HarnessRuntime rt =
        runtimeWithState(
            new FakeLockedDriverState(
                DriverActivity.ACTIVE, baseline.turnStartEntryId(), null, generation, null));
    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> rt.getThreadSnapshot(baseline.threadId()));
    assertTrue(
        error
            .getMessage()
            .contains("driver generation request head " + offPath + " is not on the thread path"));
  }

  @Test
  void generationResultEntryNotOnPathRaisesIseInSnapshot() {
    HarnessRuntimeTestSupport.TurnBaseline baseline = seedOpenTurn(store);
    UUID offPath = UUID.randomUUID();
    GenerationProjection generation =
        new GenerationProjection(
            TestIds.id(700),
            baseline.turnStartEntryId(),
            baseline.turnStartEntryId(),
            GenerationStatus.RUNNING,
            1,
            1,
            List.of(),
            null,
            offPath,
            T5,
            T5,
            List.of());
    HarnessRuntime rt =
        runtimeWithState(
            new FakeLockedDriverState(
                DriverActivity.ACTIVE, baseline.turnStartEntryId(), null, generation, null));
    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> rt.getThreadSnapshot(baseline.threadId()));
    assertTrue(
        error
            .getMessage()
            .contains("driver generation result entry " + offPath + " is not on the thread path"));
  }

  @Test
  void generationFailuresAreFrozenAndExposed() {
    // The public snapshot exposes the projection's immutable failure history, not the source list.
    HarnessRuntimeTestSupport.TurnBaseline baseline = seedOpenTurn(store);
    ThreadSnapshot active = runtimeWithGeneration(baseline).getThreadSnapshot(baseline.threadId());
    GenerationProjection original = active.generation();
    FailureProjection failure = new FailureProjection(1, 1, "text", "thinking", "ERROR", T5, T5);
    List<FailureProjection> mutableFailures = new ArrayList<>(List.of(failure));
    GenerationProjection projection =
        new GenerationProjection(
            original.generationId(),
            original.turnStartEntryId(),
            original.requestHeadEntryId(),
            original.status(),
            original.attempt(),
            original.sequence(),
            original.outputContents(),
            original.error(),
            original.resultEntryId(),
            original.createdAt(),
            original.updatedAt(),
            mutableFailures);
    ThreadSnapshot snapshot = withGeneration(active, projection);
    mutableFailures.clear();
    assertEquals(List.of(failure), snapshot.generationFailures());
    assertThrows(UnsupportedOperationException.class, () -> snapshot.generationFailures().clear());
  }

  @Test
  void generationFailuresAreEmptyWithoutDriverGeneration() {
    // 测试意图：没有 generation 的快照不携带任何尝试诊断，公开投影返回空列表而不是 null。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertNull(snapshot.generation());
    assertEquals(List.of(), snapshot.generationFailures());
  }

  @Test
  void batchSnapshotReadsPreserveCursorOrderAndMissSemantics() {
    // 测试意图：批量游标保持输入顺序；完整、祖先增量、head 空增量与未知游标回退都共享同一当前版本。
    HarnessRuntimeTestSupport.ContinuationBaseline baseline = seedContinuationChain(store, true);
    List<UUID> cursors = new ArrayList<>();
    cursors.add(baseline.rootEntryId());
    cursors.add(baseline.turnEndEntryId());
    cursors.add(TestIds.id(9999));
    cursors.add(null);
    cursors.add(baseline.rootEntryId());

    List<ThreadSnapshot> snapshots = runtime.getThreadSnapshots(baseline.threadId(), cursors);

    assertEquals(cursors.size(), snapshots.size());
    assertEquals(4, snapshots.get(0).entrySlice().entries().size());
    assertEquals(baseline.turnEndEntryId(), snapshots.get(0).entrySlice().entries().getLast().id());
    assertEquals(baseline.rootEntryId(), snapshots.get(0).entrySlice().baseEntryId());
    assertTrue(snapshots.get(1).entrySlice().entries().isEmpty());
    assertEquals(baseline.turnEndEntryId(), snapshots.get(1).entrySlice().baseEntryId());
    assertNull(snapshots.get(2).entrySlice().baseEntryId());
    assertEquals(5, snapshots.get(2).entrySlice().entries().size());
    assertNull(snapshots.get(3).entrySlice().baseEntryId());
    assertEquals(snapshots.get(2).entrySlice().entries(), snapshots.get(3).entrySlice().entries());
    assertEquals(snapshots.get(0).entrySlice(), snapshots.get(4).entrySlice());
    assertTrue(
        snapshots.stream()
            .allMatch(snapshot -> snapshot.thread().equals(snapshots.getFirst().thread())));
    assertEquals(List.of(), runtime.getThreadSnapshots(baseline.threadId(), List.of()));
    assertThrows(
        NullPointerException.class, () -> runtime.getThreadSnapshots(baseline.threadId(), null));
  }

  @Test
  void runtimeStatusValuesAreExactlyTheFourPublicStates() {
    // 测试意图：对外运行时状态只有 RUNNING / EXIT_PENDING / WAITING / IDLE 四态，与 executionControl 正交。
    assertEquals(
        Set.of(
            ThreadRuntimeStatus.RUNNING,
            ThreadRuntimeStatus.EXIT_PENDING,
            ThreadRuntimeStatus.WAITING,
            ThreadRuntimeStatus.IDLE),
        Set.of(ThreadRuntimeStatus.values()));
  }

  @Test
  void unconfirmedExecutionProjectsExitPendingRegardlessOfStoppedControl() {
    // 测试意图：已登记但尚未确认退出的具体代次投影 EXIT_PENDING，不因 STOPPED 虚构退出，也不冒充 RUNNING/IDLE。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    markActive(baseline.threadId(), ThreadExecutionControl.STOPPED);
    registerUnconfirmedExecution(baseline.threadId(), TestIds.id(1));
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(1, snapshot.unconfirmedExecutions().size());
    assertEquals(ThreadRuntimeStatus.EXIT_PENDING, snapshot.runtimeStatus());
    assertNull(ThreadSnapshot.evaluateOutcome(snapshot.runtimeStatus(), snapshot.entryState()));
  }

  /** 以固定 Driver 活动投影读取当前 open turn。 */
  private HarnessRuntime runtimeWithActivity(
      HarnessRuntimeTestSupport.TurnBaseline baseline, DriverActivity activity) {
    return runtimeWithState(
        new FakeLockedDriverState(activity, baseline.turnStartEntryId(), null, null, null));
  }

  /** 构造带稳定 generation 投影的 Driver 活动状态。 */
  private HarnessRuntime runtimeWithGeneration(HarnessRuntimeTestSupport.TurnBaseline baseline) {
    GenerationProjection generation =
        new GenerationProjection(
            TestIds.id(700),
            baseline.turnStartEntryId(),
            baseline.turnStartEntryId(),
            GenerationStatus.RUNNING,
            1,
            1,
            List.of(),
            null,
            null,
            T5,
            T5,
            List.of());
    return runtimeWithState(
        new FakeLockedDriverState(
            DriverActivity.ACTIVE, baseline.turnStartEntryId(), null, generation, null));
  }

  private HarnessRuntime runtimeWithState(FakeLockedDriverState state) {
    return runtime(
        store,
        Clock.fixed(T5, ZoneOffset.UTC),
        new FakeAgentDriver().withState(state),
        HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER);
  }

  private static ThreadSnapshot withGeneration(
      ThreadSnapshot base, GenerationProjection generation) {
    return new ThreadSnapshot(
        base.thread(),
        EntryCurrentState.from(fullPath(base)),
        new EntrySlice(null, fullPath(base).entries()),
        base.queuedCommands(),
        generation,
        base.toolSiblings(),
        base.stopReceipts(),
        base.unconfirmedExecutions(),
        base.runtimeStatus(),
        base.activeIdentity(),
        base.jobs());
  }

  @Test
  void turnCountAndToolCallCountCountPathEntriesAccurately() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot base = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(0, EntryPathTestMetrics.from(fullPath(base).entries()).turnCount());
    assertEquals(0, EntryPathTestMetrics.from(fullPath(base).entries()).toolCallCount());
    assertNull(ThreadSnapshot.evaluateOutcome(base.runtimeStatus(), base.entryState()));

    // 1. 已有 tool 调用的真实快照上验证 toolCallCount
    HarnessRuntimeTestSupport.ToolBaseline toolBaseline = seedToolBaseline(store);
    ThreadSnapshot toolActiveSnapshot = runtime.getThreadSnapshot(toolBaseline.threadId());
    assertEquals(
        1, EntryPathTestMetrics.from(fullPath(toolActiveSnapshot).entries()).toolCallCount());

    // 2. 构造一个普通的纯文本已完成回合
    ThreadSnapshot completedSnapshot = completedTurnSnapshot(baseline);
    assertEquals(1, EntryPathTestMetrics.from(fullPath(completedSnapshot).entries()).turnCount());
    assertEquals(ThreadRuntimeStatus.IDLE, completedSnapshot.runtimeStatus());
    assertEquals(
        TurnEndOutcome.COMPLETED,
        ThreadSnapshot.evaluateOutcome(
            completedSnapshot.runtimeStatus(), completedSnapshot.entryState()));
  }

  private ThreadSnapshot completedTurnSnapshot(HarnessRuntimeTestSupport.Baseline baseline) {
    ThreadSnapshot base = runtime.getThreadSnapshot(baseline.threadId());
    UUID turnStartId = UUID.randomUUID();
    UUID userMsgId = UUID.randomUUID();
    UUID assistantMsgId = UUID.randomUUID();
    UUID turnEndId = UUID.randomUUID();
    Entry turnStart =
        turnStartEntry(
            turnStartId, baseline.sessionId(), baseline.rootEntryId(), T5, baseline.threadId());
    Entry userMsg = userMessageEntry(userMsgId, baseline.sessionId(), turnStartId, T5);
    Entry assistantMsg = assistantEntry(assistantMsgId, baseline.sessionId(), userMsgId, T5);
    Entry turnEnd =
        turnEndEntry(turnEndId, baseline.sessionId(), assistantMsgId, T5, turnStartId, false);
    EntryPath completedPath =
        new EntryPath(List.of(fullPath(base).head(), turnStart, userMsg, assistantMsg, turnEnd));
    return new ThreadSnapshot(
        base.thread().advanceHead(turnEndId, T5),
        EntryCurrentState.from(completedPath),
        new EntrySlice(null, completedPath.entries()),
        List.of(),
        null,
        List.of(),
        List.of(),
        List.of(),
        ThreadRuntimeStatus.IDLE,
        null,
        List.of());
  }

  @Test
  void outcomeRequiresActualHeadToBeTurnEnd() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot base = runtime.getThreadSnapshot(baseline.threadId());
    UUID turnStartId = UUID.randomUUID();
    UUID userMsgId = UUID.randomUUID();
    UUID assistantMsgId = UUID.randomUUID();
    UUID turnEndId = UUID.randomUUID();
    UUID settingsId = UUID.randomUUID();
    Entry turnStart =
        turnStartEntry(
            turnStartId, baseline.sessionId(), baseline.rootEntryId(), T5, baseline.threadId());
    Entry userMsg = userMessageEntry(userMsgId, baseline.sessionId(), turnStartId, T5);
    Entry assistantMsg = assistantEntry(assistantMsgId, baseline.sessionId(), userMsgId, T5);
    Entry turnEnd =
        turnEndEntry(turnEndId, baseline.sessionId(), assistantMsgId, T5, turnStartId, false);
    Entry trailingSettings =
        new Entry(
            settingsId,
            baseline.sessionId(),
            turnEndId,
            new SettingsPayload(HarnessRuntimeTestSupport.settings(), UUID.randomUUID()),
            T5);
    EntryPath trailingPath =
        new EntryPath(
            List.of(
                fullPath(base).head(),
                turnStart,
                userMsg,
                assistantMsg,
                turnEnd,
                trailingSettings));
    ThreadSnapshot trailingSnapshot =
        new ThreadSnapshot(
            base.thread().advanceHead(settingsId, T5),
            EntryCurrentState.from(trailingPath),
            new EntrySlice(null, trailingPath.entries()),
            List.of(),
            null,
            List.of(),
            List.of(),
            List.of(),
            ThreadRuntimeStatus.IDLE,
            null,
            List.of());
    assertEquals(ThreadRuntimeStatus.IDLE, trailingSnapshot.runtimeStatus());
    assertNull(
        ThreadSnapshot.evaluateOutcome(
            trailingSnapshot.runtimeStatus(), trailingSnapshot.entryState()));
  }

  @Test
  void snapshotRejectsSliceMismatchingHead() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot base = runtime.getThreadSnapshot(baseline.threadId());
    UUID differentId = UUID.randomUUID();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadSnapshot(
                base.thread(),
                base.entryState(),
                new EntrySlice(differentId, List.of()),
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadSnapshot(
                base.thread(),
                base.entryState(),
                new EntrySlice(null, List.of()),
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
    Entry otherEntry =
        userMessageEntry(differentId, baseline.sessionId(), base.thread().headEntryId(), T5);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadSnapshot(
                base.thread(),
                base.entryState(),
                new EntrySlice(null, List.of(otherEntry)),
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadSnapshot(
                base.thread().advanceHead(differentId, T5),
                base.entryState(),
                base.entrySlice(),
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
  }

  @Test
  void incrementalSliceNotEndingAtHeadIsRejected() {
    // 测试意图：非空增量 slice 必须止于当前 head；止于更早祖先的 slice 不得冒充当前读取位置。
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot base = runtime.getThreadSnapshot(baseline.threadId());
    UUID turnStartId = UUID.randomUUID();
    UUID userMsgId = UUID.randomUUID();
    UUID assistantMsgId = UUID.randomUUID();
    Entry turnStart =
        turnStartEntry(
            turnStartId, baseline.sessionId(), baseline.rootEntryId(), T5, baseline.threadId());
    Entry userMsg = userMessageEntry(userMsgId, baseline.sessionId(), turnStartId, T5);
    Entry assistantMsg = assistantEntry(assistantMsgId, baseline.sessionId(), userMsgId, T5);
    EntryPath path =
        new EntryPath(List.of(fullPath(base).head(), turnStart, userMsg, assistantMsg));
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ThreadSnapshot(
                    base.thread().advanceHead(assistantMsgId, T5),
                    EntryCurrentState.from(path),
                    new EntrySlice(turnStartId, List.of(userMsg)),
                    List.of(),
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    ThreadRuntimeStatus.IDLE,
                    null,
                    List.of()));
    assertTrue(error.getMessage().contains("entry slice must end at the current head"));
  }

  /** Thread version 窄查询只返回 durable version，未知 Thread 返回空而不抛异常。 */
  @Test
  void findThreadVersionReadsOnlyTheDurableVersion() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    long version = runtime.getThreadSnapshot(baseline.threadId()).thread().version();

    assertEquals(Optional.of(version), runtime.findThreadVersion(baseline.threadId()));
    assertEquals(Optional.empty(), runtime.findThreadVersion(new UUID(0L, 0xdeadbeefL)));
  }

  private static EntryPath fullPath(ThreadSnapshot snapshot) {
    return new EntryPath(snapshot.entrySlice().entries());
  }

  /** 为 Thread 登记一个尚未确认退出的具体执行代次（真实退出证据尚未到达）。 */
  private void registerUnconfirmedExecution(UUID threadId, UUID invocationId) {
    ExecutionExitFact fact =
        ExecutionExitFixtures.fact(
            UUID.randomUUID(),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null,
            null,
            ExecutionExitState.UNCONFIRMED,
            T0,
            null,
            null);
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.exits().register(fact);
          return null;
        });
  }

  /** 设置 Thread 的执行控制（种子 fixture 默认 RUNNABLE）。 */
  private void markActive(UUID threadId, ThreadExecutionControl status) {
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          tx.threads()
              .update(
                  new ThreadState(
                      thread.id(),
                      thread.sessionId(),
                      thread.parentThreadId(),
                      thread.headEntryId(),
                      thread.creationRequestHash(),
                      thread.name(),
                      thread.rootThreadId(),
                      thread.yoloEnabledBy(),
                      thread.kind(),
                      thread.constraints(),
                      status,
                      thread.inputThroughSequence(),
                      thread.nextCommandSequence(),
                      thread.version() + 1,
                      thread.createdAt(),
                      T5));
          return null;
        });
  }
}
