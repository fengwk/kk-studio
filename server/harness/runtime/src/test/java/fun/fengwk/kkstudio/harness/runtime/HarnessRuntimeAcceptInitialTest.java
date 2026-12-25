package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.submitUserTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;

/** 执行根用户回合入口。 */
class HarnessRuntimeAcceptInitialTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  @Test
  void acceptsUserTurnOnAnExistingRoot() {
    var sessionId = TestIds.id(204);
    var threadId = TestIds.id(203);
    runtime.createSession(
        sessionId,
        threadId,
        "session",
        HarnessRuntimeTestSupport.settings(),
        null,
        ignored -> {},
        AcceptancePreflight.IDENTITY);

    TurnReceipt accepted =
        submitUserTurn(
            runtime,
            threadId,
            runtime.findThreadState(threadId).orElseThrow().headEntryId(),
            TestIds.id(2),
            "branch work");
    ThreadState thread = runtime.findThreadState(threadId).orElseThrow();

    assertEquals(threadId, accepted.threadId());
    assertEquals(sessionId, accepted.sessionId());
    assertEquals(1L, accepted.commandSequence());
    assertEquals(2L, thread.nextCommandSequence());
  }
}
