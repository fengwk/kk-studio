package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageCommand;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;

/** 既有 Thread 接纳入口。 */
class HarnessRuntimeAcceptInitialTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  @Test
  void acceptsCommandsOnAnExistingThread() {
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

    AcceptedCommands accepted =
        runtime.acceptCommands(
            new AcceptCommandsCommand(
                new AcceptCommandsTarget.Thread(threadId),
                List.of(userMessageCommand(TestIds.id(2), "branch work"))),
            AcceptancePreflight.IDENTITY);

    assertEquals(threadId, accepted.thread().id());
    assertEquals(sessionId, accepted.session().id());
    assertEquals(1, accepted.acceptedCommands().size());
    assertEquals(2L, accepted.thread().nextCommandSequence());
  }
}
