package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.settings;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userCustomMessageCommand;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageCommand;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** STOPPED 且退出尚未确认时拒绝恢复输入；确认后的同一 Thread 可以恢复。 */
class ExecutionExitResumeTest {

  @Test
  void stoppedThreadRejectsResumeUntilItsExecutionIsConfirmed() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID childId = seedChild(store, baseline);
    setStopped(store, childId);
    registerUnconfirmed(store, childId, TestIds.id(2));
    ThreadState stopped = runtime.findThreadState(childId).orElseThrow();

    NewThreadCommand resume = userMessageCommand(TestIds.id(4), "resume");
    DomainException rejected =
        assertThrows(
            DomainException.class,
            () ->
                runtime.spawn(
                    continuation(childId, stopped, resume, TestIds.id(30)),
                    AcceptancePreflight.IDENTITY));
    assertEquals(DomainErrorCode.CONFLICT, rejected.code());
    assertEquals(HarnessConflictReason.EXIT_UNCONFIRMED.name(), rejected.reason());

    store.transaction(
        tx -> {
          tx.threads().lock(childId);
          ExecutionExitFact stored = tx.exits().find(TestIds.id(2)).orElseThrow();
          tx.exits().confirm(stored, ExecutionExitState.STUDIO_EXITED, T0.plusMillis(1));
          return null;
        });
    AcceptedCommands accepted =
        runtime.spawn(
            continuation(childId, stopped, resume, TestIds.id(30)), AcceptancePreflight.IDENTITY);
    assertFalse(accepted.replayed());
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.findThreadState(childId).orElseThrow().executionControl());
  }

  @Test
  void stoppedThreadRejectsTrustedCustomWhileItsExecutionIsUnconfirmed() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID childId = seedChild(store, baseline);
    setStopped(store, childId);
    registerUnconfirmed(store, childId, TestIds.id(2));
    ThreadState stopped = runtime.findThreadState(childId).orElseThrow();

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () ->
                runtime.spawn(
                    continuation(
                        childId,
                        stopped,
                        userCustomMessageCommand(TestIds.id(10), "custom steer"),
                        TestIds.id(31)),
                    AcceptancePreflight.IDENTITY));
    assertEquals(DomainErrorCode.CONFLICT, rejected.code());
    assertEquals(HarnessConflictReason.EXIT_UNCONFIRMED.name(), rejected.reason());
    assertTrue(
        Boolean.TRUE.equals(store.transaction(tx -> tx.commands().listQueued(childId).isEmpty())));
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(childId).orElseThrow().executionControl());
  }

  @Test
  void exactReplayOfAcceptedTrustedInputTakesPrecedenceOverExitCheckAndKeepsStopped() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID childId = seedChild(store, baseline);
    ThreadState initial = runtime.findThreadState(childId).orElseThrow();
    NewThreadCommand original = userCustomMessageCommand(TestIds.id(20), "custom steer");
    SpawnRequest accept = continuation(childId, initial, original, TestIds.id(32));
    AcceptedCommands accepted = runtime.spawn(accept, AcceptancePreflight.IDENTITY);
    assertFalse(accepted.replayed());
    assertEquals(1L, accepted.acceptedCommands().getFirst().sequence());

    setStopped(store, childId);
    registerUnconfirmed(store, childId, TestIds.id(21));
    ThreadState stopped = runtime.findThreadState(childId).orElseThrow();

    AcceptedCommands replay = runtime.spawn(accept, AcceptancePreflight.IDENTITY);
    assertTrue(replay.replayed());
    assertEquals(1, replay.acceptedCommands().size());
    assertEquals(1L, replay.acceptedCommands().getFirst().sequence());
    assertEquals(original.idempotencyKey(), replay.acceptedCommands().getFirst().idempotencyKey());
    ThreadState after = runtime.findThreadState(childId).orElseThrow();
    assertEquals(ThreadExecutionControl.STOPPED, after.executionControl());
    assertEquals(stopped.version(), after.version());
  }

  private static SpawnRequest continuation(
      UUID childId, ThreadState thread, NewThreadCommand command, UUID ticketId) {
    return new SpawnRequest(
        childId,
        null,
        settings(),
        List.of(command),
        thread.parentThreadId(),
        null,
        new SpawnRequest.Continuation(thread.headEntryId(), thread.nextCommandSequence()),
        false,
        ThreadConstraints.NONE,
        ThreadKind.SUBAGENT,
        JoinDelivery.SETTLE_OWNER_TURN,
        SpawnRequest.Budget.unlimited(),
        ticketId,
        SpawnTestSupport.HASH,
        "Child resume",
        null);
  }

  private static UUID seedChild(
      InMemoryHarnessStore store, HarnessRuntimeTestSupport.Baseline parent) {
    return store.transaction(
        tx -> {
          UUID sessionId = parent.sessionId();
          UUID childId = UUID.randomUUID();
          tx.threads()
              .insert(
                  new ThreadState(
                      childId,
                      sessionId,
                      parent.threadId(),
                      parent.rootEntryId(),
                      SpawnTestSupport.HASH,
                      "child",
                      parent.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return childId;
        });
  }

  private static void setStopped(InMemoryHarnessStore store, UUID childId) {
    store.transaction(
        tx -> {
          ThreadState current = tx.threads().lock(childId).orElseThrow();
          tx.threads()
              .update(
                  new ThreadState(
                      current.id(),
                      current.sessionId(),
                      current.parentThreadId(),
                      current.headEntryId(),
                      current.creationRequestHash(),
                      current.name(),
                      current.rootThreadId(),
                      current.yoloEnabledBy(),
                      current.kind(),
                      current.constraints(),
                      ThreadExecutionControl.STOPPED,
                      current.inputThroughSequence(),
                      current.nextCommandSequence(),
                      current.version() + 1,
                      current.createdAt(),
                      T0.plusMillis(1)));
          return null;
        });
  }

  private static void registerUnconfirmed(
      InMemoryHarnessStore store, UUID threadId, UUID executionId) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits()
              .register(
                  ExecutionExitFixtures.fact(
                      executionId,
                      threadId,
                      TestIds.id(3),
                      1,
                      UUID.randomUUID(),
                      ExecutionExitKind.TOOL,
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      T0,
                      null,
                      null));
          return null;
        });
  }
}
