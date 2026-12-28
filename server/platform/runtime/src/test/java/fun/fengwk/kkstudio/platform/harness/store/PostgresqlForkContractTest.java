package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntryPathTestMetrics;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Set;
import java.util.UUID;

/** 真实 PostgreSQL 验证 fork 的历史持久化及创建重放。 */
class PostgresqlForkContractTest {

  @Test
  void idleForkCopiesHistoryAndReplaysIdempotently() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(
                new FakeAgentDriver("builtin")
                    .withPublicSettingFields(Set.of("modelId", "variant"))),
            () -> null);
    Baseline baseline = seedThreadBaseline(store);
    UUID cut = appendClosedInputTurn(store, baseline);
    var sourcePath = store.transaction(tx -> tx.entries().loadPath(cut));
    UUID sessionId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();

    var fork =
        runtime.createForkedSession(
            sessionId,
            threadId,
            "fork",
            baseline.threadId(),
            cut,
            id -> {},
            (retainedSessionId, copiedEntries) -> {
              assertEquals(sessionId, retainedSessionId);
              assertEquals(sourcePath.entries().size() - 1, copiedEntries.size());
            });
    assertEquals(sessionId, fork.sessionId());
    assertEquals(threadId, fork.id());
    assertNull(fork.parentThreadId());

    var forkPath = store.transaction(tx -> tx.entries().loadPath(fork.headEntryId()));
    assertEquals(sourcePath.entries().size(), forkPath.entries().size());
    assertEquals(sessionId, forkPath.root().sessionId());
    var sourceSettings =
        store.transaction(tx -> tx.entries().loadBranchSettings(baseline.rootEntryId()));
    var forkSettings =
        store.transaction(tx -> tx.entries().loadBranchSettings(forkPath.root().id()));
    assertEquals(sourceSettings, forkSettings);
    for (int index = 1; index < forkPath.entries().size(); index++) {
      assertNotEquals(sourcePath.entries().get(index).id(), forkPath.entries().get(index).id());
      assertEquals(sessionId, forkPath.entries().get(index).sessionId());
    }

    var replay =
        runtime.createForkedSession(
            sessionId,
            threadId,
            "fork",
            baseline.threadId(),
            cut,
            id -> {},
            (retainedSessionId, copiedEntries) -> {
              throw new AssertionError("replay must not retain copied resources");
            });
    assertEquals(fork, replay);
    assertTrue(store.transaction(tx -> loadCommandsByThread(tx, threadId)).isEmpty());

    UUID stopCut = stopAtVisibleTurn(runtime, baseline);
    var stopError =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createForkedSession(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "fork-stop",
                    baseline.threadId(),
                    stopCut,
                    id -> {},
                    (id, entries) -> {}));
    assertEquals(
        HarnessConflictReason.INVALID_TURN_END.name(),
        stopError.reason(),
        "纯 STOP 控制边界不能作为 Fork 模型切点");
  }

  @Test
  void idleForkAccumulatesMetricsForCopiedInputTurn() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(
                new FakeAgentDriver("builtin")
                    .withPublicSettingFields(Set.of("modelId", "variant"))),
            () -> null);
    Baseline baseline = seedThreadBaseline(store);
    UUID cut = appendClosedInputTurn(store, baseline);
    var fork =
        runtime.createForkedSession(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "fork",
            baseline.threadId(),
            cut,
            id -> {},
            (id, entries) -> {});

    store.transaction(
        tx -> {
          EntryPathMetrics forkMetrics = tx.entries().loadPathMetrics(fork.headEntryId());
          assertEquals(new EntryPathMetrics(1, 0), forkMetrics);
          assertEquals(
              EntryPathTestMetrics.from(tx.entries().loadPath(cut).entries()), forkMetrics);
          assertEquals(
              EntryPathTestMetrics.from(tx.entries().loadPath(fork.headEntryId()).entries()),
              forkMetrics);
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

  private static UUID stopAtVisibleTurn(HarnessRuntime runtime, Baseline baseline) {
    runtime.stopRoot(baseline.threadId());
    return runtime.findThreadState(baseline.threadId()).orElseThrow().headEntryId();
  }
}
