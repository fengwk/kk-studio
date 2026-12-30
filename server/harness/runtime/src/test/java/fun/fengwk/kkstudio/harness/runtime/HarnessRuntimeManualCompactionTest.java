package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability.DisabledReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionPlanner;
import fun.fengwk.kkstudio.harness.runtime.compaction.Compactions;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SessionFirstThreadLockStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.spi.driver.CompactionResolution;
import fun.fengwk.kkstudio.harness.spi.driver.ManualCompaction;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * HarnessRuntime 压缩入口与运行时结算：显式压缩的可用性/提交事务与自动压缩后的重试。显式用例沿用合成历史与 fake resolver，不证明生产压缩链。
 *
 * <p>用户显式触发的压缩冻结 {@link CompactionTrigger#USER_REQUEST}。已持久 STOPPED 的 Thread
 * 不再一概拒绝，而是只允许这类显式压缩；是否放行由复用 {@code ExecutionActivity.converged} 的退出/子 Join 围栏决定，压缩本身既不恢复执行控制，也不安排父
 * Thread 的 THREAD Work。
 */
class HarnessRuntimeManualCompactionTest {

  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final int CONTEXT_WINDOW = 100_000;
  private static final Long TEST_AGENT_ID = TestIds.id(1010L);
  private static final ModelUsage USAGE =
      new ModelUsage(50_000L, 2L, 0L, 0L, Map.of(), 0L, 50_002L);

  @Test
  void thresholdCompactionDoesNotRepeatWhenInputRetryStillExceedsBudget() {
    Fixture fixture = fixture();
    Long ownerId = seedClosedTurn(fixture, 50_000, 50_000).threadId();
    appendAdmittedCompletedInput(fixture, ownerId, "x".repeat(30_000));
    appendAdmittedCompletedInput(fixture, ownerId, "y".repeat(30_000));
    // 重试窗口收紧，确保 planner 仍有第二个合法切点；不能靠无切点掩盖重复压缩。
    var retry = new TurnResolution.CompactionRequired(20_000);
    fixture.resolver.results.addAll(
        List.of(
            new TurnResolution.CompactionRequired(CONTEXT_WINDOW),
            FakeTurnResolver.compaction(),
            retry,
            FakeTurnResolver.compaction()));
    submitInput(fixture, ownerId, "new input");
    processThread(fixture, ownerId);
    EntryPath firstPath = path(fixture.store, ownerId);
    assertEquals(2, fixture.resolver.calls, "the initial input must trigger compaction planning");
    var first = Compactions.scan(firstPath).getFirst();
    assertEquals(CompactionTrigger.THRESHOLD, first.freezing().trigger());
    completeSummary(fixture, first.freezing().childThreadId(), first.freezing().joinInvocationId());
    processThread(fixture, ownerId);
    // 压缩完成后追加一轮未成功完成的失败重试：仍处于压缩后重试窗口（尚无 COMPLETED 的 INPUT/CONTINUATION），
    // 同时让 planner 在首次压缩回合结束处拥有第二个合法切点，确保由重试窗口而非无切点拦截重复压缩。
    HarnessRuntimeTestSupport.inTransaction(
        fixture.store,
        tx -> {
          ThreadState owner = tx.threads().lock(ownerId).orElseThrow();
          Long failedStart = tx.nextId();
          Long failedUser = tx.nextId();
          Long failedError = tx.nextId();
          Long failedEnd = tx.nextId();
          tx.entries()
              .insert(turnStart(failedStart, owner.sessionId(), owner.headEntryId(), ownerId));
          tx.entries()
              .insert(
                  new Entry(
                      failedUser,
                      owner.sessionId(),
                      failedStart,
                      new MessagePayload(AgentMessage.user("retry input"), null, null),
                      NOW));
          tx.entries()
              .insert(
                  new Entry(
                      failedError,
                      owner.sessionId(),
                      failedUser,
                      new AssistantErrorPayload(
                          new AssistantError("TRANSIENT", "interrupted"), null),
                      NOW));
          tx.entries()
              .insert(
                  new Entry(
                      failedEnd,
                      owner.sessionId(),
                      failedError,
                      new TurnEndPayload(
                          failedStart, TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED),
                      NOW));
          tx.threads().update(owner.advanceHead(failedEnd, NOW));
        });
    EntryPath compacted = path(fixture.store, ownerId);
    assertTrue(Compactions.latestComplete(compacted).isPresent());
    assertTrue(
        new CompactionPlanner(new CompactionConfig(20_000))
            .prepare(compacted, CompactionTrigger.THRESHOLD, retry.conversationContextWindow())
            .isPresent());

    processThread(fixture, ownerId);
    EntryPath failed = path(fixture.store, ownerId);
    assertEquals(1, Compactions.scan(failed).size());
    assertEquals(
        List.of(first.freezing().childThreadId()),
        fixture.store.transaction(
            tx -> tx.threads().listChildren(ownerId).stream().map(ThreadState::id).toList()));
    TurnEndPayload end = (TurnEndPayload) failed.head().payload();
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertEquals(
        TurnStartReason.INPUT,
        ((TurnStartPayload) entry(failed, end.turnStartEntryId()).payload()).reason());
    assertEquals(
        "CONTEXT_LIMIT",
        ((AssistantErrorPayload) entry(failed, failed.head().parentEntryId()).payload())
            .error()
            .code());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, ownerId)));
    assertEquals(3, fixture.resolver.calls);
  }

  private static ClaimedWork claimThread(InMemoryHarnessStore store, Long threadId) {
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    assertEquals(threadId, claim.target().id());
    return claim;
  }

  private static void processThread(Fixture fixture, Long threadId) {
    assertEquals(
        ThreadProcessResult.COMPLETED,
        fixture.processor.process(claimThread(fixture.store, threadId)));
  }

  private static void submitInput(Fixture fixture, Long threadId, String text) {
    fixture.runtime.submitTurn(
        turnCommand(fixture, threadId, userMessage(text)), AcceptancePreflight.IDENTITY);
  }

  /**
   * Admits test input through Runtime, then closes its synthetic fixture turn using that admission
   * identity.
   */
  private static void appendAdmittedCompletedInput(Fixture fixture, Long threadId, String text) {
    appendAdmittedCompletedInput(fixture, threadId, text, "summary");
  }

  private static void appendAdmittedCompletedInput(
      Fixture fixture, Long threadId, String text, String assistantText) {
    appendAdmittedCompletedInput(fixture, threadId, userMessage(text), assistantText);
  }

  private static void appendAdmittedCompletedInput(
      Fixture fixture, Long threadId, AgentMessage message, String assistantText) {
    TurnCommand.Start command = turnCommand(fixture, threadId, message);
    var receipt = fixture.runtime.submitTurn(command, AcceptancePreflight.IDENTITY);
    HarnessRuntimeTestSupport.inTransaction(
        fixture.store,
        tx -> {
          ThreadState owner = tx.threads().lock(threadId).orElseThrow();
          ThreadCommand source =
              tx.commands().loadQueued(threadId).stream()
                  .filter(candidate -> candidate.idempotencyKey().equals(command.idempotencyKey()))
                  .findFirst()
                  .orElseThrow();
          UserMessageCommandPayload input = (UserMessageCommandPayload) source.payload();
          TurnIdentity identity = input.identity();
          assertNotNull(identity);
          assertEquals(TEST_AGENT_ID, identity.agent().agentId());
          assertEquals(receipt.controlId(), identity.controlId());
          Long start = tx.nextId();
          Long user = tx.nextId();
          Long answer = tx.nextId();
          Long end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      owner.sessionId(),
                      owner.headEntryId(),
                      new TurnStartPayload(
                          TurnStartReason.INPUT, input.settings(), owner.id(), identity),
                      NOW));
          tx.entries().insert(message(user, owner.sessionId(), start, input.message(), null));
          tx.entries()
              .insert(
                  message(
                      answer,
                      owner.sessionId(),
                      user,
                      assistantMessage(assistantText),
                      metadata()));
          tx.entries().insert(turnEnd(end, owner.sessionId(), answer, start));
          tx.commands().update(List.of(source.markApplied(start)));
          tx.threads()
              .update(owner.advanceHeadAndInputThroughSequence(end, source.sequence(), NOW));
        });
    ClaimedWork claim = claimThread(fixture.store, threadId);
    HarnessRuntimeTestSupport.inTransaction(
        fixture.store,
        tx -> {
          tx.work().lockClaimed(claim);
          tx.work().complete(claim);
        });
  }

  private static TurnCommand.Start turnCommand(
      Fixture fixture, Long threadId, AgentMessage message) {
    ThreadState thread = thread(fixture.store, threadId);
    Long actorId = TestIds.id(25001L);
    Long agentId = TEST_AGENT_ID;
    TestTurnInputs inputs = new TestTurnInputs(actorId);
    return new TurnCommand.Start(
        threadId,
        actorId,
        UUID.randomUUID(),
        thread.headEntryId(),
        null,
        message,
        inputs.agent(agentId, null),
        inputs.placement(thread.sessionId()),
        TestIds.id(999L));
  }

  /** 在模型边界注入成功摘要，仍由真实 Join 交付与 ThreadProcessor 结算父回合。 */
  private static void completeSummary(Fixture fixture, Long childId, Long joinId) {
    completeSummary(fixture, childId, joinId, "summary");
  }

  private static void completeSummary(Fixture fixture, Long childId, Long joinId, String summary) {
    ClaimedWork claim = claimThread(fixture.store, childId);
    HarnessRuntimeTestSupport.inTransaction(
        fixture.store,
        tx -> {
          ExecutionExitLedger.lockAncestorChain(tx, childId);
          ThreadState child = tx.threads().lock(childId).orElseThrow();
          ThreadJoin join = tx.joins().find(joinId).orElseThrow();
          ThreadCommand source = tx.commands().loadQueued(childId).getFirst();
          assertEquals(join.sourceCommandSequence(), source.sequence());
          var prompt = (CustomMessageCommandPayload) source.payload();
          Long answer = appendCompletedInput(tx, child, prompt.message(), source, summary);
          ThreadState done = tx.threads().lock(childId).orElseThrow();
          ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
              tx,
              done,
              done.headEntryId(),
              answer,
              NOW,
              false,
              new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
          tx.work().lockClaimed(claim);
          tx.work().complete(claim);
        });
  }

  private static Long appendCompletedInput(
      HarnessStore.Transaction tx,
      ThreadState thread,
      AgentMessage input,
      ThreadCommand source,
      String summary) {
    Long sid = thread.sessionId();
    Long start = tx.nextId();
    Long user = tx.nextId();
    Long answer = tx.nextId();
    Long end = tx.nextId();
    if (source == null) {
      tx.entries().insert(turnStart(start, sid, thread.headEntryId(), thread.id()));
      tx.entries().insert(message(user, sid, start, input, null));
    } else {
      var settings = tx.entries().loadBranchSettings(thread.headEntryId());
      tx.entries()
          .insert(
              new Entry(
                  start,
                  sid,
                  thread.headEntryId(),
                  new TurnStartPayload(
                      TurnStartReason.COMPACTION_BRANCH_INPUT, settings, thread.id(), null),
                  NOW));
      tx.entries().insert(new Entry(user, sid, start, new CustomMessagePayload(input), NOW));
    }
    tx.entries().insert(message(answer, sid, user, assistantMessage(summary), metadata()));
    tx.entries().insert(turnEnd(end, sid, answer, start));
    if (source == null) {
      tx.threads().update(thread.advanceHead(end, NOW));
    } else {
      tx.commands().update(List.of(source.markApplied(start)));
      tx.threads().update(thread.advanceHeadAndInputThroughSequence(end, source.sequence(), NOW));
    }
    return answer;
  }

  @Test
  void availabilityUsesTheCompactionCutRuleAndRejectsBusyThreads() {
    // 小历史没有越过 keepRecent，cut 落在 ROOT：没有可摘要前缀，稳定返回 NOTHING_TO_COMPACT。
    Fixture smallFixture = fixture();
    ClosedTurnBaseline small = seedSmallClosedTurn(smallFixture);
    ManualCompactionAvailability smallAvailability =
        smallFixture.runtime.manualCompactionAvailability(
            manualCommand(smallFixture, small.threadId()));
    assertFalse(smallAvailability.available());
    assertEquals(
        ManualCompactionAvailability.DisabledReason.NOTHING_TO_COMPACT,
        smallAvailability.disabledReason());

    Fixture busyFixture = fixture();
    HarnessRuntimeTestSupport.TurnBaseline busy =
        HarnessRuntimeTestSupport.seedOpenTurn(busyFixture.store);
    ManualCompactionAvailability busyAvailability =
        busyFixture.runtime.manualCompactionAvailability(
            manualCommand(busyFixture, busy.threadId()));
    assertFalse(busyAvailability.available());
    assertEquals(
        ManualCompactionAvailability.DisabledReason.THREAD_BUSY, busyAvailability.disabledReason());
  }

  @Test
  void settledNativeCompactionUsesDriverAvailabilityAndCommitsOnTheSameThread() {
    // Exercise the native driver SPI at a settled head, without requiring a native host process.
    Fixture fixture = nativeFixture();
    CompactThreadCommand.Idle command = settledNativeCommand(fixture);
    Long threadId = command.threadId();
    ThreadState before = thread(fixture.store, threadId);
    var notResumable = ManualCompactionAvailability.disabled(DisabledReason.NO_RESOLVED_CONTEXT);
    doReturn(notResumable, ManualCompactionAvailability.enabled())
        .when(fixture.driver)
        .nativeCompactionAvailability(
            eq(command),
            eq(before),
            argThat(history -> history.head().id().equals(before.headEntryId())),
            any());

    assertEquals(notResumable, fixture.runtime.manualCompactionAvailability(command));
    assertEquals(
        ManualCompactionAvailability.enabled(),
        fixture.runtime.manualCompactionAvailability(command));
    assertEquals(before, thread(fixture.store, threadId));
    assertEquals(0, fixture.resolver.calls, "availability must not resolve a turn");

    var accepted = mock(TurnResolution.Accepted.class);
    when(accepted.install(any(), eq(threadId), any(), any())).thenReturn(List.of());
    doAnswer(
            call -> {
              EntryPath candidate = call.getArgument(2);
              assertEquals(before.headEntryId(), candidate.head().parentEntryId());
              var start = (CompactionStartPayload) candidate.head().payload();
              assertEquals(CompactionStart.nativeRequest(), start.compaction());
              assertEquals(command.agent(), start.identity().agent());
              return accepted;
            })
        .when(fixture.driver)
        .resolveCompaction(eq(before.sessionId()), eq(before), any(), isNull(), any());

    CompactThreadResult result = fixture.runtime.compactThread(command);

    Entry head = path(fixture.store, threadId).head();
    var start = (CompactionStartPayload) head.payload();
    assertEquals(EntryType.COMPACTION_START, head.payload().type());
    assertEquals(result.compactionStartEntryId(), head.id());
    assertEquals(before.version() + 1, thread(fixture.store, threadId).version());
    assertEquals(threadId, start.ownerThreadId());
    assertEquals(CompactionStart.nativeRequest(), start.compaction());
    assertEquals(
        new TurnIdentity(
            result.controlId(),
            command.actorId(),
            TestIds.id(999L),
            command.agent(),
            command.placement(),
            List.of(),
            0),
        start.identity());
    assertNull(result.childThreadId());
    verify(accepted).install(any(), eq(threadId), eq(head.id()), eq(head.id()));
    assertEquals(
        List.of(result.thread()), fixture.runtime.listThreadsBySession(before.sessionId()));
  }

  @Test
  void nativeCompactionRejectsSummaryResolutionWithoutChangingTheThread() {
    // A summary resolution cannot be installed for a native request, even though it is otherwise
    // valid.
    Fixture fixture = nativeFixture();
    CompactThreadCommand.Idle command = settledNativeCommand(fixture);
    ThreadState before = thread(fixture.store, command.threadId());
    fixture.resolver.results.add(FakeTurnResolver.compaction());

    var failure =
        assertThrows(IllegalStateException.class, () -> fixture.runtime.compactThread(command));

    assertEquals("Driver returned an invalid resolution for IDLE_NATIVE", failure.getMessage());
    assertEquals(1, fixture.resolver.calls);
    assertEquals(before, thread(fixture.store, command.threadId()));
    assertEquals(List.of(before), fixture.runtime.listThreadsBySession(before.sessionId()));
  }

  @Test
  void activeCompactionIsUnsupportedEvenForTheAuthorizedActor() {
    // Admit a real active target; idle admission of the same thread must still report busy.
    var reads = new ActivityReadStore();
    Fixture fixture = fixture(reads, reads);
    Long threadId = HarnessRuntimeTestSupport.seedBaseline(fixture.store).threadId();
    submitInput(fixture, threadId, "active input");
    ThreadState before = thread(fixture.store, threadId);
    TurnIdentity active = fixture.runtime.findActiveThreadTurn(threadId).orElseThrow();
    var command =
        new CompactThreadCommand.Active(threadId, active.actorId(), active.controlId(), active);

    assertEquals(
        ManualCompactionAvailability.disabled(DisabledReason.THREAD_BUSY),
        fixture.runtime.manualCompactionAvailability(manualCommand(fixture, threadId)));
    reads.paths = 0;
    assertEquals(
        ManualCompactionAvailability.disabled(DisabledReason.EXECUTION_UNSUPPORTED),
        fixture.runtime.manualCompactionAvailability(command));
    int availabilityPaths = reads.paths;
    reads.paths = 0;
    var failure = assertThrows(DomainException.class, () -> fixture.runtime.compactThread(command));
    assertEquals(List.of(0, 0), List.of(availabilityPaths, reads.paths));
    assertEquals(DomainErrorCode.CONFLICT, failure.code());
    assertEquals(HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE.name(), failure.reason());
    assertEquals(DisabledReason.EXECUTION_UNSUPPORTED.name(), failure.getMessage());
    assertEquals(before, thread(fixture.store, threadId));
    assertEquals(active, fixture.runtime.findActiveThreadTurn(threadId).orElseThrow());
    assertEquals(0, fixture.resolver.calls);
  }

  @Test
  void rejectedInputStillUsesCurrentAgentContextForCompactionAvailability() {
    Fixture fixture = fixture();
    Long threadId = HarnessRuntimeTestSupport.seedBaseline(fixture.store).threadId();
    fixture.resolver.results.add(rejection());
    submitInput(fixture, threadId, "rejected input");
    processThread(fixture, threadId);

    assertEquals(
        ManualCompactionAvailability.disabled(DisabledReason.NOTHING_TO_COMPACT),
        fixture.runtime.manualCompactionAvailability(manualCommand(fixture, threadId)));
    assertEquals(1, fixture.resolver.calls);
  }

  @Test
  void rejectedBranchInputUsesCurrentAgentContextWithoutBorrowingSourceSnapshot() {
    Fixture fixture = fixture();
    ClosedTurnBaseline source = seedSmallClosedTurn(fixture);
    Long branchId = TestIds.id(25002L);
    ThreadState sourceThread = thread(fixture.store, source.threadId());
    Long actorId = TestIds.id(25003L);
    TestTurnInputs inputs = new TestTurnInputs(actorId);
    OpeningTurn firstTurn =
        new OpeningTurn(
            actorId,
            UUID.randomUUID(),
            null,
            userMessage("rejected branch input"),
            inputs.agent(TEST_AGENT_ID, null),
            inputs.placement(sourceThread.sessionId()),
            TestIds.id(999L));
    fixture.resolver.results.add(rejection());
    fixture.runtime.createExecutionBranch(
        source.threadId(),
        null,
        source.turnEndEntryId(),
        branchId,
        "branch",
        firstTurn,
        AcceptancePreflight.IDENTITY);
    processThread(fixture, branchId);

    assertEquals(
        ManualCompactionAvailability.disabled(DisabledReason.NOTHING_TO_COMPACT),
        fixture.runtime.manualCompactionAvailability(manualCommand(fixture, branchId)));
    assertEquals(1, fixture.resolver.calls);
  }

  @Test
  void manualCompactionRejectsAnAgentThatDoesNotMatchTheLatestOwnedTurn() {
    // Keep the head and driver valid so that only the frozen agent can cause the conflict.
    Fixture fixture = fixture();
    Long threadId = seedCompactionReadyClosedTurn(fixture).threadId();
    var valid = manualCommand(fixture, threadId);
    var wrongAgent =
        new TurnIdentity.AgentRef(
            TestIds.id(25004L), valid.agent().ownerId(), valid.agent().driverId());
    var command =
        new CompactThreadCommand.Idle(
            threadId,
            valid.actorId(),
            valid.expectedHeadEntryId(),
            wrongAgent,
            valid.placement(),
            valid.spaceId(),
            null);
    ThreadState before = thread(fixture.store, threadId);

    var failure = assertThrows(DomainException.class, () -> fixture.runtime.compactThread(command));

    assertEquals(DomainErrorCode.CONFLICT, failure.code());
    assertEquals(HarnessConflictReason.TURN_HEAD_CHANGED.name(), failure.reason());
    assertEquals("thread Agent changed", failure.getMessage());
    assertEquals(before, thread(fixture.store, threadId));
    assertEquals(0, fixture.resolver.calls);
  }

  @Test
  void compactThreadCommitsUserRequestTurnAndModelWorkWithoutMailboxCommand() {
    // Runtime 同步提交 TURN_START 和摘要子执行；父线程不消费邮箱，也不创建模型调用。
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);
    fixture.resolver.autoConsistent = true;
    assertTrue(
        fixture
            .runtime
            .manualCompactionAvailability(manualCommand(fixture, baseline.threadId()))
            .available());

    CompactThreadResult result =
        fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId()));

    assertEquals(baseline.version() + 1, result.thread().version());
    assertNotNull(result.childThreadId());
    EntryPath path = path(fixture.store, baseline.threadId());
    CompactionStartPayload start = (CompactionStartPayload) path.head().payload();
    assertEquals(result.compactionStartEntryId(), path.head().id());
    assertEquals(CompactionTrigger.USER_REQUEST, start.compaction().trigger());
    assertNotNull(
        work(fixture.store, new WorkTarget(WorkTargetType.THREAD, result.childThreadId())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  /** 存储夹具回归：验证手动/阈值切点可以读取先前合成的摘要结果；fake resolver 生命周期检查不证明生产模型压缩链。 */
  @Test
  void secondCompactionSpawnsChildBranchSeeingPreviousSummaryForManualAndThresholdTriggers() {
    for (boolean manual : List.of(true, false)) {
      Fixture fixture = fixture();
      Long ownerId = seedClosedTurn(fixture, 50_000, 50_000).threadId();
      Long turnAEndId = path(fixture.store, ownerId).entries().get(4).id();
      appendAdmittedCompletedInput(fixture, ownerId, "c".repeat(40_000));

      // 首次压缩切在回合 A 之后（保留回合 B、C）。
      fixture.resolver.results.add(FakeTurnResolver.compaction());
      CompactThreadResult firstResult =
          fixture.runtime.compactThread(manualCommand(fixture, ownerId));
      var firstTurn = Compactions.scan(path(fixture.store, ownerId)).getFirst();
      assertEquals(turnAEndId, firstTurn.freezing().cutEntryId());
      completeSummary(
          fixture, firstResult.childThreadId(), firstTurn.freezing().joinInvocationId());
      processThread(fixture, ownerId);
      EntryPath afterFirstCompaction = path(fixture.store, ownerId);
      Long firstCompactionEndId = afterFirstCompaction.head().id();

      // 新增回合 D 后发起二次压缩。
      appendAdmittedCompletedInput(fixture, ownerId, "d".repeat(40_000));

      Long secondChildId;
      if (manual) {
        fixture.resolver.results.add(FakeTurnResolver.compaction());
        CompactThreadResult secondResult =
            fixture.runtime.compactThread(manualCommand(fixture, ownerId));
        secondChildId = secondResult.childThreadId();
      } else {
        fixture.resolver.results.addAll(
            List.of(
                new TurnResolution.CompactionRequired(CONTEXT_WINDOW),
                FakeTurnResolver.compaction()));
        submitInput(fixture, ownerId, "turn E");
        processThread(fixture, ownerId);
        secondChildId =
            Compactions.scan(path(fixture.store, ownerId)).getLast().freezing().childThreadId();
      }

      var secondTurn = Compactions.scan(path(fixture.store, ownerId)).getLast();
      assertEquals(firstCompactionEndId, secondTurn.freezing().cutEntryId());
      EntryPath childPath = path(fixture.store, secondChildId);
      assertEquals(
          "summary", Compactions.latestComplete(childPath).orElseThrow().result().summaryText());
    }
  }

  @Test
  void forkAfterEachManualCompactionKeepsOnlyCutDependenciesAndEffectiveMessages() {
    Fixture fixture = fixture();
    Long owner = seedClosedTurn(fixture, 50_000, 50_000).threadId();
    var original = messages(path(fixture.store, owner).entries());
    var attachment = ResourceMessageContent.media(UUID.randomUUID(), "kept.png");
    var c =
        new AgentMessage(
            AgentMessageRole.USER, List.of(new TextMessageContent("c".repeat(40_000)), attachment));
    var d =
        new AgentMessage(
            AgentMessageRole.USER, List.of(new TextMessageContent("d".repeat(40_000)), attachment));
    appendAdmittedCompletedInput(fixture, owner, c, "answer C");
    Long expectedCut = path(fixture.store, owner).entries().get(4).id();
    for (int round = 1; round <= 2; round++) {
      fixture.resolver.results.add(FakeTurnResolver.compaction());
      var result = fixture.runtime.compactThread(manualCommand(fixture, owner));
      var frozen = Compactions.scan(path(fixture.store, owner)).getLast().freezing();
      assertEquals(expectedCut, frozen.cutEntryId());
      completeSummary(
          fixture, result.childThreadId(), frozen.joinInvocationId(), "summary " + round);
      processThread(fixture, owner);
      expectedCut = path(fixture.store, owner).head().id();
      if (round == 1) {
        appendAdmittedCompletedInput(fixture, owner, d, "answer D");
      } else {
        appendAdmittedCompletedInput(fixture, owner, "E", "answer E");
      }
      EntryPath source = path(fixture.store, owner);
      Long session = fixture.store.nextId();
      Long target = fixture.store.nextId();
      var failure =
          assertThrows(
              IllegalStateException.class,
              () ->
                  fixture.runtime.createForkedSession(
                      session,
                      target,
                      "fork",
                      owner,
                      source.head().id(),
                      ignored -> {},
                      (id, entries) -> {
                        throw new IllegalStateException("retain failed");
                      }));
      assertEquals("retain failed", failure.getMessage());
      assertTrue(fixture.runtime.findThreadSessionId(target).isEmpty());
      int expectedAttachments = round == 1 ? 2 : 1;
      fixture.runtime.createForkedSession(
          session,
          target,
          "fork",
          owner,
          source.head().id(),
          ignored -> {},
          (id, entries) ->
              assertEquals(
                  expectedAttachments,
                  messages(entries).stream()
                      .flatMap(m -> m.contents().stream())
                      .filter(attachment::equals)
                      .count()));
      EntryPath fork = path(fixture.store, target);
      var turns = Compactions.scan(fork);
      assertEquals(round, turns.size());
      Long cut = fork.entries().get(4).id();
      for (int i = 0; i < turns.size(); i++) {
        var turn = turns.get(i);
        assertTrue(turn.complete());
        assertEquals("summary " + (i + 1), turn.result().summaryText());
        assertEquals(cut, turn.freezing().cutEntryId());
        assertNull(turn.freezing().childThreadId());
        assertNull(turn.freezing().joinInvocationId());
        cut = fork.entries().get(turn.endIndex()).id();
      }
      for (Entry entry : fork.entries()) {
        assertTrue(source.entries().stream().noneMatch(old -> old.id().equals(entry.id())));
        if (entry.payload() instanceof TurnStartPayload start) {
          assertNull(start.identity());
        }
      }
      assertEquals(
          round == 1
              ? messages(source.entries())
              : List.of(
                  original.get(0),
                  original.get(1),
                  d,
                  assistantMessage("answer D"),
                  userMessage("E"),
                  assistantMessage("answer E")),
          messages(fork.entries()));
    }
  }

  private static List<AgentMessage> messages(List<Entry> entries) {
    return entries.stream()
        .map(Entry::payload)
        .filter(MessagePayload.class::isInstance)
        .map(MessagePayload.class::cast)
        .map(MessagePayload::message)
        .toList();
  }

  @Test
  void compactThreadLocksSessionBeforeThread() {
    // availability 与单事务 compact 均经过守卫，防止 Entry 外键锁与 Session 深删除形成 Thread -> Session 逆序。
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Set<Long> lockedThreads = new HashSet<>();
    Fixture fixture = fixture(store, SessionFirstThreadLockStore.wrap(store, lockedThreads));
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);
    fixture.resolver.autoConsistent = true;

    CompactThreadResult result =
        fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId()));

    assertNotNull(result.childThreadId());
    assertEquals(Set.of(baseline.threadId()), lockedThreads);
  }

  @Test
  void compactThreadUsesHeadAndAvailabilityConflicts() {
    Fixture staleFixture = fixture();
    ClosedTurnBaseline stale = seedCompactionReadyClosedTurn(staleFixture);
    DomainException staleError =
        assertThrows(
            DomainException.class,
            () ->
                staleFixture.runtime.compactThread(
                    manualCommand(staleFixture, stale.threadId(), TestIds.id(25007L))));
    assertEquals(DomainErrorCode.CONFLICT, staleError.code());
    assertEquals(HarnessConflictReason.TURN_HEAD_CHANGED.name(), staleError.reason());
    assertEquals(9, path(staleFixture.store, stale.threadId()).entries().size());

    Fixture busyFixture = fixture();
    HarnessRuntimeTestSupport.TurnBaseline busy =
        HarnessRuntimeTestSupport.seedOpenTurn(busyFixture.store);
    DomainException busyError =
        assertThrows(
            DomainException.class,
            () -> busyFixture.runtime.compactThread(manualCommand(busyFixture, busy.threadId())));
    assertEquals(DomainErrorCode.CONFLICT, busyError.code());
    assertEquals(HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE.name(), busyError.reason());
  }

  @Test
  void deterministicResolverRejectionIsUnavailableWithoutWritingHistory() {
    // 确定性不可用不制造失败历史：拒绝必须在存储边界回滚，Thread/head/Entry/child 均保持原样。
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);
    fixture.resolver.results.add(
        new TurnResolution.Rejected(new AssistantError("CONFIG_ERROR", "model unavailable")));
    int originalEntryCount = path(fixture.store, baseline.threadId()).entries().size();

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId())));

    assertEquals(DomainErrorCode.CONFLICT, rejected.code());
    assertEquals(HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE.name(), rejected.reason());
    assertEquals(1, fixture.resolver.calls);
    assertUnchanged(
        fixture,
        baseline.threadId(),
        baseline.turnEndEntryId(),
        baseline.version(),
        originalEntryCount);
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  @Test
  void threadMustExistForAvailabilityAndCompact() {
    // Thread 不存在时，availability 与 compact 都由根控制面确定性返回 NotFound。
    Fixture fixture = fixture();
    Long missing = TestIds.id(25008L);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> fixture.runtime.manualCompactionAvailability(manualCommand(fixture, missing)))
            .code());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> fixture.runtime.compactThread(manualCommand(fixture, missing)))
            .code());
  }

  /**
   * 已确认退出的 STOPPED Thread 只允许显式压缩：用户触发冻结 USER_REQUEST，摘要子执行照常启动，而被压缩的 Thread 保持 STOPPED、不被安排自己的
   * THREAD Work。
   */
  @Test
  void compactThreadOnStoppedThreadFreezesUserRequestAndKeepsStop() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedStoppedCompactionReadyClosedTurn(fixture);
    fixture.resolver.autoConsistent = true;
    ThreadState stopped = thread(fixture.store, baseline.threadId());
    assertEquals(ThreadExecutionControl.STOPPED, stopped.executionControl());
    assertTrue(
        fixture
            .runtime
            .manualCompactionAvailability(manualCommand(fixture, baseline.threadId()))
            .available(),
        "STOPPED thread with converged exit and joins still accepts an explicit compaction");
    assertEquals(0, fixture.resolver.calls, "availability must not resolve the manual plan");

    CompactThreadResult result =
        fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId()));

    // 显式压缩只写摘要 turn：执行控制保持 STOPPED，version 只按本次 turn 提交推进一次。
    assertEquals(ThreadExecutionControl.STOPPED, result.thread().executionControl());
    assertEquals(stopped.version() + 1, result.thread().version());
    assertNotNull(result.childThreadId());
    EntryPath path = path(fixture.store, baseline.threadId());
    CompactionStartPayload start = (CompactionStartPayload) path.head().payload();
    assertTrue(path.openTurnStart().isEmpty());
    assertEquals(result.compactionStartEntryId(), path.head().id());
    assertEquals(CompactionTrigger.USER_REQUEST, start.compaction().trigger());
    assertEquals(result.childThreadId(), start.compaction().childThreadId());
    assertEquals(1, fixture.resolver.calls, "only the submitted compaction resolves its plan");

    // 只有压缩子拿到执行 Work：STOPPED Thread 不会被再次催醒执行模型。
    assertNotNull(
        work(fixture.store, new WorkTarget(WorkTargetType.THREAD, result.childThreadId())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));

    // owner 票据仍然 open，并由当前 open 的 USER_REQUEST 压缩 turn 冻结的 invocation identity 标识。
    List<ThreadJoin> childJoins = joins(fixture.store, result.childThreadId());
    assertEquals(1, childJoins.size());
    ThreadJoin join = childJoins.getFirst();
    assertEquals(JoinDelivery.SETTLE_OWNER_TURN, join.delivery());
    assertEquals(baseline.threadId(), join.parentThreadId());
    assertEquals(start.compaction().joinInvocationId(), join.invocationId());
    assertFalse(join.matched());
  }

  /**
   * STOPPED 上的显式压缩复用 {@code ExecutionActivity.converged} 的真实退出围栏：退出证据未确认前必须在 resolve
   * 与任何写入之前拒绝，证据落账后同一 Thread 立即可压缩且仍保持 STOPPED。
   */
  @Test
  void stoppedThreadFenceRejectsManualCompactionUntilExitIsConfirmed() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedStoppedCompactionReadyClosedTurn(fixture);
    fixture.resolver.autoConsistent = true;
    ExecutionExitFact pendingExit = seedUnconfirmedDriverExit(fixture.store, baseline.threadId());
    ThreadState stopped = thread(fixture.store, baseline.threadId());
    assertEquals(ThreadExecutionControl.STOPPED, stopped.executionControl());

    EntryPath stoppedPath = path(fixture.store, baseline.threadId());
    Long stoppedHeadId = stoppedPath.head().id();
    long stoppedVersion = stopped.version();
    int stoppedEntryCount = stoppedPath.entries().size();

    ManualCompactionAvailability fenced =
        fixture.runtime.manualCompactionAvailability(manualCommand(fixture, baseline.threadId()));
    assertFalse(fenced.available());
    assertEquals(
        ManualCompactionAvailability.DisabledReason.THREAD_STOPPED, fenced.disabledReason());

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId())));
    assertEquals(DomainErrorCode.CONFLICT, rejected.code());
    assertEquals(HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE.name(), rejected.reason());
    assertEquals(0, fixture.resolver.calls, "unconfirmed exit must be rejected before resolve");
    assertUnchanged(fixture, baseline.threadId(), stoppedHeadId, stoppedVersion, stoppedEntryCount);

    // 真实退出证据落账后围栏开放：显式压缩可提交，但不把 Thread 恢复为 RUNNABLE。
    confirmExit(fixture.store, pendingExit);
    assertTrue(
        fixture
            .runtime
            .manualCompactionAvailability(manualCommand(fixture, baseline.threadId()))
            .available());
    assertEquals(0, fixture.resolver.calls, "availability must not resolve the manual plan");
    CompactThreadResult result =
        fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId()));
    assertEquals(ThreadExecutionControl.STOPPED, result.thread().executionControl());
    assertEquals(1, fixture.resolver.calls, "only the submitted compaction resolves its plan");
    CompactionStartPayload start =
        (CompactionStartPayload)
            entry(path(fixture.store, baseline.threadId()), result.compactionStartEntryId())
                .payload();
    assertEquals(CompactionTrigger.USER_REQUEST, start.compaction().trigger());
  }

  /** 未结算的 owner 压缩 Join 同样属于围栏：STOPPED Thread 不因“已经停了”而绕过子 Join 收敛条件。 */
  @Test
  void stoppedThreadWithUnsettledOwnerJoinStaysFenced() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedStoppedCompactionReadyClosedTurn(fixture);
    fixture.resolver.autoConsistent = true;
    seedChildThread(
        fixture.store,
        baseline.threadId(),
        ThreadKind.COMPACTION,
        JoinDelivery.SETTLE_OWNER_TURN,
        false);
    assertTrue(
        fixture.store.<Boolean>transaction(
            tx -> tx.joins().hasIncompleteOwnerChild(baseline.threadId())));

    EntryPath stoppedPath = path(fixture.store, baseline.threadId());
    Long stoppedHeadId = stoppedPath.head().id();
    long stoppedVersion = thread(fixture.store, baseline.threadId()).version();
    int stoppedEntryCount = stoppedPath.entries().size();

    ManualCompactionAvailability fenced =
        fixture.runtime.manualCompactionAvailability(manualCommand(fixture, baseline.threadId()));
    assertFalse(fenced.available());
    assertEquals(
        ManualCompactionAvailability.DisabledReason.THREAD_STOPPED, fenced.disabledReason());

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId())));
    assertEquals(DomainErrorCode.CONFLICT, rejected.code());
    assertEquals(HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE.name(), rejected.reason());
    assertEquals(0, fixture.resolver.calls, "unsettled owner join must be rejected before resolve");
    assertUnchanged(fixture, baseline.threadId(), stoppedHeadId, stoppedVersion, stoppedEntryCount);
  }

  /** STOPPED Thread 的确定性拒绝不写 failed turn、不催醒线程，deferred command 保持排队。 */
  @Test
  void stoppedThreadDeterministicRejectionDoesNotWriteOrWakeIt() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedStoppedCompactionReadyClosedTurn(fixture);
    ThreadState stopped = thread(fixture.store, baseline.threadId());
    assertEquals(ThreadExecutionControl.STOPPED, stopped.executionControl());
    UUID deferredCommandKey =
        seedCommand(
            fixture.store,
            baseline.threadId(),
            new CustomMessageCommandPayload(userMessage("deferred input")));
    EntryPath before = path(fixture.store, baseline.threadId());
    long version = thread(fixture.store, baseline.threadId()).version();
    List<ThreadCommand> beforeCommands = commands(fixture.store, baseline.threadId());
    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId())));

    assertEquals(DomainErrorCode.CONFLICT, rejected.code());
    assertEquals(HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE.name(), rejected.reason());
    assertEquals(
        ThreadExecutionControl.STOPPED,
        thread(fixture.store, baseline.threadId()).executionControl());
    assertEquals(
        0,
        fixture.resolver.calls,
        "queued commands make the thread busy before resolver invocation");

    // Rejection preserves the stopped state and all durable history; deferred input stays queued.
    assertUnchanged(
        fixture, baseline.threadId(), before.head().id(), version, before.entries().size());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertTrue(joins(fixture.store, baseline.threadId()).isEmpty());
    assertEquals(
        1,
        fixture.store.<Integer>transaction(
            tx -> tx.threads().listBySession(before.root().sessionId()).size()));
    assertDeferredCommandUnchanged(
        fixture, baseline.threadId(), beforeCommands, deferredCommandKey);
  }

  @Test
  void revocationClosesOpenCompactionOnStoppedOwner() {
    Fixture fixture = fixture();
    Long owner = seedStoppedCompactionReadyClosedTurn(fixture).threadId();
    fixture.resolver.autoConsistent = true;
    var result = fixture.runtime.compactThread(manualCommand(fixture, owner));
    var start = (CompactionStartPayload) path(fixture.store, owner).head().payload();
    assertNotNull(start.compaction().joinInvocationId());
    assertTrue(fixture.runtime.findActiveThreadTurn(owner).isEmpty());
    fixture.runtime.stopRevokedTurns(
        List.of(owner), start.identity()::equals, (turn, fact) -> false);
    assertEquals(ThreadExecutionControl.STOPPED, thread(fixture.store, owner).executionControl());
    var end =
        new CompactionEndPayload(
            result.compactionStartEntryId(),
            TurnEndOutcome.STOPPED,
            false,
            TurnEndReason.ACCESS_REVOKED);
    assertTrue(
        path(fixture.store, owner).entries().stream().anyMatch(e -> end.equals(e.payload())));
  }

  /** open 的手动压缩 turn 与 Stop 的关系：同一 stopRequestId 的重放不动任何事实，新 Stop 取消该压缩并不留未结算 Join。 */
  @Test
  void inactiveActorStopAndSystemStopGovernOpenManualCompactionOnStoppedThread() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedStoppedCompactionReadyClosedTurn(fixture);
    fixture.resolver.autoConsistent = true;
    UUID stopRequestId = UUID.randomUUID();
    CompactThreadResult compaction =
        fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId()));
    Long compactionChild = compaction.childThreadId();
    assertNotNull(compactionChild);
    EntryPath opened = path(fixture.store, baseline.threadId());
    Long openHeadId = opened.head().id();
    long openVersion = compaction.thread().version();
    int openEntryCount = opened.entries().size();

    // 父 turn 已结束，actor-scoped Stop 拒绝且不写 Entry、不推进 version，open 的压缩 turn 保持原样。
    DomainException inactive =
        assertThrows(
            DomainException.class,
            () ->
                fixture.runtime.stopTurn(
                    TurnControlCommands.stop(
                        fixture.runtime,
                        new StopCommand(baseline.threadId(), stopRequestId, openVersion))));
    assertEquals(HarnessConflictReason.TURN_TARGET_INACTIVE.name(), inactive.reason());
    assertEquals(openVersion, thread(fixture.store, baseline.threadId()).version());
    EntryPath replayed = path(fixture.store, baseline.threadId());
    assertEquals(openHeadId, replayed.head().id());
    assertEquals(openEntryCount, replayed.entries().size());

    // 新 Stop 关闭压缩回合，但不得在压缩子真实退出前匹配 Join。
    ExecutionExitFact pendingExit = seedUnconfirmedDriverExit(fixture.store, compactionChild);
    fixture.runtime.stopRoot(baseline.threadId());
    assertEquals(
        ThreadExecutionControl.STOPPED,
        thread(fixture.store, baseline.threadId()).executionControl());
    EntryPath cancelled = path(fixture.store, baseline.threadId());
    assertTrue(cancelled.openTurnStart().isEmpty());
    assertTrue(cancelled.openCompactionStart().isEmpty());
    assertInstanceOf(StopPayload.class, cancelled.head().payload());
    assertTrue(
        cancelled.entries().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof CompactionEndPayload end
                        && end.outcome() == TurnEndOutcome.STOPPED));
    assertEquals(1, joins(fixture.store, compactionChild).size());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));

    // 迟到的退出确认只收敛已取消的 Join，不能催醒已无开放压缩回合的停止父。
    confirmExit(fixture.store, pendingExit);
    assertTrue(joins(fixture.store, compactionChild).isEmpty());
    assertFalse(
        fixture.store.<Boolean>transaction(
            tx -> tx.joins().hasIncompleteOwnerChild(baseline.threadId())));
    assertEquals(
        0,
        fixture.store.<Integer>transaction(
            tx -> tx.joins().countIncompleteChildren(baseline.threadId())));
    assertEquals(
        ThreadExecutionControl.STOPPED, thread(fixture.store, compactionChild).executionControl());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, compactionChild)));
  }

  private static void assertUnchanged(
      Fixture fixture, Long threadId, Long headEntryId, long version, int entryCount) {
    EntryPath after = path(fixture.store, threadId);
    assertEquals(headEntryId, after.head().id());
    assertEquals(entryCount, after.entries().size());
    assertEquals(version, thread(fixture.store, threadId).version());
    assertEquals(
        1,
        fixture.store.<Integer>transaction(
            tx -> tx.threads().listBySession(after.root().sessionId()).size()),
        "rejected manual compaction must not create a COMPACTION child thread");
  }

  @Test
  void compactThreadRejectsNullResolverResult() {
    // Resolver 返回 null 违背契约，必须零 durable mutation。
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId())));
    // FakeAgentDriver 未配置 resolution 时返回 null，Runtime 必须直接拒绝。
    assertEquals("Driver returned an invalid resolution for IDLE_SUMMARY", error.getMessage());
    // 零 durable mutation：Thread 版本、Entry 历史与 COMPACTION 子线程都不变。
    assertEquals(baseline.version(), thread(fixture.store, baseline.threadId()).version());
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(9, path.entries().size());
    assertEquals(
        1,
        fixture.store.<Integer>transaction(
            tx -> tx.threads().listBySession(path.root().sessionId()).size()),
        "rejected manual compaction must not create a COMPACTION child thread");
  }

  @Test
  void resolverRunsInsideTheSameCompactionTransaction() {
    // 嵌套 store transaction 会被明确拒绝：resolver 能在 onResolve 中观察到活动事务，证明 candidate 构造与 resolve 同事务。
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);
    fixture.resolver.autoConsistent = true;
    fixture.resolver.onResolve =
        () ->
            assertThrows(IllegalStateException.class, () -> fixture.store.transaction(tx -> null));

    CompactThreadResult result =
        fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId()));

    assertNotNull(result.childThreadId());
    assertEquals(
        CompactionTrigger.USER_REQUEST,
        ((CompactionStartPayload) path(fixture.store, baseline.threadId()).head().payload())
            .compaction()
            .trigger());
  }

  @Test
  void typedSqlFailureRollsBackCompactionTurnChildThreadAndCommands() {
    // SQL 失败可能已污染当前事务：typed transient 整体回滚，绝不落 COMPACTION/child/Command marker/Work。
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);
    long version = thread(fixture.store, baseline.threadId()).version();
    List<ThreadCommand> beforeCommands = commands(fixture.store, baseline.threadId());
    fixture.resolver.onResolve =
        () -> {
          throw new TurnResolveTransientException("sql failed", new RuntimeException("db down"));
        };

    assertThrows(
        TurnResolveTransientException.class,
        () -> fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId())));

    EntryPath after = path(fixture.store, baseline.threadId());
    assertEquals(9, after.entries().size());
    assertEquals(baseline.turnEndEntryId(), after.head().id());
    ThreadState thread = thread(fixture.store, baseline.threadId());
    assertEquals(version, thread.version());
    assertEquals(
        1,
        fixture.store.<Integer>transaction(
            tx -> tx.threads().listBySession(after.root().sessionId()).size()));
    assertEquals(beforeCommands, commands(fixture.store, baseline.threadId()));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  @Test
  void queuedCommandsRejectManualCompactionBeforeResolving() {
    assertQueuedCommandRejectsBeforeResolve(
        new CustomMessageCommandPayload(userMessage("deferred input")));
    assertQueuedCommandRejectsBeforeResolve(
        new UserMessageCommandPayload(userMessage("queued user input")));
  }

  private static void assertQueuedCommandRejectsBeforeResolve(ThreadCommandPayload payload) {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);
    UUID deferredCommandKey = seedCommand(fixture.store, baseline.threadId(), payload);
    EntryPath before = path(fixture.store, baseline.threadId());
    long version = thread(fixture.store, baseline.threadId()).version();
    List<ThreadCommand> beforeCommands = commands(fixture.store, baseline.threadId());

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> fixture.runtime.compactThread(manualCommand(fixture, baseline.threadId())));

    assertEquals(DomainErrorCode.CONFLICT, rejected.code());
    assertEquals(HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE.name(), rejected.reason());
    assertEquals(
        0,
        fixture.resolver.calls,
        "queued commands make the thread busy before resolver invocation");
    assertUnchanged(
        fixture, baseline.threadId(), before.head().id(), version, before.entries().size());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertDeferredCommandUnchanged(
        fixture, baseline.threadId(), beforeCommands, deferredCommandKey);
  }

  private static void assertDeferredCommandUnchanged(
      Fixture fixture, Long threadId, List<ThreadCommand> before, UUID idempotencyKey) {
    List<ThreadCommand> after = commands(fixture.store, threadId);
    assertEquals(before, after);
    List<ThreadCommand> queued =
        after.stream().filter(command -> command.state() == ThreadCommandState.QUEUED).toList();
    assertEquals(1, queued.size());
    assertEquals(idempotencyKey, queued.getFirst().idempotencyKey());
  }

  private static List<ThreadCommand> commands(InMemoryHarnessStore store, Long threadId) {
    return store.transaction(tx -> loadCommandsByThread(tx, threadId));
  }

  private static CompactThreadCommand.Idle manualCommand(Fixture fixture, Long threadId) {
    ThreadState thread = fixture.store.transaction(tx -> tx.threads().find(threadId).orElse(null));
    Long headEntryId = thread == null ? TestIds.id(25009L) : thread.headEntryId();
    return manualCommand(fixture, threadId, headEntryId);
  }

  /** Builds the trusted candidate from the admitted historical agent when available. */
  private static CompactThreadCommand.Idle manualCommand(
      Fixture fixture, Long threadId, Long expectedHeadEntryId) {
    ThreadState thread = fixture.store.transaction(tx -> tx.threads().find(threadId).orElse(null));
    TurnIdentity.AgentRef agent =
        thread == null
            ? null
            : path(fixture.store, threadId).entries().reversed().stream()
                .filter(
                    entry ->
                        entry.payload() instanceof TurnStartPayload start
                            && (start.reason() == TurnStartReason.INPUT
                                || start.reason() == TurnStartReason.CONTINUATION))
                .map(entry -> ((TurnStartPayload) entry.payload()).identity())
                .filter(identity -> identity != null)
                .map(TurnIdentity::agent)
                .findFirst()
                .orElse(null);
    Long actorId = TestIds.id(25010L);
    if (agent == null) {
      agent = new TestTurnInputs(actorId).agent(TEST_AGENT_ID, null);
    }
    return new CompactThreadCommand.Idle(
        threadId,
        actorId,
        expectedHeadEntryId,
        agent,
        new TurnIdentity.Placement(TestIds.id(25011L), TestIds.id(998L), "/"),
        TestIds.id(999L),
        null);
  }

  private static Fixture fixture() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    return fixture(store, store);
  }

  private static Fixture fixture(InMemoryHarnessStore store, HarnessStore runtimeStore) {
    FakeTurnResolver resolver = new FakeTurnResolver();
    return fixture(
        store,
        runtimeStore,
        resolver,
        new FakeAgentDriver(resolver::resolve).withContextWindow(CONTEXT_WINDOW));
  }

  private static Fixture nativeFixture() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    FakeTurnResolver resolver = new FakeTurnResolver();
    var driver =
        spy(
            new FakeAgentDriver(resolver::resolve)
                .withManualCompaction(ManualCompaction.IDLE_NATIVE));
    return fixture(store, store, resolver, driver);
  }

  private static CompactThreadCommand.Idle settledNativeCommand(Fixture fixture) {
    Long threadId = HarnessRuntimeTestSupport.seedBaseline(fixture.store).threadId();
    appendAdmittedCompletedInput(fixture, threadId, "native session input");
    EntryPath settled = path(fixture.store, threadId);
    TurnEndPayload end = (TurnEndPayload) settled.head().payload();
    TurnIdentity identity =
        ((TurnStartPayload) entry(settled, end.turnStartEntryId()).payload()).identity();
    return new CompactThreadCommand.Idle(
        threadId,
        identity.actorId(),
        settled.head().id(),
        identity.agent(),
        identity.placement(),
        identity.spaceId(),
        null);
  }

  private static Fixture fixture(
      InMemoryHarnessStore store,
      HarnessStore runtimeStore,
      FakeTurnResolver resolver,
      FakeAgentDriver driver) {
    DriverRegistry registry = new DriverRegistry(List.of(driver));
    HarnessRuntime runtime =
        new HarnessRuntime(runtimeStore, registry, () -> new CompactionConfig(20_000));
    ThreadProcessor processor =
        new ThreadProcessor(
            runtimeStore,
            registry,
            new ThreadProcessorConfig(
                () -> Duration.ofSeconds(1), () -> new CompactionConfig(20_000)));
    return new Fixture(store, resolver, runtime, processor, driver);
  }

  private static TurnResolution.Rejected rejection() {
    return new TurnResolution.Rejected(new AssistantError("CONFIG_ERROR", "model unavailable"));
  }

  private static UUID seedCommand(
      InMemoryHarnessStore store, Long threadId, ThreadCommandPayload payload) {
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          UUID idempotencyKey = TestIds.key(tx.nextId());
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          threadId,
                          thread.nextCommandSequence(),
                          payload,
                          idempotencyKey,
                          ThreadCommandPayloadJsonCodec.requestHash(payload),
                          null,
                          null,
                          null,
                          NOW)));
          tx.threads().update(thread.reserveCommandSequences(1, NOW));
          return idempotencyKey;
        });
  }

  private static ClosedTurnBaseline seedCompactionReadyClosedTurn(Fixture fixture) {
    return seedClosedTurn(fixture, 50_000, 90_000);
  }

  /** 已持久 STOPPED 且退出/子 Join 围栏干净的可压缩历史：把“停止事实”本身与 Stop 控制面行为隔开。 */
  private static ClosedTurnBaseline seedStoppedCompactionReadyClosedTurn(Fixture fixture) {
    ClosedTurnBaseline baseline = seedCompactionReadyClosedTurn(fixture);
    InMemoryHarnessStore store = fixture.store;
    HarnessRuntimeTestSupport.inTransaction(
        store,
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads()
              .update(
                  StoreTestSupport.withReservedSequences(
                      thread, 1, ThreadExecutionControl.STOPPED, thread.updatedAt()));
        });
    return baseline;
  }

  /** 登记一次尚未确认退出的本地 Driver 执行：STOPPED Thread 的真实退出围栏依赖它才能收敛。 */
  private static ExecutionExitFact seedUnconfirmedDriverExit(
      InMemoryHarnessStore store, Long threadId) {
    ExecutionExitFact fact =
        ExecutionExitFixtures.fact(
            TestIds.id(25012L),
            threadId,
            TestIds.id(25013L),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.DRIVER,
            null,
            null,
            ExecutionExitState.UNCONFIRMED,
            NOW,
            null,
            null);
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          return tx.exits().register(fact);
        });
    return fact;
  }

  private static void confirmExit(InMemoryHarnessStore store, ExecutionExitFact fact) {
    HarnessRuntimeTestSupport.inTransaction(
        store,
        tx -> {
          ExecutionExitLedger.lockAncestorChain(tx, fact.threadId());
          ExecutionExitLedger.advanceAfterConfirmation(
              tx,
              fact.threadId(),
              ExecutionExitLedger.confirm(tx, fact, ExecutionExitState.STUDIO_EXITED, NOW)
                  .orElseThrow(),
              new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
        });
  }

  private static List<ThreadJoin> joins(InMemoryHarnessStore store, Long childThreadId) {
    return store.transaction(tx -> tx.joins().loadIncomplete(childThreadId));
  }

  private static Entry entry(EntryPath path, Long entryId) {
    return path.entries().stream()
        .filter(candidate -> candidate.id().equals(entryId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("entry " + entryId + " is not on the path"));
  }

  private static ClosedTurnBaseline seedSmallClosedTurn(Fixture fixture) {
    return seedClosedTurn(fixture, 10, 10);
  }

  private static ClosedTurnBaseline seedClosedTurn(
      Fixture fixture, int historicalChars, int currentChars) {
    Long threadId =
        fixture.store.transaction(
            tx -> {
              Long sessionId = tx.nextId();
              Long rootId = tx.nextId();
              Long newThreadId = tx.nextId();
              tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
              tx.entries()
                  .insert(
                      new Entry(
                          rootId,
                          sessionId,
                          null,
                          new RootPayload(HarnessRuntimeTestSupport.settings()),
                          NOW));
              tx.threads()
                  .insert(
                      new ThreadState(
                          newThreadId,
                          sessionId,
                          null,
                          rootId,
                          HarnessRuntimeTestSupport.CREATION_REQUEST_HASH,
                          "main",
                          newThreadId,
                          null,
                          ThreadKind.USER,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0L,
                          1L,
                          0L,
                          NOW,
                          NOW));
              return newThreadId;
            });
    appendAdmittedCompletedInput(
        fixture,
        threadId,
        "historical user " + "h".repeat(historicalChars),
        "historical assistant " + "a".repeat(historicalChars));
    appendAdmittedCompletedInput(
        fixture,
        threadId,
        "user asks a very long question" + "x".repeat(currentChars),
        "assistant reply");
    ThreadState thread = thread(fixture.store, threadId);
    return new ClosedTurnBaseline(threadId, thread.headEntryId(), thread.version());
  }

  private static Entry turnStart(Long id, Long sessionId, Long parentId, Long threadId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnStartPayload(
            TurnStartReason.INPUT, HarnessRuntimeTestSupport.settings(), threadId, null),
        NOW);
  }

  private static Entry turnEnd(Long id, Long sessionId, Long parentId, Long turnStartEntryId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, false, null),
        NOW);
  }

  private static Entry message(
      Long id,
      Long sessionId,
      Long parentId,
      AgentMessage message,
      AssistantMessageMetadata metadata) {
    return new Entry(id, sessionId, parentId, new MessagePayload(message, metadata, null), NOW);
  }

  private static AgentMessage userMessage(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private static AgentMessage assistantMessage(String text) {
    return new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text)));
  }

  private static AssistantMessageMetadata metadata() {
    return new AssistantMessageMetadata(GenerationStopReason.COMPLETE, USAGE);
  }

  private static EntryPath path(InMemoryHarnessStore store, Long threadId) {
    ThreadState thread = thread(store, threadId);
    return store.transaction(tx -> tx.entries().loadPath(thread.headEntryId()));
  }

  /** 压缩子 Thread 与存在未收敛子任务的父 Thread 均不可手动压缩。 */
  @Test
  void manualCompactionRejectsCompactionThreadAndBusyOwner() {
    Fixture fixture = fixture();
    Long parentThreadId = HarnessRuntimeTestSupport.seedBaseline(fixture.store).threadId();
    Long compactionChild =
        seedChildThread(
            fixture.store,
            parentThreadId,
            ThreadKind.COMPACTION,
            JoinDelivery.SETTLE_OWNER_TURN,
            false);
    assertFalse(
        fixture
            .runtime
            .manualCompactionAvailability(manualCommand(fixture, compactionChild))
            .available());

    // 该压缩树的父 Thread 只是 Join owner，不在压缩子执行树内：其可用性仍由自身历史决定，不被压缩树牵连。
    ManualCompactionAvailability ownerAvailability =
        fixture.runtime.manualCompactionAvailability(manualCommand(fixture, parentThreadId));
    assertFalse(ownerAvailability.available());
    assertEquals(
        ManualCompactionAvailability.DisabledReason.THREAD_BUSY,
        ownerAvailability.disabledReason());
  }

  /** 手工创建带 source command 与 Join 的 child Thread，用于按 Thread kind 验证手动入口 guard。 */
  private static Long seedChildThread(
      InMemoryHarnessStore store,
      Long parentThreadId,
      ThreadKind trigger,
      JoinDelivery delivery,
      boolean matchedJoin) {
    return store.transaction(
        tx -> {
          tx.threads().lock(parentThreadId);
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long threadId = tx.nextId();
          Long commandId = tx.nextId();
          tx.sessions().insert(new Session(sessionId, "child-" + sessionId, NOW));
          tx.entries()
              .insert(
                  new Entry(
                      rootEntryId,
                      sessionId,
                      null,
                      new RootPayload(HarnessRuntimeTestSupport.settings()),
                      NOW));
          List<Long> ancestors = tx.threads().findAncestorChain(parentThreadId);
          Long rootThreadId = ancestors.isEmpty() ? parentThreadId : ancestors.getLast();
          tx.threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      parentThreadId,
                      rootEntryId,
                      (trigger == ThreadKind.USER
                          ? HarnessRuntimeTestSupport.CREATION_REQUEST_HASH
                          : null),
                      "child-" + delivery.name().toLowerCase(),
                      rootThreadId,
                      null,
                      trigger,
                      trigger == ThreadKind.COMPACTION ? 100 : null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      2L,
                      0L,
                      NOW,
                      NOW));
          CustomMessageCommandPayload payload =
              new CustomMessageCommandPayload(AgentMessage.user("child instruction"));
          String requestHash = ThreadCommandPayloadJsonCodec.requestHash(payload);
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          threadId,
                          1L,
                          payload,
                          CommandKeyKind.SUBAGENT_INPUT.forInvocation(commandId),
                          requestHash,
                          null,
                          null,
                          null,
                          NOW,
                          null,
                          CommandKeyKind.SUBAGENT_INPUT)));
          ThreadJoin join =
              new ThreadJoin(
                  commandId,
                  parentThreadId,
                  threadId,
                  1L,
                  null,
                  null,
                  null,
                  NOW,
                  NOW,
                  delivery,
                  "Agent task",
                  null);
          tx.joins().insert(join);
          if (matchedJoin) {
            ThreadJoin matched = join.match(rootEntryId, null, NOW);
            if (delivery == JoinDelivery.NOTIFY_PARENT) {
              matched = matched.delivered(1L, NOW);
            }
            tx.joins().update(matched);
          }
          return threadId;
        });
  }

  private static ThreadState thread(InMemoryHarnessStore store, Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
  }

  private static Work work(InMemoryHarnessStore store, WorkTarget target) {
    return store.transaction(tx -> tx.work().find(target).orElse(null));
  }

  private record Fixture(
      InMemoryHarnessStore store,
      FakeTurnResolver resolver,
      HarnessRuntime runtime,
      ThreadProcessor processor,
      FakeAgentDriver driver) {}

  /** Synthetic platform facts for explicit turn admission in these kernel tests. */
  private record TestTurnInputs(Long actorId) {
    public TurnIdentity.AgentRef agent(Long agentId, ExecutionSelection modelOverride) {
      return new TurnIdentity.AgentRef(agentId, actorId, "fake");
    }

    public TurnIdentity.Placement placement(Long sessionId) {
      return new TurnIdentity.Placement(TestIds.id(25014L), TestIds.id(998L), "/");
    }
  }

  private record ClosedTurnBaseline(Long threadId, Long turnEndEntryId, long version) {}

  /** Scripted resolver：可返回显式结果、在 resolve 中触发竞态，或按冻结 compaction facts 生成一致请求。 */
  private static final class FakeTurnResolver {
    private final Deque<TurnResolution> results = new ArrayDeque<>();
    private Runnable onResolve;
    private boolean autoConsistent;
    private int calls;

    TurnResolution resolve() {
      calls++;
      if (onResolve != null) {
        onResolve.run();
      }
      return autoConsistent ? compaction() : results.poll();
    }

    static TurnResolution.Compaction compaction() {
      return new TurnResolution.Compaction(new CompactionResolution(4096));
    }
  }
}
