package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.settings;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;

/** Session 与 Thread 名称规则。 */
class HarnessNamesTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  @Test
  void createSessionUsesNormalizedCallerNameAndMainThreadName() {
    UUID sessionId = TestIds.id(101);
    UUID threadId = TestIds.id(102);
    runtime.createSession(
        sessionId,
        threadId,
        "  first  message\ncontinued ",
        settings(),
        null,
        ignored -> {},
        AcceptancePreflight.IDENTITY);

    assertEquals(
        "first message continued",
        store.transaction(tx -> tx.sessions().find(sessionId).orElseThrow()).name());
    assertEquals("main", runtime.listThreadsBySession(sessionId).getFirst().name());
  }

  @Test
  void executionBranchUsesCallerProvidedNormalizedName() {
    var baseline = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    var receipt =
        HarnessRuntimeTestSupport.createBranch(
            runtime, baseline.threadId(), baseline.turnEndEntryId(), TestIds.id(401), "  发布  分支 ");
    var branch = runtime.findThreadState(receipt.threadId()).orElseThrow();

    assertEquals("发布 分支", branch.name());
    assertEquals(
        "session-" + baseline.sessionId(),
        store.transaction(tx -> tx.sessions().find(baseline.sessionId()).orElseThrow().name()));
  }
}
