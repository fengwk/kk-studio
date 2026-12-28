package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinDriver;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantResponse;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.findJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.requireJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.requireJoinReceipt;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Child;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Ticket;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
        (threadId, rootSessionId, path, preparation, preparationJson) -> {
          TurnStartPayload start = (TurnStartPayload) path.openTurnStart().orElseThrow().payload();
          assertEquals(start.settings(), path.baseSettings());
          return new TurnResolver.Resolved(
              PostgresqlThreadProcessorTestSupport.consistentRequest(path, succeededRequest()));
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
      ThreadState child,
      TurnIdentity identity,
      UUID firstJoin) {}

  private static BranchSettings branchSettings(TurnIdentity identity) {
    return new BranchSettings(
        identity.agent().agentId(),
        BuiltinExecution.of(
            UUID.nameUUIDFromBytes("model".getBytes(StandardCharsets.UTF_8)), "v1"));
  }

  private Delegation runningChild() {
    PostgresqlThreadProcessorTestSupport.AdmittedRoot parent =
        PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(store, runtime, "parent task");
    UUID parentThreadId = parent.threadId();
    UUID parentSessionId = parent.sessionId();
    UUID invocation = UUID.randomUUID();
    ThreadState child =
        SpawnTestSupport.acceptAndJoin(
            runtime,
            new Child(UUID.randomUUID(), UUID.randomUUID(), parentThreadId, prompt("first task")),
            branchSettings(parent.identity()),
            joinRequest(invocation, parentThreadId),
            null);
    assertNotEquals(parentSessionId, child.sessionId());
    assertEquals(parentThreadId, child.parentThreadId());
    processNext(child.id());
    startModel(child.id());
    assertEquals(ThreadRuntimeStatus.RUNNING, snapshot(child.id()).runtimeStatus());
    assertFalse(hasThreadWork(parentThreadId));
    return new Delegation(parentSessionId, parentThreadId, child, parent.identity(), invocation);
  }

  @Test
  void runningChildAppendKeepsIdentityAndGenerationWithoutCreatingAnotherJoin() {
    Delegation delegation = runningChild();
    UUID childId = delegation.child().id();
    ThreadSnapshot running = snapshot(childId);
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            UUID.randomUUID(),
            delegation.parentThreadId(),
            "second task",
            null,
            null,
            childId,
            null,
            "append-call");
    var accepted = runtime.appendSubagentTask(request).orElseThrow();
    assertEquals(delegation.firstJoin(), accepted.jobId());
    ThreadSnapshot queued = snapshot(childId);
    assertEquals(running.generation().generationId(), queued.generation().generationId());
    assertEquals(running.thread().headEntryId(), queued.thread().headEntryId());
    assertEquals(1, queued.queuedCommands().size());
    var input = (UserMessageCommandPayload) queued.queuedCommands().getFirst().payload();
    assertEquals(AgentMessage.user("second task"), input.message());
    assertTrue(input.isAppend());
    assertEquals(running.activeIdentity(), input.identity());
    assertEquals(accepted, runtime.appendSubagentTask(request).orElseThrow());
    assertEquals(1, snapshot(childId).queuedCommands().size());
    assertTrue(findJoin(store, request.invocationId()).isEmpty());
  }

  @Test
  void appliedChildAppendReplaysOriginalReceiptWithoutPayloadComparison() {
    Delegation delegation = runningChild();
    UUID childId = delegation.child().id();
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            UUID.randomUUID(),
            delegation.parentThreadId(),
            "second task",
            null,
            null,
            childId,
            null,
            "append-call");
    var accepted = runtime.appendSubagentTask(request).orElseThrow();
    assertEquals(delegation.firstJoin(), accepted.jobId());
    finishModel(childId, "first answer");
    processNext(childId);
    if (!snapshot(childId).queuedCommands().isEmpty()) {
      processNext(childId);
    }
    assertTrue(snapshot(childId).queuedCommands().isEmpty());
    ThreadCommand applied =
        commands(childId).stream()
            .filter(
                command ->
                    command.type() == ThreadCommandType.USER_MESSAGE
                        && command.state() == ThreadCommandState.APPLIED)
            .findFirst()
            .orElseThrow();
    assertNull(applied.payload());
    var replay = runtime.appendSubagentTask(request).orElseThrow();
    assertEquals(accepted, replay);
    assertEquals(delegation.firstJoin(), replay.jobId());
    int countBefore = commands(childId).size();
    SubagentTaskRequest sameInvocationDifferentPrompt =
        new SubagentTaskRequest(
            request.invocationId(),
            delegation.parentThreadId(),
            "changed task",
            null,
            null,
            childId,
            null,
            "append-call");
    assertEquals(accepted, runtime.appendSubagentTask(sameInvocationDifferentPrompt).orElseThrow());
    assertEquals(countBefore, commands(childId).size());
  }

  @Test
  void stopAndAppendRaceHasExactlyOneLinearization() throws Exception {
    Delegation delegation = runningChild();
    UUID childId = delegation.child().id();
    SubagentTaskRequest append =
        new SubagentTaskRequest(
            UUID.randomUUID(),
            delegation.parentThreadId(),
            "racing append",
            null,
            null,
            childId,
            null,
            "append-call");
    int commandsBefore = commands(childId).size();
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var stopFuture =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                runtime.stopRoot(delegation.parentThreadId());
                return true;
              });
      var appendFuture =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                try {
                  return runtime.appendSubagentTask(append);
                } catch (SubagentTaskRejectedException rejected) {
                  return Optional.<SubagentTaskReceipt>empty();
                }
              });
      stopFuture.get(10, TimeUnit.SECONDS);
      var appended = appendFuture.get(10, TimeUnit.SECONDS);
      List<ThreadCommand> after = commands(childId);
      assertEquals(
          ThreadExecutionControl.STOPPED,
          runtime.findThreadState(childId).orElseThrow().executionControl());
      if (after.size() == commandsBefore + 1) {
        assertTrue(appended.isPresent(), "a committed append must be reported to its caller");
        assertEquals(
            ThreadCommandState.CANCELLED,
            after.get(after.size() - 1).state(),
            "stop must cancel an append that linearized before it");
      } else {
        assertEquals(commandsBefore, after.size(), "losing append must write zero commands");
        assertTrue(appended.isEmpty(), "append rejected after stop must not report a receipt");
      }
    }
  }

  @Test
  void forkDoesNotTakeRunningChildOrItsReceipt() {
    Delegation delegation = runningChild();
    UUID parentId = delegation.parentThreadId();
    UUID childId = delegation.child().id();
    ThreadSnapshot running = snapshot(childId);
    var source = seedThreadBaseline(store);
    UUID idleCut = appendClosedInputTurn(store, source);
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
    SubagentTaskRequest takeover =
        new SubagentTaskRequest(
            stolenJoin,
            forkId,
            "take over old child",
            "test-agent",
            null,
            childId,
            "takeover",
            null);
    SubagentTaskRejectedException rejected =
        assertThrows(
            SubagentTaskRejectedException.class,
            () ->
                runtime.startSubagentTask(
                    new SubagentTaskStart(
                        takeover,
                        snapshot(forkId).thread().headEntryId(),
                        branchSettings(delegation.identity()).agentId(),
                        null,
                        3,
                        3,
                        3,
                        (thread, epoch) ->
                            new UserMessageCommandPayload(
                                AgentMessage.user("take over old child"),
                                delegation.identity(),
                                null,
                                null))));
    assertEquals("subagent thread does not belong to this parent", rejected.getMessage());
    assertTrue(findJoin(store, stolenJoin).isEmpty());
    assertEquals(beforeCommands, commands(childId));
    assertEquals(running, snapshot(childId));
    assertEquals(parentId, requireJoin(store, delegation.firstJoin()).parentThreadId());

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
    ThreadJoin settled = requireJoin(store, delegation.firstJoin());
    assertTrue(settled.matched());
    assertEquals(parentId, settled.parentThreadId());
    assertEquals("child final", requireJoinReceipt(store, settled.invocationId()).report());
    List<ThreadCommand> receipts = notifications(parentId);
    assertEquals(1, receipts.size());
    assertEquals(settled.invocationId(), receipts.getFirst().idempotencyKey());
    assertEquals(settled.deliveryCommandSequence(), receipts.getFirst().sequence());
    assertEquals(
        childId,
        ((NotificationCommandPayload) receipts.getFirst().payload())
            .notification()
            .sourceThreadId());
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

  private static UserMessageCommandPayload prompt(String text) {
    return new UserMessageCommandPayload(AgentMessage.user(text));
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
                  template.serviceTier());
          builtin(store, tx)
              .updateModelInvocation(model.succeed(response, model.streamCheckpoint(), T1));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
          return null;
        });
  }

  private static UUID appendClosedInputTurn(HarnessStore store, Baseline baseline) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          UUID startId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      resolvedTurnStartPayload(baseline.threadId()),
                      T1));
          UUID userId = tx.nextId();
          tx.entries()
              .insert(new Entry(userId, baseline.sessionId(), startId, userMessagePayload(), T2));
          UUID assistantId = tx.nextId();
          tx.entries()
              .insert(new Entry(assistantId, baseline.sessionId(), userId, assistantPayload(), T3));
          UUID endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      baseline.sessionId(),
                      assistantId,
                      new TurnEndPayload(
                          startId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      T4));
          tx.threads().update(thread.advanceHead(endId, T4));
          return endId;
        });
  }
}
