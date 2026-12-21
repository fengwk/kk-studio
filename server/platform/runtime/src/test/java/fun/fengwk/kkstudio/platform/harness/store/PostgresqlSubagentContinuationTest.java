package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinDriver;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantResponse;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Child;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Ticket;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;

/** 真实独立子 Session 的忙时重委派与 fork 回执隔离；只控制 durable 模型状态，不调用外部模型或用 sleep 制造窗口。 */
class PostgresqlSubagentContinuationTest {

  private HarnessStore store;
  private HarnessRuntime runtime;
  private ThreadProcessor processor;
  private ScheduledExecutorService scheduler;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    Clock clock = Clock.fixed(T1, ZoneOffset.UTC);
    TurnResolver resolver =
        (threadId, rootSessionId, path, preparation) -> {
          TurnStartPayload start = (TurnStartPayload) path.openTurnStart().orElseThrow().payload();
          assertEquals(start.settings(), path.baseSettings());
          return new TurnResolver.Resolved(succeededRequest(), 100_000, 16_384);
        };
    DriverRegistry registry = new DriverRegistry(List.of(builtinDriver(store, resolver)));
    runtime = new HarnessRuntime(store, registry, () -> new CompactionConfig(20_000));
    scheduler = Executors.newSingleThreadScheduledExecutor();
    processor =
        new ThreadProcessor(
            store,
            registry,
            new ThreadProcessorConfig(
                () -> Duration.ofSeconds(5), () -> new CompactionConfig(20_000)));
  }

  @AfterEach
  void tearDown() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  private record Delegation(
      UUID parentSessionId,
      UUID parentThreadId,
      AcceptedCommands child,
      TurnIdentity identity,
      UUID firstJoin) {}

  private static BranchSettings branchSettings() {
    return new BranchSettings("agent", BuiltinExecution.of(ModelSelection.model("model", "v1")));
  }

  private Delegation runningChild() {
    PostgresqlThreadProcessorTestSupport.AdmittedRoot parent =
        PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(store, runtime, "parent task");
    UUID parentThreadId = parent.threadId();
    UUID parentSessionId = parent.sessionId();
    UUID invocation = UUID.randomUUID();
    AcceptedCommands child =
        SpawnTestSupport.acceptAndJoin(
            runtime,
            new Child(
                UUID.randomUUID(),
                UUID.randomUUID(),
                parentThreadId,
                List.of(prompt("first task"))),
            branchSettings(),
            joinRequest(invocation, parentThreadId),
            subagentInputPreflight(parent.identity()));
    assertNotEquals(parentSessionId, child.session().id());
    assertEquals(parentThreadId, child.thread().parentThreadId());
    processNext(child.thread().id());
    startModel(child.thread().id());
    assertEquals(ThreadRuntimeStatus.RUNNING, snapshot(child.thread().id()).runtimeStatus());
    assertFalse(hasThreadWork(parentThreadId));
    return new Delegation(parentSessionId, parentThreadId, child, parent.identity(), invocation);
  }

  @Test
  void runningChildQueuesResumeAndBothJoinsDeliverLatestQuiescentFinalExactlyOnce() {
    Delegation delegation = runningChild();
    UUID childId = delegation.child().thread().id();
    UUID parentId = delegation.parentThreadId();
    ThreadSnapshot running = snapshot(childId);
    UUID secondJoin = UUID.randomUUID();
    AcceptCommandsCommand resume = resume(childId, prompt("second task"));
    Ticket request = joinRequest(secondJoin, parentId);
    AcceptedCommands accepted =
        SpawnTestSupport.acceptAndJoin(
            runtime, resume, request, subagentInputPreflight(delegation.identity()));
    assertEquals(2L, accepted.acceptedCommands().getFirst().sequence());
    assertEquals(3L, accepted.acceptedCommands().getLast().sequence());
    ThreadSnapshot queued = snapshot(childId);
    List<ThreadCommand> pendingBatch = queued.queuedCommands();
    assertEquals(2, pendingBatch.size());
    assertEquals(accepted.acceptedCommands(), pendingBatch);
    assertEquals(List.of(2L, 3L), pendingBatch.stream().map(ThreadCommand::sequence).toList());
    BranchSettings settings = running.entryState().baseSettings();
    assertEquals(
        List.of(
            new SetExecutionCommandPayload(settings.execution()),
            new UserMessageCommandPayload(
                AgentMessage.user("second task"),
                delegation.identity(),
                null,
                delegation.identity())),
        pendingBatch.stream().map(ThreadCommand::payload).toList());
    for (ThreadCommand command : pendingBatch) {
      assertEquals(ThreadCommandState.QUEUED, command.state());
    }
    ThreadCommand secondInput = pendingBatch.getLast();
    assertEquals(ThreadCommandType.USER_MESSAGE, secondInput.type());
    assertEquals(
        new UserMessageCommandPayload(
            AgentMessage.user("second task"), delegation.identity(), null, delegation.identity()),
        secondInput.payload());
    assertEquals(
        running.generation().generationId(),
        queued.generation().generationId(),
        "resume must not replace or cancel the running model");
    assertEquals(running.thread().headEntryId(), queued.thread().headEntryId());
    assertEquals(1L, queued.thread().inputThroughSequence());
    assertUnmatchedWithoutReceipts(delegation, secondJoin);

    // 消费忙时 wake 是 no-op；新的 INPUT 必须等原模型 final 被应用后才开始。
    ClaimedWork busyClaim = processNext(childId);
    assertEquals(queued, snapshot(childId));
    assertUnmatchedWithoutReceipts(delegation, secondJoin);
    finishModel(childId, "first final");
    processNext(childId);
    ThreadSnapshot firstFinal = snapshot(childId);
    UUID earlyTerminal = firstFinal.thread().headEntryId();
    assertInstanceOf(TurnEndPayload.class, firstFinal.entryState().head().payload());
    assertEquals(1L, firstFinal.thread().inputThroughSequence());
    assertEquals(pendingBatch, firstFinal.queuedCommands());
    assertUnmatchedWithoutReceipts(delegation, secondJoin);

    // 安全边界先独立应用 SET_*，不创建空回合，也不消耗后续任务输入。
    processNext(childId);
    ThreadSnapshot appliedSettings = snapshot(childId);
    assertEquals(ThreadRuntimeStatus.RUNNING, appliedSettings.runtimeStatus());
    assertInstanceOf(SettingsPayload.class, appliedSettings.entryState().head().payload());
    assertEquals(1L, appliedSettings.thread().inputThroughSequence());
    assertEquals(List.of(secondInput), appliedSettings.queuedCommands());
    assertNull(appliedSettings.generation());
    assertUnmatchedWithoutReceipts(delegation, secondJoin);

    processNext(childId);
    ThreadSnapshot secondTurn = snapshot(childId);
    assertEquals(ThreadRuntimeStatus.RUNNING, secondTurn.runtimeStatus());
    assertEquals(3L, secondTurn.thread().inputThroughSequence());
    assertEquals(settings, secondTurn.entryState().baseSettings());
    assertTrue(secondTurn.queuedCommands().isEmpty());
    assertNotEquals(running.generation().generationId(), secondTurn.generation().generationId());
    assertTrue(
        store
            .transaction(tx -> tx.entries().loadPath(secondTurn.thread().headEntryId()).entries())
            .stream()
            .anyMatch(
                entry ->
                    entry.payload() instanceof MessagePayload message
                        && message.message().equals(AgentMessage.user("second task"))));
    assertUnmatchedWithoutReceipts(delegation, secondJoin);
    startModel(childId);
    finishModel(childId, "second final");
    ClaimedWork finalClaim = processNext(childId);
    ThreadSnapshot latest = snapshot(childId);
    assertEquals(ThreadRuntimeStatus.IDLE, latest.runtimeStatus());

    ThreadJoin first = join(delegation.firstJoin());
    ThreadJoin second = join(secondJoin);
    // 续接在同一父/子对上 supersede 旧未完成 join：旧 join 保留 invocation identity 与源命令，不产生独立交付；
    // busy follow-up 只交付最新一次的一份汇总结果。
    assertFalse(first.matched());
    assertEquals(secondJoin, first.supersededByInvocationId());
    assertTrue(second.matched());
    assertNull(second.supersededByInvocationId());
    assertEquals(1L, first.sourceCommandSequence());
    assertEquals(3L, second.sourceCommandSequence());
    assertNotEquals(earlyTerminal, second.terminalEntryId());
    assertEquals(latest.thread().headEntryId(), second.terminalEntryId());
    assertNotNull(second.finalAnswerEntryId());
    assertTrue(runtime.projectJoinReceipt(first.invocationId()).isEmpty());
    var receipt = runtime.projectJoinReceipt(second.invocationId()).orElseThrow();
    assertEquals(ThreadJoinOutcome.COMPLETED, receipt.outcome());
    assertEquals("second final", receipt.report());
    List<ThreadCommand> deliveries = notifications(parentId);
    assertEquals(1, deliveries.size());
    ThreadCommand delivery = deliveries.getFirst();
    assertEquals(second.invocationId(), delivery.idempotencyKey());
    assertEquals(second.deliveryCommandSequence(), delivery.sequence());
    assertEquals(ThreadCommandState.QUEUED, delivery.state());
    assertEquals(childId, ((NotificationCommandPayload) delivery.payload()).sourceThreadId());
    assertTrue(hasThreadWork(parentId));
    assertEquals(ThreadProcessResult.LOST_OWNERSHIP, processor.process(busyClaim));
    assertEquals(ThreadProcessResult.LOST_OWNERSHIP, processor.process(finalClaim));
    assertTrue(
        SpawnTestSupport.acceptAndJoin(
                runtime, resume, request, subagentInputPreflight(delegation.identity()))
            .replayed());
    assertEquals(deliveries, notifications(parentId));
    assertEquals(first, join(first.invocationId()));
    assertEquals(second, join(second.invocationId()));
  }

  @Test
  void forkDoesNotTakeRunningChildOrItsReceipt() {
    Delegation delegation = runningChild();
    UUID parentId = delegation.parentThreadId();
    UUID childId = delegation.child().thread().id();
    ThreadSnapshot running = snapshot(childId);
    var source = seedThreadBaseline(store);
    UUID idleCut =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime, new StopCommand(source.threadId(), UUID.randomUUID(), 0)))
            .thread()
            .headEntryId();
    UUID forkSessionId = UUID.randomUUID();
    UUID forkThreadId = UUID.randomUUID();
    var fork =
        runtime.createForkedSession(
            forkSessionId,
            forkThreadId,
            "fork",
            source.threadId(),
            idleCut,
            id -> {},
            (id, entries) -> {});
    UUID forkId = fork.id();
    assertEquals(forkSessionId, fork.sessionId());
    assertNotEquals(source.sessionId(), fork.sessionId());
    assertNotEquals(delegation.parentSessionId(), fork.sessionId());
    assertNull(fork.parentThreadId());
    assertEquals(parentId, snapshot(childId).thread().parentThreadId());
    assertEquals(Set.of(parentId, childId), treeIds(parentId));
    assertEquals(Set.of(forkId), treeIds(forkId));
    assertEquals(running, snapshot(childId));
    PostgresqlThreadProcessorTestSupport.submitTurn(
        store, runtime, forkId, snapshot(forkId).thread().headEntryId(), "fork task");

    // 新分支企图为旧 child 添加 Join：direct-parent mismatch 必须在任何新 command/join 写入前拒绝。
    UUID stolenJoin = UUID.randomUUID();
    List<ThreadCommand> beforeCommands = commands(childId);
    IllegalArgumentException rejected =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                SpawnTestSupport.acceptAndJoin(
                    runtime,
                    resume(childId, prompt("take over old child")),
                    joinRequest(stolenJoin, forkId),
                    subagentInputPreflight(delegation.identity())));
    assertEquals("join parent differs from immutable child parent", rejected.getMessage());
    assertTrue(runtime.findJoin(stolenJoin).isEmpty());
    assertEquals(beforeCommands, commands(childId));
    assertEquals(running, snapshot(childId));
    assertEquals(parentId, join(delegation.firstJoin()).parentThreadId());

    // 清掉 fork 自己的输入/wake 后再完成旧 child，区分分支自有工作与回执唤醒。
    processNext(forkId);
    finishModel(forkId, "fork final");
    processNext(forkId);
    ThreadSnapshot forkBefore = snapshot(forkId);
    List<ThreadCommand> forkCommandsBefore = commands(forkId);
    assertFalse(hasThreadWork(forkId));
    assertFalse(hasThreadWork(parentId));
    finishModel(childId, "child final");
    ClaimedWork finalClaim = processNext(childId);
    ThreadJoin settled = join(delegation.firstJoin());
    assertTrue(settled.matched());
    assertEquals(parentId, settled.parentThreadId());
    assertEquals(
        "child final", runtime.projectJoinReceipt(settled.invocationId()).orElseThrow().report());
    List<ThreadCommand> receipts = notifications(parentId);
    assertEquals(1, receipts.size());
    assertEquals(settled.invocationId(), receipts.getFirst().idempotencyKey());
    assertEquals(settled.deliveryCommandSequence(), receipts.getFirst().sequence());
    assertEquals(
        childId, ((NotificationCommandPayload) receipts.getFirst().payload()).sourceThreadId());
    assertTrue(hasThreadWork(parentId));
    assertFalse(hasThreadWork(forkId));
    assertEquals(
        forkBefore, snapshot(forkId), "fork history must not acquire the old child's receipt");
    assertEquals(forkCommandsBefore, commands(forkId));
    assertTrue(notifications(forkId).isEmpty());
    assertEquals(Set.of(parentId, childId), treeIds(parentId));
    assertEquals(Set.of(forkId), treeIds(forkId));
    assertEquals(ThreadProcessResult.LOST_OWNERSHIP, processor.process(finalClaim));
    assertEquals(receipts, notifications(parentId));
  }

  private void assertUnmatchedWithoutReceipts(Delegation delegation, UUID secondJoin) {
    for (UUID invocation : List.of(delegation.firstJoin(), secondJoin)) {
      assertFalse(join(invocation).matched());
      assertTrue(runtime.projectJoinReceipt(invocation).isEmpty());
    }
    assertTrue(notifications(delegation.parentThreadId()).isEmpty());
    assertFalse(hasThreadWork(delegation.parentThreadId()));
  }

  private static NewThreadCommand prompt(String text) {
    return new NewThreadCommand(
        new CustomMessageCommandPayload(AgentMessage.user(text)), UUID.randomUUID());
  }

  private static AcceptancePreflight subagentInputPreflight(TurnIdentity identity) {
    return (session, commands, copiedEntries, settings) -> {
      List<NewThreadCommand> accepted = new ArrayList<>(commands);
      NewThreadCommand draft = accepted.getLast();
      CustomMessageCommandPayload message = (CustomMessageCommandPayload) draft.payload();
      accepted.set(
          accepted.size() - 1,
          draft.withPayload(new UserMessageCommandPayload(message.message(), identity, null)));
      return List.copyOf(accepted);
    };
  }

  private AcceptCommandsCommand resume(UUID childId, NewThreadCommand prompt) {
    ThreadSnapshot snapshot = snapshot(childId);
    ThreadState child = snapshot.thread();
    BranchSettings settings = snapshot.entryState().baseSettings();
    // 与 SubagentTaskRunner.appendCommand 一致：只发送子线程允许的设置，再追加任务输入。
    return new AcceptCommandsCommand(
        new AcceptCommandsTarget.Thread(childId, child.headEntryId(), child.nextCommandSequence()),
        List.of(
            new NewThreadCommand(
                new SetExecutionCommandPayload(settings.execution()), UUID.randomUUID()),
            prompt));
  }

  private Ticket joinRequest(UUID invocation, UUID parentId) {
    return Ticket.task(
        invocation,
        parentId,
        snapshot(parentId).thread().headEntryId(),
        CREATION_REQUEST_HASH,
        "test-agent",
        10,
        3,
        3,
        3);
  }

  private ThreadSnapshot snapshot(UUID threadId) {
    return runtime.getThreadSnapshot(threadId);
  }

  private ThreadJoin join(UUID invocation) {
    return runtime.findJoin(invocation).orElseThrow();
  }

  private List<ThreadCommand> commands(UUID threadId) {
    return store.transaction(tx -> loadCommandsByThread(tx, threadId));
  }

  private List<ThreadCommand> notifications(UUID threadId) {
    return commands(threadId).stream()
        .filter(command -> command.type() == ThreadCommandType.NOTIFICATION)
        .toList();
  }

  private Set<UUID> treeIds(UUID threadId) {
    return runtime.getThreadTree(threadId).stream()
        .map(snapshot -> snapshot.thread().id())
        .collect(Collectors.toSet());
  }

  private boolean hasThreadWork(UUID threadId) {
    return store.<Boolean>transaction(
        tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, threadId)).isPresent());
  }

  private ClaimedWork processNext(UUID expectedThreadId) {
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    assertEquals(expectedThreadId, claim.target().id());
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim));
    return claim;
  }

  private void startModel(UUID threadId) {
    store.transaction(
        tx -> {
          ThreadState thread = ThreadLifecycleCoordinator.lockThreadWithParent(tx, threadId);
          UUID turn =
              tx.entries().loadPath(thread.headEntryId()).openTurnStart().orElseThrow().id();
          ModelInvocation model =
              builtin(store, tx).findModelInvocationByTurn(threadId, turn).orElseThrow();
          assertEquals(ModelInvocationStatus.READY, model.status());
          builtin(store, tx).lockModelInvocation(model.id());
          builtin(store, tx).updateModelInvocation(model.markRunning(T1));
          return null;
        });
  }

  private void finishModel(UUID threadId, String text) {
    if (snapshot(threadId).generation().status() == GenerationStatus.READY) {
      startModel(threadId);
    }
    store.transaction(
        tx -> {
          ThreadState thread = ThreadLifecycleCoordinator.lockThreadWithParent(tx, threadId);
          UUID turn =
              tx.entries().loadPath(thread.headEntryId()).openTurnStart().orElseThrow().id();
          ModelInvocation model =
              builtin(store, tx).findModelInvocationByTurn(threadId, turn).orElseThrow();
          assertEquals(ModelInvocationStatus.RUNNING, model.status());
          builtin(store, tx).lockModelInvocation(model.id());
          ProviderResponse template = assistantResponse();
          ProviderResponse response =
              new ProviderResponse(
                  text,
                  template.thinking(),
                  template.toolCalls(),
                  template.stopReason(),
                  template.usage(),
                  template.requestId(),
                  template.serviceTier(),
                  template.rawUsageJson());
          builtin(store, tx)
              .updateModelInvocation(model.succeed(response, model.streamCheckpoint(), T1));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
          return null;
        });
  }
}
