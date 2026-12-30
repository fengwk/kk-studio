package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.Fixture;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.RESOLVE_FAILURE_DELAY;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.builtinExecution;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.claimThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.command;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.path;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.plainRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedClosedTurn;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommand;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommandWithIdentity;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.successResponse;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.thread;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.threadState;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.transitionModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.work;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.SessionFirstThreadLockStore.wrap;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport;
import fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** ThreadProcessor continuation / input planning 与同事务 resolve 提交、reschedule：每个 claim 恰执行一个动作。 */
class ThreadProcessorPlanningTest extends ThreadProcessorTestBase {

  @Test
  void entryMutationsLockSessionBeforeThread() {
    // 单事务路径经过 Session-first 守卫：先锁 Thread 会确定性失败，而不是等待偶发数据库死锁。
    Fixture fixture = fixture();
    InMemoryBuiltinHarnessStore store = fixture.store;
    Set<Long> lockedThreads = new HashSet<>();
    HarnessStore wrapped = wrap(store, lockedThreads);
    ThreadProcessor processor =
        new ThreadProcessor(
            wrapped,
            new DriverRegistry(List.of(HarnessRuntimeTestSupport.driver(store, fixture.resolver))),
            new ThreadProcessorConfig(
                () -> RESOLVE_FAILURE_DELAY, () -> ThreadProcessorTestSupport.COMPACTION_CONFIG));
    var baseline = seedBaseline(store);
    seedCommand(
        store, baseline.threadId(), new UserMessageCommandPayload(userMessage("session-first")));
    requestThreadWork(store, baseline.threadId());
    fixture.resolver.autoConsistent = true;

    ClaimedWork claim = claimThreadWork(store, baseline.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim));
    assertEquals(Set.of(baseline.threadId()), lockedThreads);
  }

  /** Inputs already queued for one execution are harvested together at the same safe boundary. */
  @Test
  void admittedInitialInputHarvestsSameExecutionAppend() {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    UUID first =
        seedCommand(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("first")));
    UUID second =
        seedCommand(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("second")));
    var acceptedIdentity =
        ((UserMessageCommandPayload) command(fixture.store, baseline.threadId(), first).payload())
            .identity();
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.autoConsistent = true;

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    var starts =
        path.entries().stream()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .toList();
    assertEquals(1, starts.size());
    assertEquals(acceptedIdentity, starts.getFirst().identity());
    Entry turnStart =
        path.entries().stream()
            .filter(entry -> entry.payload() instanceof TurnStartPayload)
            .findFirst()
            .orElseThrow();
    ThreadCommand firstCommand = command(fixture.store, baseline.threadId(), first);
    ThreadCommand secondCommand = command(fixture.store, baseline.threadId(), second);
    assertNull(firstCommand.payload());
    assertNull(secondCommand.payload());
    assertEquals(turnStart.id(), firstCommand.appliedEntryId());
    assertEquals(turnStart.id(), secondCommand.appliedEntryId());
    assertEquals(
        List.of("first", "second"),
        path.entries().stream()
            .map(Entry::payload)
            .filter(MessagePayload.class::isInstance)
            .map(MessagePayload.class::cast)
            .map(message -> ((TextMessageContent) message.message().contents().getFirst()).text())
            .toList());
    assertEquals(
        ThreadCommandState.APPLIED, command(fixture.store, baseline.threadId(), first).state());
    assertEquals(
        ThreadCommandState.APPLIED, command(fixture.store, baseline.threadId(), second).state());
  }

  /**
   * 测试意图：Resolver 在 Turn 提交事务内部同步调用，candidate Entry 只存在于内存（预分配 ID 无需先落库）。 通过“resolver 持有 store
   * 事务期间再开事务会因 nested transaction 被拒绝”证明调用发生在同一事务内。
   */
  @Test
  void resolverRunsInsideTurnTransactionWithUnpersistedCandidate() {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    seedCommand(
        fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hello")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.autoConsistent = true;
    fixture.resolver.onResolve =
        () -> {
          // 同一 store transaction 仍处于活动状态：嵌套事务被明确拒绝，证明 resolve 不在事务外。
          assertThrows(IllegalStateException.class, () -> fixture.store.transaction(tx -> null));
          EntryPath candidate = fixture.resolver.lastPath;
          assertEquals(3, candidate.entries().size());
          assertEquals(
              TurnStartReason.INPUT,
              ((TurnStartPayload) candidate.entries().get(1).payload()).reason());
          // resolver 消费的是尚未持久化的 candidate suffix；其 ID 在提交前不可能是 committed head。
          assertFalse(candidate.entries().get(1).id().equals(baseline.rootEntryId()));
          assertEquals(
              "hello",
              ((TextMessageContent)
                      ((MessagePayload) candidate.head().payload()).message().contents().get(0))
                  .text());
        };
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath committed = path(fixture.store, baseline.threadId());
    assertEquals(4, committed.entries().size());
    assertEquals(
        TurnStartReason.INPUT, ((TurnStartPayload) committed.entries().get(2).payload()).reason());
    assertEquals(committed.head().id(), thread(fixture.store, baseline.threadId()).headEntryId());
    assertEquals(1, fixture.resolver.calls);
  }

  /** 已关闭的 continuation 边界优先消费 queued user-like：claim1 直接启动 INPUT，不先空转一次 CONTINUATION。 */
  @Test
  void continuationDueWithQueuedUserStartsInputInsteadOfDeferringMessage() {
    Fixture fixture = fixture();
    var baseline = seedClosedTurn(fixture.store, true);
    UUID userCommand =
        seedCommand(
            fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(8, path.entries().size());
    TurnStartPayload input = (TurnStartPayload) path.entries().get(6).payload();
    assertEquals(TurnStartReason.INPUT, input.reason());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertEquals(1, fixture.resolver.calls);
  }

  /** 已关闭 turn 存在排队用户消息时以 INPUT 消费，无排队输入时保持普通 CONTINUATION。 */
  @Test
  void continuationDueConsumesQueuedInputAndKeepsPlainContinuation() {
    Fixture fixture = fixture();
    var baseline = seedClosedTurn(fixture.store, true);
    UUID userCommand =
        seedCommand(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("steer")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.autoConsistent = true;

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    TurnStartPayload input = (TurnStartPayload) path.entries().get(6).payload();
    assertEquals(TurnStartReason.INPUT, input.reason());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), userCommand).state());

    Fixture customFixture = fixture();
    var customBaseline = seedClosedTurn(customFixture.store, true);
    // Draft CUSTOM_MESSAGE is frozen as an admitted USER_MESSAGE by the platform preflight.
    UUID customCommand =
        seedCommand(
            customFixture.store,
            customBaseline.threadId(),
            new UserMessageCommandPayload(userMessage("custom steer")));
    requestThreadWork(customFixture.store, customBaseline.threadId());
    customFixture.resolver.autoConsistent = true;
    assertEquals(ThreadProcessResult.COMPLETED, customFixture.nextClaim(customBaseline.threadId()));
    assertEquals(
        ThreadCommandState.APPLIED,
        command(customFixture.store, customBaseline.threadId(), customCommand).state());
    assertEquals(
        TurnStartReason.INPUT,
        ((TurnStartPayload)
                path(customFixture.store, customBaseline.threadId()).entries().get(6).payload())
            .reason());

    Fixture plain = fixture();
    var plainBaseline = seedClosedTurn(plain.store, true);
    requestThreadWork(plain.store, plainBaseline.threadId());
    plain.resolver.autoConsistent = true;
    assertEquals(ThreadProcessResult.COMPLETED, plain.nextClaim(plainBaseline.threadId()));
    TurnStartPayload continuation =
        (TurnStartPayload) path(plain.store, plainBaseline.threadId()).entries().get(6).payload();
    assertEquals(TurnStartReason.CONTINUATION, continuation.reason());
  }

  /** 用户输入未携带新设置时，INPUT 回合沿用当前分支设置提交。 */
  @Test
  void inputCommitsWithCurrentBranchSettings() {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    UUID userCommand =
        seedCommand(
            fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.autoConsistent = true;

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    // ROOT + SYSTEM baseline + TURN_START(INPUT) + USER message.
    assertEquals(4, path.entries().size());
    SystemPayload system = (SystemPayload) path.entries().get(1).payload();
    assertTrue(system.baseline());
    assertEquals(Map.of("system", "Test system instruction."), system.sections());
    TurnStartPayload turnStart = (TurnStartPayload) path.entries().get(2).payload();
    assertEquals(TurnStartReason.INPUT, turnStart.reason());
    assertEquals(
        ThreadProcessorTestSupport.TEST_MODEL_ID,
        builtinExecution(turnStart.settings()).modelRef());
    MessagePayload userPayload = (MessagePayload) path.entries().get(3).payload();
    assertEquals(AgentMessageRole.USER, userPayload.message().role());
    assertEquals("hi", ((TextMessageContent) userPayload.message().contents().get(0)).text());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    assertEquals(
        path.entries().get(3).id(), thread(fixture.store, baseline.threadId()).headEntryId());
    // ModelInvocation：requestHead == candidate head，turnStart 指向新 TURN_START，MODEL Work 已请求。
    ModelInvocation invocation =
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(baseline.threadId(), path.entries().get(2).id()))
            .orElseThrow();
    assertEquals(path.entries().get(3).id(), invocation.requestHeadEntryId());
    assertNotNull(work(fixture.store, new WorkTarget(BuiltinWorkType.MODEL, invocation.id())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertEquals(1, fixture.resolver.calls);
  }

  /** 确定性 typed rejection 写入 durable AssistantError + FAILED TURN_END，且不产生 ModelInvocation。 */
  @Test
  void typedRejectionWritesAssistantErrorAndFailedTurnEndWithoutInvocation() {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    UUID userCommand =
        seedCommand(
            fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(
        new TurnResolver.Rejected(new AssistantError("CONFIG_ERROR", "bad config")));

    // 一个 claim：rejected（message 已消费，无 deferred）直接完成，不请求 THREAD。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    TurnStartPayload turnStart = (TurnStartPayload) path.entries().get(1).payload();
    assertEquals(TurnStartReason.INPUT, turnStart.reason());
    AssistantErrorPayload error = (AssistantErrorPayload) path.entries().get(3).payload();
    assertEquals("CONFIG_ERROR", error.error().code());
    assertEquals("bad config", error.error().message());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(path.entries().get(1).id(), end.turnStartEntryId());
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertFalse(end.continueModel());
    assertEquals(TurnEndReason.TURN_FAILED, end.reason());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    assertEquals(
        path.entries().get(4).id(), thread(fixture.store, baseline.threadId()).headEntryId());
    assertTrue(
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(baseline.threadId(), path.entries().get(1).id()))
            .isEmpty());
    // 无 deferred message、闭合也未触发 compaction（ROOT 无历史）-> 不保留 THREAD Work。
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));

    // 驳回只结束当轮，Thread 可以继续接收下一条输入并进入新 Turn。
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));
    seedCommand(
        fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("next")));
    requestThreadWork(fixture.store, baseline.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath nextPath = path(fixture.store, baseline.threadId());
    assertEquals(8, nextPath.entries().size());
    Entry nextStart = nextPath.entries().get(6);
    assertEquals(TurnStartReason.INPUT, ((TurnStartPayload) nextStart.payload()).reason());
    assertNotNull(
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(baseline.threadId(), nextStart.id()))
            .orElse(null));
    assertEquals(2, fixture.resolver.calls);
  }

  /**
   * 续作边界的 INPUT 被 reject 时已消费整个 queued 快照：两条 USER 都标记 APPLIED，无 deferred demand 也不触发 compaction
   * 时不保留 THREAD Work，且 commit 仍以 claim fence 收尾。
   */
  @Test
  void rejectedInputConsumesWholeSnapshotAndLeavesNoWake() {
    Fixture fixture = fixture();
    var baseline = seedClosedTurn(fixture.store, true);
    UUID first =
        seedCommand(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("first")));
    UUID second =
        seedCommand(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("second")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(
        new TurnResolver.Rejected(new AssistantError("CONFIG_ERROR", "bad config")));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(10, path.entries().size());
    TurnStartPayload turnStart = (TurnStartPayload) path.entries().get(5).payload();
    assertEquals(TurnStartReason.INPUT, turnStart.reason());
    AssistantErrorPayload error = (AssistantErrorPayload) path.entries().get(8).payload();
    assertEquals("CONFIG_ERROR", error.error().code());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(9).payload();
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertEquals(TurnEndReason.TURN_FAILED, end.reason());
    assertEquals(
        ThreadCommandState.APPLIED, command(fixture.store, baseline.threadId(), first).state());
    assertEquals(
        ThreadCommandState.APPLIED, command(fixture.store, baseline.threadId(), second).state());
    // 全快照已消费且无 compaction obligation -> 不保留 THREAD Work。
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertEquals(1, fixture.resolver.calls);
  }

  /**
   * 普通 RuntimeException 是确定性 resolver 失败：落 durable AssistantError + FAILED TURN_END，绝不无限
   * reschedule。
   */
  @Test
  void resolverDeterministicFailureWritesDurableFailedTurn() {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    UUID userCommand =
        seedCommand(
            fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.failure = new IllegalStateException("resolver db down");

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    assertEquals(
        TurnStartReason.INPUT, ((TurnStartPayload) path.entries().get(1).payload()).reason());
    AssistantErrorPayload error = (AssistantErrorPayload) path.entries().get(3).payload();
    assertEquals("TURN_RESOLVE_FAILED", error.error().code());
    // durable 文本稳定：绝不泄露 raw cause。
    assertFalse(error.error().message().contains("resolver db down"));
    assertEquals(
        TurnEndOutcome.FAILED, ((TurnEndPayload) path.entries().get(4).payload()).outcome());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    // 无 deferred demand：确定性失败不保留 THREAD Work。
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  /** null 结果违反 Resolver 契约：同样落 durable FAILED，绝不按失败延迟重排。 */
  @Test
  void resolverNullResultWritesDurableFailedTurn() {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    seedCommand(
        fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    assertEquals(
        "TURN_RESOLVE_FAILED",
        ((AssistantErrorPayload) path.entries().get(3).payload()).error().code());
    assertEquals(
        TurnEndOutcome.FAILED, ((TurnEndPayload) path.entries().get(4).payload()).outcome());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  /** 只有显式 typed transient 基础设施失败才 reschedule：零 durable mutation，按失败延迟重排同一 Work。 */
  @Test
  void resolverTransientFailureReschedulesWithZeroDurableMutation() {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    UUID userCommand =
        seedCommand(
            fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.failure =
        new TurnResolveTransientException(
            "infrastructure unavailable", new RuntimeException("db outage"));

    assertEquals(ThreadProcessResult.RESCHEDULED, fixture.nextClaim(baseline.threadId()));

    assertEquals(1, path(fixture.store, baseline.threadId()).entries().size());
    assertEquals(
        ThreadCommandState.QUEUED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    Work threadWork =
        work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId()));
    assertNotNull(threadWork);
    assertNull(threadWork.leaseToken());
    assertEquals(NOW.plus(RESOLVE_FAILURE_DELAY), threadWork.availableAt());
  }

  @ParameterizedTest
  @EnumSource(NotificationKind.class)
  void notificationInputInheritsLatestOwnedIdentity(NotificationKind kind) {
    Fixture fixture = fixture();
    var baseline = seedClosedTurn(fixture.store, false);
    var previous =
        ThreadProcessorTestSupport.turnIdentity(fixture.store, baseline.turnStartEntryId());
    assertNotNull(previous);
    seedCommand(
        fixture.store,
        baseline.threadId(),
        new NotificationCommandPayload(
            new NotificationPayload(
                key(1001),
                kind,
                id(1002),
                kind == NotificationKind.JOB_RESULT
                    ? new JobReceipt(
                        "701",
                        JobKind.SUBAGENT,
                        JobStatus.COMPLETED,
                        "task",
                        null,
                        null,
                        null,
                        null,
                        null,
                        JobSource.KK)
                    : null,
                kind == NotificationKind.JOB_WAIT_REMINDER
                    ? new JobWaitReminder(
                        2, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 5, "Shell job")))
                    : null)));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.autoConsistent = true;
    fixture.nextClaim(baseline.threadId());
    assertEquals(
        previous,
        ((TurnStartPayload)
                path(fixture.store, baseline.threadId()).openTurnStart().orElseThrow().payload())
            .identity());
  }

  @Test
  void cancelledReceiptWithNewUserInputUsesUserIdentity() {
    Fixture fixture = fixture();
    var baseline = seedClosedTurn(fixture.store, false);
    var previous =
        ThreadProcessorTestSupport.turnIdentity(fixture.store, baseline.turnStartEntryId());
    var next =
        new TurnIdentity(
            id(1003),
            previous.actorId(),
            previous.spaceId(),
            previous.agent(),
            previous.placement(),
            previous.delegationPath(),
            previous.authorizationEpoch());
    seedCommand(
        fixture.store,
        baseline.threadId(),
        new NotificationCommandPayload(
            new NotificationPayload(
                key(1004),
                NotificationKind.JOB_RESULT,
                id(1005),
                new JobReceipt(
                    "701",
                    JobKind.SUBAGENT,
                    JobStatus.CANCELLED,
                    "task",
                    null,
                    null,
                    null,
                    null,
                    null,
                    JobSource.KK),
                null)));
    seedCommand(
        fixture.store,
        baseline.threadId(),
        new UserMessageCommandPayload(userMessage("new input"), next, null, null));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.autoConsistent = true;
    fixture.nextClaim(baseline.threadId());
    assertEquals(
        next,
        ((TurnStartPayload)
                path(fixture.store, baseline.threadId()).openTurnStart().orElseThrow().payload())
            .identity());
  }

  /** N1：自有邮箱中的 NOTIFICATION 命令可独立规划 INPUT——从 READY 起步跑到 terminal；输入水位只由 INPUT 推进。 */
  @Test
  void notificationOnlyInputRunsFromReadyToTerminalAndAdvancesWatermarkOnInputOnly() {
    Fixture fixture = fixture();
    var baseline = seedClosedTurn(fixture.store, false);
    long priorWatermark = thread(fixture.store, baseline.threadId()).inputThroughSequence();
    var notifications = List.of(jobResult(1006, 1007, "701"), jobResult(1008, 1009, "702"));
    var commands =
        notifications.stream()
            .map(
                payload ->
                    seedCommand(
                        fixture.store,
                        baseline.threadId(),
                        new NotificationCommandPayload(payload)))
            .toList();
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.autoConsistent = true;

    // claim1：notification-only INPUT 规划并物化通知 Entry，模型 invocation 以 READY 起步。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath afterPlan = path(fixture.store, baseline.threadId());
    TurnStartPayload turnStart =
        (TurnStartPayload) afterPlan.openTurnStart().orElseThrow().payload();
    assertEquals(TurnStartReason.INPUT, turnStart.reason());
    for (int i = 0; i < commands.size(); i++) {
      ThreadCommand applied = command(fixture.store, baseline.threadId(), commands.get(i));
      assertEquals(ThreadCommandState.APPLIED, applied.state());
      Entry entry =
          afterPlan.entries().stream()
              .filter(e -> e.id().equals(applied.appliedEntryId()))
              .findFirst()
              .orElseThrow();
      assertEquals(notifications.get(i), entry.payload());
    }
    assertEquals(
        priorWatermark + notifications.size(),
        thread(fixture.store, baseline.threadId()).inputThroughSequence());
    ModelInvocation planned =
        fixture.store.transaction(
            tx ->
                builtin(fixture.store, tx)
                    .findModelInvocationByTurn(
                        baseline.threadId(), afterPlan.openTurnStart().orElseThrow().id())
                    .orElseThrow());
    assertEquals(ModelInvocationStatus.READY, planned.status());

    // claim2：模型 SUCCEEDED 后一个 claim 应用 terminal，跑到 COMPLETED 终止 turn。
    transitionModel(fixture.store, planned.id(), model -> model.markRunning(NOW));
    transitionModel(
        fixture.store,
        planned.id(),
        model -> model.succeed(successResponse(List.of(), "bash"), model.streamCheckpoint(), NOW));
    requestThreadWork(fixture.store, baseline.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath finalPath = path(fixture.store, baseline.threadId());
    assertEquals(TurnEndOutcome.COMPLETED, ((TurnEndPayload) finalPath.head().payload()).outcome());
    // terminal apply 不改变输入水位：仍停在 INPUT 的 cutoff。
    assertEquals(
        priorWatermark + notifications.size(),
        thread(fixture.store, baseline.threadId()).inputThroughSequence());
  }

  private static NotificationPayload jobResult(long notificationId, long sourceId, String jobId) {
    return new NotificationPayload(
        key(notificationId),
        NotificationKind.JOB_RESULT,
        id(sourceId),
        new JobReceipt(
            jobId,
            JobKind.SUBAGENT,
            JobStatus.COMPLETED,
            "agent",
            null,
            null,
            null,
            null,
            null,
            JobSource.KK),
        null);
  }

  /** N1：fork 继承含通知的历史但自有邮箱为空时，不产生输入需求、不调用 resolver、不误唤醒。 */
  @Test
  void forkedThreadWithoutOwnMailboxDoesNotSpuriouslyWake() {
    Fixture fixture = fixture();
    var baseline = seedClosedTurn(fixture.store, false);
    Long notificationEntryId =
        fixture.store.transaction(
            tx -> {
              Long entryId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          entryId,
                          baseline.sessionId(),
                          baseline.turnEndEntryId(),
                          new NotificationPayload(
                              key(1008),
                              NotificationKind.JOB_RESULT,
                              id(1009),
                              new JobReceipt(
                                  "701",
                                  JobKind.SUBAGENT,
                                  JobStatus.COMPLETED,
                                  "agent",
                                  null,
                                  null,
                                  null,
                                  null,
                                  null,
                                  JobSource.KK),
                              null),
                          NOW));
              Long forkedId = tx.nextId();
              tx.threads()
                  .insert(threadState(forkedId, baseline.sessionId(), entryId, "forked", NOW));
              return entryId;
            });

    Long forkedThreadId =
        fixture.store.transaction(
            tx -> {
              ThreadState state =
                  tx.threads().listBySession(baseline.sessionId()).stream()
                      .filter(candidate -> candidate.headEntryId().equals(notificationEntryId))
                      .findFirst()
                      .orElseThrow();
              tx.threads().lock(state.id());
              tx.work().request(new WorkTarget(WorkTargetType.THREAD, state.id()));
              return state.id();
            });

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(forkedThreadId));
    assertEquals(0, fixture.resolver.calls);
    // head 未推进、未新增 Entry、未启动模型。
    EntryPath path = path(fixture.store, forkedThreadId);
    assertEquals(notificationEntryId, path.head().id());
    assertEquals(0L, thread(fixture.store, forkedThreadId).inputThroughSequence());
    assertTrue(
        fixture.store.<Boolean>transaction(
            tx ->
                builtin(fixture.store, tx)
                    .findModelInvocationByTurn(forkedThreadId, notificationEntryId)
                    .isEmpty()));
  }

  @Test
  void driverAllowsQueuedInputHarvestControlsQueuedUserHarvest() {
    Fixture fixture = fixture();
    TurnResolution resolution =
        new TurnResolution.Rejected(new AssistantError("FAILED", "fake turn ended"));
    FakeAgentDriver fakeDriver = new FakeAgentDriver(() -> resolution).withLiveExecution(true);
    ThreadProcessor processor =
        new ThreadProcessor(
            fixture.store,
            new DriverRegistry(
                List.of(
                    fakeDriver, HarnessRuntimeTestSupport.driver(fixture.store, fixture.resolver))),
            new ThreadProcessorConfig(
                () -> RESOLVE_FAILURE_DELAY, () -> ThreadProcessorTestSupport.COMPACTION_CONFIG));

    BranchSettings fakeSettings =
        new BranchSettings(id(104), new ExecutionSelection(fakeDriver.id(), "{}"));

    var ownerIdentity = new AtomicReference<TurnIdentity>();
    var baseline =
        fixture.store.transaction(
            tx -> {
              Long sessionId = tx.nextId();
              Long rootEntryId = tx.nextId();
              Long threadId = tx.nextId();
              Long startEntryId = tx.nextId();
              Long userEntryId = tx.nextId();
              Long assistantEntryId = tx.nextId();
              Long endEntryId = tx.nextId();
              Long actorId = id(42);
              TurnIdentity identity =
                  new TurnIdentity(
                      id(1010),
                      actorId,
                      id(999),
                      new TurnIdentity.AgentRef(fakeSettings.agentId(), actorId, fakeDriver.id()),
                      new TurnIdentity.Placement(id(1011), id(998), "/"),
                      List.of(),
                      0);
              tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
              tx.entries()
                  .insert(
                      new Entry(rootEntryId, sessionId, null, new RootPayload(fakeSettings), NOW));
              tx.entries()
                  .insert(
                      new Entry(
                          startEntryId,
                          sessionId,
                          rootEntryId,
                          new TurnStartPayload(
                              TurnStartReason.INPUT, fakeSettings, threadId, identity),
                          NOW));
              tx.entries()
                  .insert(
                      new Entry(
                          userEntryId,
                          sessionId,
                          startEntryId,
                          ThreadProcessorTestSupport.userMessagePayload("fake"),
                          NOW));
              tx.entries()
                  .insert(
                      new Entry(
                          assistantEntryId,
                          sessionId,
                          userEntryId,
                          ThreadProcessorTestSupport.assistantPayload(List.of()),
                          NOW));
              tx.entries()
                  .insert(
                      new Entry(
                          endEntryId,
                          sessionId,
                          assistantEntryId,
                          new TurnEndPayload(startEntryId, TurnEndOutcome.COMPLETED, false, null),
                          NOW));
              tx.threads().insert(threadState(threadId, sessionId, endEntryId, NOW));
              ownerIdentity.set(identity);
              return new Baseline(sessionId, rootEntryId, threadId);
            });

    // 排队两条携带本 Thread 身份的 USER 消息
    UUID userCommand =
        seedCommandWithIdentity(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("hello fake driver")),
            ownerIdentity.get());
    UUID secondUserCommand =
        seedCommandWithIdentity(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("second user message")),
            ownerIdentity.get());
    requestThreadWork(fixture.store, baseline.threadId());

    // 1. 存活 Driver 执行存在：处理 work 后命令不被收割，head 不变
    EntryPath beforeHead = path(fixture.store, baseline.threadId());
    ClaimedWork claim1 = claimThreadWork(fixture.store, baseline.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim1));

    EntryPath pathAfterFirst = path(fixture.store, baseline.threadId());
    assertEquals(beforeHead.head().id(), pathAfterFirst.head().id());
    assertEquals(
        ThreadCommandState.QUEUED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    assertEquals(
        ThreadCommandState.QUEUED,
        command(fixture.store, baseline.threadId(), secondUserCommand).state());

    // 2. 清除存活 Driver 执行，再次请求并处理
    fakeDriver.withLiveExecution(false);
    requestThreadWork(fixture.store, baseline.threadId());
    ClaimedWork claim2 = claimThreadWork(fixture.store, baseline.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim2));

    // 命令被收割，head 推进
    EntryPath pathAfterSecond = path(fixture.store, baseline.threadId());
    assertNotEquals(beforeHead.head().id(), pathAfterSecond.head().id());
    var start = pathAfterSecond.entries().get(beforeHead.entries().size());
    assertEquals(TurnStartReason.INPUT, ((TurnStartPayload) start.payload()).reason());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), secondUserCommand).state());
  }
}
