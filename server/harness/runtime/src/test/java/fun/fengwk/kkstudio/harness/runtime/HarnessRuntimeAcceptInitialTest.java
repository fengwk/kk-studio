package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.submitUserTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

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

  /** 携带首个回合的建会话请求：原样重发返回原回执且不再写入，同一 Thread id 换成别的请求被拒。 */
  @Test
  void repeatedCreationReturnsTheOriginalReceiptAndRejectsAChangedRequest() {
    UUID threadId = TestIds.id(203);
    Optional<TurnReceipt> created = createWithFirstTurn(threadId, "session");

    assertEquals(created, createWithFirstTurn(threadId, "session"));
    DomainException changed =
        assertThrows(DomainException.class, () -> createWithFirstTurn(threadId, "renamed"));

    assertEquals(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(), changed.reason());
    assertEquals(1L, created.orElseThrow().commandSequence());
    assertEquals(2L, runtime.findThreadState(threadId).orElseThrow().nextCommandSequence());
  }

  private Optional<TurnReceipt> createWithFirstTurn(UUID threadId, String sessionName) {
    return runtime.createSession(
        TestIds.id(204),
        threadId,
        sessionName,
        HarnessRuntimeTestSupport.settings(),
        HarnessRuntimeTestSupport.branchOpeningTurn(threadId),
        ignored -> {},
        AcceptancePreflight.IDENTITY);
  }
}
