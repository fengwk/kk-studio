package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.CONTEXT_WINDOW;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.Fixture;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.command;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.path;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.plainRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommand;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommandWithIdentity;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCompactionReadyClosedTurn;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.transitionModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.turnIdentity;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.work;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.ClosedTurnBaseline;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 请求前预算触发的压缩规划：先压缩同一历史再重试，且压缩后的唯一重试失败即停止。 */
class ThreadProcessorCompactionTriggerTest extends ThreadProcessorTestBase {

  @Test
  void requestBudgetPressurePlansCompactionBeforeQueuedInput() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline =
        seedCompactionReadyClosedTurn(fixture.store, overThresholdUsage());
    seedCommand(
        fixture.store,
        baseline.threadId(),
        new UserMessageCommandPayload(userMessage("queued input")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.CompactionRequired(CONTEXT_WINDOW));
    fixture.resolver.results.add(new TurnResolver.CompactionResolved(4096));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    CompactionStartPayload start =
        assertInstanceOf(CompactionStartPayload.class, path.head().payload());
    assertTrue(path.openTurnStart().isEmpty());
    assertEquals(CompactionTrigger.THRESHOLD, start.compaction().trigger());
    assertNotNull(fixture.resolver.lastPreparation);
    assertEquals(CompactionTrigger.THRESHOLD, fixture.resolver.lastPreparation.trigger());
    // 压缩不消费 queued input：压缩成功后同一输入才被消费。
    assertEquals(
        1,
        inTx(
                fixture,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  return tx.commands().loadQueued(baseline.threadId()).size();
                })
            .intValue());
  }

  @Test
  void rejectedThresholdCompactionFailsOnlyThePlannedInputAndWakesDeferredInput() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline =
        seedCompactionReadyClosedTurn(fixture.store, overThresholdUsage());
    UUID threadId = baseline.threadId();
    int originalEntryCount = path(fixture.store, threadId).entries().size();
    UUID first =
        seedCommand(fixture.store, threadId, new UserMessageCommandPayload(userMessage("first")));
    UUID deferred =
        seedCommandWithIdentity(
            fixture.store,
            threadId,
            new UserMessageCommandPayload(userMessage("deferred")),
            turnIdentity(fixture.store, baseline.turnStartEntryId()));
    requestThreadWork(fixture.store, threadId);
    var rejection = new AssistantError("CONFIG_ERROR", "summary model unavailable");
    fixture.resolver.results.add(new TurnResolver.CompactionRequired(CONTEXT_WINDOW));
    fixture.resolver.results.add(new TurnResolver.Rejected(rejection));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(threadId));

    EntryPath failed = path(fixture.store, threadId);
    Entry start = failed.entries().get(originalEntryCount);
    assertEquals(
        CompactionTrigger.THRESHOLD,
        assertInstanceOf(CompactionStartPayload.class, start.payload()).compaction().trigger());
    assertEquals(
        rejection,
        assertInstanceOf(
                AssistantErrorPayload.class, failed.entries().get(originalEntryCount + 1).payload())
            .error());
    CompactionEndPayload compactionEnd =
        assertInstanceOf(
            CompactionEndPayload.class, failed.entries().get(originalEntryCount + 2).payload());
    assertEquals(start.id(), compactionEnd.compactionStartEntryId());
    assertEquals(TurnEndOutcome.FAILED, compactionEnd.outcome());
    assertFalse(compactionEnd.continueModel());
    assertTrue(failed.openCompactionStart().isEmpty());
    assertTrue(inTx(fixture, tx -> tx.threads().listChildren(threadId).isEmpty()).booleanValue());

    TurnEndPayload end = assertInstanceOf(TurnEndPayload.class, failed.head().payload());
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertFalse(end.continueModel());
    assertEquals(end.turnStartEntryId(), command(fixture.store, threadId, first).appliedEntryId());
    assertEquals(
        "CONTEXT_LIMIT",
        assertInstanceOf(
                AssistantErrorPayload.class,
                failed.entries().get(failed.entries().size() - 2).payload())
            .error()
            .code());
    assertEquals(ThreadCommandState.APPLIED, command(fixture.store, threadId, first).state());
    assertEquals(ThreadCommandState.QUEUED, command(fixture.store, threadId, deferred).state());
    assertEquals(2, fixture.resolver.calls);

    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(threadId));
    assertEquals(ThreadCommandState.APPLIED, command(fixture.store, threadId, deferred).state());
    assertEquals(3, fixture.resolver.calls);
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, threadId)));
  }

  @Test
  void rejectedOverflowCompactionPreservesTheOriginalFailureAndWakesQueuedInput() {
    Fixture fixture = fixture();
    UUID threadId = seedCompactionReadyClosedTurn(fixture.store, overThresholdUsage()).threadId();
    seedCommand(fixture.store, threadId, new UserMessageCommandPayload(userMessage("overflow")));
    fixture.resolver.autoConsistent = true;
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(threadId));
    fixture.resolver.autoConsistent = false;

    Entry turnStart = path(fixture.store, threadId).openTurnStart().orElseThrow();
    UUID modelId =
        inTx(
            fixture,
            tx ->
                builtin(fixture.store, tx)
                    .findModelInvocationByTurn(threadId, turnStart.id())
                    .orElseThrow()
                    .id());
    transitionModel(
        fixture.store,
        modelId,
        model ->
            model.fail(new ModelInvocationError(ProviderErrorKind.CONTEXT_LIMIT, "overflow"), NOW));
    UUID queued =
        seedCommandWithIdentity(
            fixture.store,
            threadId,
            new UserMessageCommandPayload(userMessage("queued")),
            turnIdentity(fixture.store, turnStart.id()));
    requestThreadWork(fixture.store, threadId);
    var rejection = new AssistantError("CONFIG_ERROR", "summary model unavailable");
    fixture.resolver.results.add(new TurnResolver.Rejected(rejection));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(threadId));

    EntryPath failed = path(fixture.store, threadId);
    List<Entry> tail =
        failed.entries().subList(failed.entries().size() - 5, failed.entries().size());
    assertEquals(
        "CONTEXT_LIMIT",
        assertInstanceOf(AssistantErrorPayload.class, tail.get(0).payload()).error().code());
    TurnEndPayload originalEnd = assertInstanceOf(TurnEndPayload.class, tail.get(1).payload());
    assertEquals(turnStart.id(), originalEnd.turnStartEntryId());
    assertEquals(TurnEndOutcome.FAILED, originalEnd.outcome());
    assertEquals(
        CompactionTrigger.OVERFLOW,
        assertInstanceOf(CompactionStartPayload.class, tail.get(2).payload())
            .compaction()
            .trigger());
    assertEquals(
        rejection, assertInstanceOf(AssistantErrorPayload.class, tail.get(3).payload()).error());
    CompactionEndPayload end =
        assertInstanceOf(CompactionEndPayload.class, failed.head().payload());
    assertEquals(tail.get(2).id(), end.compactionStartEntryId());
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertFalse(end.continueModel());
    assertEquals(ThreadCommandState.QUEUED, command(fixture.store, threadId, queued).state());

    fixture.resolver.autoConsistent = true;
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(threadId));
    assertEquals(ThreadCommandState.APPLIED, command(fixture.store, threadId, queued).state());
    assertEquals(
        TurnStartReason.INPUT,
        assertInstanceOf(
                TurnStartPayload.class,
                path(fixture.store, threadId).openTurnStart().orElseThrow().payload())
            .reason());
    assertEquals(3, fixture.resolver.calls);
  }

  @Test
  void postCompactionRetryThatStillDoesNotFitFailsWithoutSecondCompaction() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline =
        seedCompactionReadyClosedTurn(fixture.store, overThresholdUsage());
    UUID threadId = baseline.threadId();
    seedPostCompactionContinuation(fixture, baseline);
    requestThreadWork(fixture.store, threadId);
    fixture.resolver.results.add(new TurnResolver.CompactionRequired(CONTEXT_WINDOW));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(threadId));

    EntryPath path = path(fixture.store, threadId);
    TurnEndPayload end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertFalse(end.continueModel());
    AssistantErrorPayload error =
        assertInstanceOf(
            AssistantErrorPayload.class, path.entries().get(path.entries().size() - 2).payload());
    assertEquals("CONTEXT_LIMIT", error.error().code());
    assertTrue(inTx(fixture, tx -> tx.threads().listChildren(threadId).isEmpty()).booleanValue());
  }

  /** 父 Thread 压缩协调只开启非 Turn 区间并派生一个摘要子线程，自身不产生模型 TURN_START。 */
  @Test
  void compactionCoordinationSpawnsSingleChildWithoutParentTurn() {
    Fixture fixture = fixture();
    ClosedTurnBaseline baseline =
        seedCompactionReadyClosedTurn(fixture.store, overThresholdUsage());
    UUID threadId = baseline.threadId();
    seedCommand(
        fixture.store, threadId, new UserMessageCommandPayload(userMessage("queued input")));
    requestThreadWork(fixture.store, threadId);
    fixture.resolver.results.add(new TurnResolver.CompactionRequired(CONTEXT_WINDOW));
    fixture.resolver.results.add(new TurnResolver.CompactionResolved(4096));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(threadId));

    EntryPath path = path(fixture.store, threadId);
    CompactionStartPayload start =
        assertInstanceOf(CompactionStartPayload.class, path.head().payload());
    assertTrue(path.openTurnStart().isEmpty());
    assertEquals(CompactionTrigger.THRESHOLD, start.compaction().trigger());
    assertEquals(1, inTx(fixture, tx -> tx.threads().listChildren(threadId).size()).intValue());
  }

  /** 追加 complete COMPACTION turn 与其唯一的 CONTINUATION 恢复回合，head 停在恢复回合的 TURN_END。 */
  private static void seedPostCompactionContinuation(Fixture fixture, ClosedTurnBaseline baseline) {
    var identity = turnIdentity(fixture.store, baseline.turnStartEntryId());
    fixture.store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          UUID compactionStart = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      compactionStart,
                      baseline.sessionId(),
                      baseline.turnEndEntryId(),
                      new CompactionStartPayload(
                          CompactionStart.pending(
                              CompactionTrigger.THRESHOLD, baseline.turnEndEntryId()),
                          branchSettings(),
                          thread.id(),
                          identity),
                      NOW));
          UUID result = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      result,
                      baseline.sessionId(),
                      compactionStart,
                      new CompactionPayload("summary", null),
                      NOW));
          UUID compactionEnd = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      compactionEnd,
                      baseline.sessionId(),
                      result,
                      new CompactionEndPayload(
                          compactionStart, TurnEndOutcome.COMPLETED, true, null),
                      NOW));
          UUID continuationStart = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      continuationStart,
                      baseline.sessionId(),
                      compactionEnd,
                      new TurnStartPayload(
                          TurnStartReason.CONTINUATION, branchSettings(), thread.id(), identity),
                      NOW));
          UUID assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      baseline.sessionId(),
                      continuationStart,
                      assistantPayload(List.of()),
                      NOW));
          UUID continuationEnd = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      continuationEnd,
                      baseline.sessionId(),
                      assistant,
                      new TurnEndPayload(continuationStart, TurnEndOutcome.COMPLETED, true, null),
                      NOW));
          tx.threads().update(thread.advanceHead(continuationEnd, NOW));
          return null;
        });
  }

  private static ModelUsage overThresholdUsage() {
    return new ModelUsage(90_000L, 2L, 0L, 0L, Map.of(), 0L, 90_002L);
  }
}
