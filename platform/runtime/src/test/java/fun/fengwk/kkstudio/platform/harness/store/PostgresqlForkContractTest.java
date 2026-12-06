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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;

/** 真实 PostgreSQL 验证 idle branch/fork 的历史持久化及创建重放。 */
class PostgresqlForkContractTest {

  @Test
  void idleForkCopiesHistoryAndReplaysIdempotently() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    Baseline baseline = seedThreadBaseline(store);
    UUID cut = stopAtVisibleTurn(runtime, baseline);
    var sourcePath = store.transaction(tx -> tx.entries().loadPath(cut));
    UUID sessionId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();

    var fork =
        runtime.createIdleFork(
            baseline.threadId(),
            cut,
            sessionId,
            threadId,
            "fork",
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
        runtime.createIdleFork(
            baseline.threadId(),
            cut,
            sessionId,
            threadId,
            "fork",
            (retainedSessionId, copiedEntries) -> {
              throw new AssertionError("replay must not retain copied resources");
            });
    assertEquals(fork, replay);
    assertTrue(store.transaction(tx -> loadCommandsByThread(tx, threadId)).isEmpty());
  }

  @Test
  void idleBranchSharesCutWithoutCopyingHistory() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    Baseline baseline = seedThreadBaseline(store);
    UUID cut = stopAtVisibleTurn(runtime, baseline);
    UUID threadId = UUID.randomUUID();

    var branch = runtime.createIdleBranch(baseline.threadId(), cut, threadId, "branch");
    assertEquals(baseline.sessionId(), branch.sessionId());
    assertEquals(cut, branch.headEntryId());
    assertNull(branch.parentThreadId());
    assertNotEquals(baseline.threadId(), branch.id());
    var sourcePath = store.transaction(tx -> tx.entries().loadPath(cut));
    var branchPath = store.transaction(tx -> tx.entries().loadPath(branch.headEntryId()));
    assertEquals(
        sourcePath.entries().stream().map(entry -> entry.id()).toList(),
        branchPath.entries().stream().map(entry -> entry.id()).toList());
    assertEquals(branch, runtime.createIdleBranch(baseline.threadId(), cut, threadId, "branch"));
  }

  @Test
  void idleForkAccumulatesMetricsForCopiedInputTurn() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    Baseline baseline = seedThreadBaseline(store);
    UUID cut = appendClosedInputTurn(store, baseline);
    var fork =
        runtime.createIdleFork(
            baseline.threadId(),
            cut,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "fork",
            (id, entries) -> {});

    store.transaction(
        tx -> {
          EntryPathMetrics forkMetrics = tx.entries().loadPathMetrics(fork.headEntryId());
          assertEquals(new EntryPathMetrics(1, 0), forkMetrics);
          assertEquals(EntryPathMetrics.from(tx.entries().loadPath(cut).entries()), forkMetrics);
          assertEquals(
              EntryPathMetrics.from(tx.entries().loadPath(fork.headEntryId()).entries()),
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
                          startId,
                          TurnEndOutcome.CANCELLED,
                          false,
                          TurnEndReason.HISTORY_CUT,
                          null),
                      T4));
          tx.threads().update(thread.advanceHead(endId, T4));
          return endId;
        });
  }

  private static UUID stopAtVisibleTurn(HarnessRuntime runtime, Baseline baseline) {
    return runtime
        .stop(new StopCommand(baseline.threadId(), UUID.randomUUID(), 0))
        .thread()
        .headEntryId();
  }
}
