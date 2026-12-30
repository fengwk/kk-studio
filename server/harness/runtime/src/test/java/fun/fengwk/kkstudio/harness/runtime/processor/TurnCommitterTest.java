package fun.fengwk.kkstudio.harness.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.path;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverWorkRequest;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Turn commit rejects invalid Driver work declarations without persisting a partial turn. */
class TurnCommitterTest {

  @Test
  void rejectsKernelAndUndeclaredDriverWorkAndRollsBackCandidateWrites() {
    assertInvalidWorkRequest(
        WorkTargetType.THREAD, WorkTargetType.THREAD, "kernel work type THREAD");
    assertInvalidWorkRequest(WorkTargetType.TOOL, WorkTargetType.TOOL, "kernel work type TOOL");
    assertInvalidWorkRequest(
        WorkTargetType.driver("DECLARED", false, 1),
        WorkTargetType.driver("OTHER", false, 1),
        "undeclared work type OTHER");
    assertInvalidWorkRequest(
        WorkTargetType.driver("MISMATCH", false, 1),
        WorkTargetType.driver("MISMATCH", false, 2),
        "undeclared work type MISMATCH");
    assertInvalidWorkRequest(
        WorkTargetType.driver("AFFINITY", false, 1),
        WorkTargetType.driver("AFFINITY", true, 1),
        "undeclared work type AFFINITY");
  }

  /** 只由任务通知触发、没有用户正文的原生启动被拒绝时，也必须写下启动与失败事实，不能反复抛错重试。 */
  @Test
  void rejectedLaunchWithoutUserInputStillRecordsItsOutcome() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    TurnPlan plan = continuationPlan(store, baseline.threadId(), new AtomicLong(100));
    AgentDriver driver = mock(AgentDriver.class);
    when(driver.id()).thenReturn("fake");
    when(driver.defersTurnStart(TurnStartReason.CONTINUATION)).thenReturn(true);
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()));
          return null;
        });
    ClaimedWork claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(WorkTargetType.THREAD, key(99), Duration.ofMinutes(1), null)
                    .orElseThrow());

    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          new TurnCommitter(new DriverRegistry(driver), null)
              .commit(
                  tx,
                  claim,
                  thread,
                  plan,
                  new TurnResolution.Rejected(new AssistantError("NO_INPUT", "no input")));
          return null;
        });

    var entries = path(store, baseline.threadId()).entries();
    var launch = (NativeLaunchPayload) entries.get(entries.size() - 2).payload();
    var terminal = (NativeTerminalPayload) entries.getLast().payload();
    assertEquals(List.of(), launch.input());
    assertEquals(NativeTerminalStatus.FAILED, terminal.status());
    assertEquals("NO_INPUT", terminal.error().code());
  }

  private static TurnPlan continuationPlan(
      InMemoryHarnessStore store, Long threadId, AtomicLong ids) {
    var sourcePath = path(store, threadId);
    // A continuation inherits the frozen identity of the execution it continues.
    var identity =
        new TurnIdentity(
            id(90),
            id(91),
            TestIds.id(999L),
            new TurnIdentity.AgentRef(sourcePath.baseSettings().agentId(), id(91), "fake"),
            new TurnIdentity.Placement(id(93), TestIds.id(998L), "/"),
            List.of(),
            0);
    return new TurnPlanBuilder()
        .build(
            threadId,
            sourcePath,
            TurnStartReason.CONTINUATION,
            List.of(),
            0L,
            () -> id(ids.incrementAndGet()),
            NOW,
            false,
            List.of(),
            identity);
  }

  private static void assertInvalidWorkRequest(
      WorkTargetType declaredType, WorkTargetType requestedType, String expectedMessage) {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    TurnPlan plan = continuationPlan(store, baseline.threadId(), new AtomicLong(100));
    AgentDriver driver = mock(AgentDriver.class);
    when(driver.id()).thenReturn("fake");
    when(driver.workTypes()).thenReturn(List.of(declaredType));
    ClaimedWork claim =
        new ClaimedWork(
            new WorkTarget(WorkTargetType.THREAD, baseline.threadId()),
            1L,
            key(99),
            Instant.parse("2026-07-01T00:01:00Z"));

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                store.transaction(
                    tx -> {
                      ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
                      new TurnCommitter(new DriverRegistry(driver), null)
                          .commit(tx, claim, thread, plan, accepted(requestedType));
                      return null;
                    }));

    assertTrue(failure.getMessage().contains(expectedMessage));
    Long committedHead =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow().headEntryId());
    long committedEntryCount =
        store.transaction(
            tx -> (long) tx.entries().loadPath(baseline.rootEntryId()).entries().size());
    boolean requestedWorkExists =
        store.transaction(tx -> tx.work().find(new WorkTarget(requestedType, id(200))).isPresent());
    assertEquals(baseline.rootEntryId(), committedHead);
    assertEquals(1L, committedEntryCount);
    assertFalse(requestedWorkExists);
  }

  private static TurnResolution.Accepted accepted(WorkTargetType requestedType) {
    return new TurnResolution.Accepted() {
      @Override
      public SystemPayload systemChange() {
        return null;
      }

      @Override
      public List<DriverWorkRequest> install(
          DriverCommit commit, Long threadId, Long turnStartEntryId, Long requestHeadEntryId) {
        return List.of(new DriverWorkRequest(new WorkTarget(requestedType, id(200)), null));
      }
    };
  }
}
