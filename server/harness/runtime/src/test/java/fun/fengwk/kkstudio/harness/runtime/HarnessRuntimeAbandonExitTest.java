package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitAbandonment.Target;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;

class HarnessRuntimeAbandonExitTest {
  private static final UUID ACTOR = new UUID(1L, 1L);
  private static final UUID OTHER_ACTOR = new UUID(1L, 2L);
  private final InMemoryHarnessStore store = new InMemoryHarnessStore();
  private final HarnessRuntime runtime =
      HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  private final UUID threadId = seedBaseline(store).threadId();

  @Test
  void abandonmentRequiresStoppedOwnershipAndCurrentVersion() {
    var fact = register(threadId, ACTOR);
    var target = runtime.findExecutionAbandonmentTarget(threadId, fact.executionId()).orElseThrow();
    var runningVersion = runtime.getThreadSnapshot(threadId).thread().version();
    assertEquals(
        "EXIT_ABANDON_NOT_APPLICABLE",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.abandonExecution(
                        threadId, fact.executionId(), ACTOR, target, runningVersion))
            .reason());
    long stopped = stop(threadId);
    var foreign = register(seedBaseline(store).threadId(), ACTOR);
    assertTrue(runtime.findExecutionAbandonmentTarget(threadId, foreign.executionId()).isEmpty());
    assertEquals(
        "EXIT_ABANDON_NOT_APPLICABLE",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.abandonExecution(
                        threadId, foreign.executionId(), ACTOR, target, stopped))
            .reason());
    assertEquals(
        "STALE_VERSION",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.abandonExecution(
                        threadId, fact.executionId(), ACTOR, target, stopped - 1))
            .reason());
    assertEquals(ExecutionExitState.UNCONFIRMED, load(fact).state());
  }

  @Test
  void onlyOriginalActorCanAbandonOrReplayEvenAfterAnotherTurn() {
    var fact = register(threadId, ACTOR);
    var target = runtime.findExecutionAbandonmentTarget(threadId, fact.executionId()).orElseThrow();
    long stopped = stop(threadId);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () ->
                    runtime.abandonExecution(
                        threadId, fact.executionId(), OTHER_ACTOR, target, stopped))
            .code());
    runtime.abandonExecution(threadId, fact.executionId(), ACTOR, target, stopped);
    assertEquals(stopped + 1, runtime.getThreadSnapshot(threadId).thread().version());
    assertEquals(ExecutionExitState.ABANDONED, load(fact).state());
    assertEquals(T0, load(fact).abandonedAt());
    assertNull(load(fact).confirmedAt());
    assertTrue(runtime.getThreadSnapshot(threadId).unconfirmedExecutions().isEmpty());
    runtime.abandonExecution(threadId, fact.executionId(), ACTOR, target, 0L);
    assertEquals(stopped + 1, runtime.getThreadSnapshot(threadId).thread().version());
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          return tx.exits().confirm(fact, ExecutionExitState.STUDIO_EXITED, T0.plusMillis(1));
        });
    assertEquals(ExecutionExitState.STUDIO_EXITED, load(fact).state());
    assertEquals(T0, load(fact).abandonedAt());
    assertEquals(T0.plusMillis(1), load(fact).confirmedAt());
    var next = register(threadId, OTHER_ACTOR);
    var nextTarget =
        runtime.findExecutionAbandonmentTarget(threadId, next.executionId()).orElseThrow();
    assertEquals(
        target, runtime.findExecutionAbandonmentTarget(threadId, fact.executionId()).orElseThrow());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () ->
                    runtime.abandonExecution(
                        threadId, fact.executionId(), OTHER_ACTOR, nextTarget, 0L))
            .code());
    runtime.abandonExecution(threadId, fact.executionId(), ACTOR, target, 0L);
    assertEquals(ExecutionExitState.UNCONFIRMED, load(next).state());
  }

  @Test
  void abandonmentRejectsUnknownThreadExecutionAndNegativeVersion() {
    Target unused = null;
    var missingThread =
        assertThrows(
            DomainException.class,
            () ->
                runtime.abandonExecution(UUID.randomUUID(), UUID.randomUUID(), ACTOR, unused, 0L));
    assertEquals("thread", missingThread.resource());
    var missingExecution =
        assertThrows(
            DomainException.class,
            () -> runtime.abandonExecution(threadId, UUID.randomUUID(), ACTOR, unused, 0L));
    assertEquals("execution", missingExecution.resource());
    assertEquals(
        DomainErrorCode.VALIDATION,
        assertThrows(
                DomainException.class,
                () -> runtime.abandonExecution(threadId, UUID.randomUUID(), ACTOR, unused, -1L))
            .code());
  }

  private long stop(UUID thread) {
    long version = runtime.getThreadSnapshot(thread).thread().version();
    return runtime
        .stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(thread, UUID.randomUUID(), version)))
        .thread()
        .version();
  }

  private ExecutionExitFact load(ExecutionExitFact fact) {
    return store.transaction(tx -> tx.exits().find(fact.executionId()).orElseThrow());
  }

  private ExecutionExitFact register(UUID threadId, UUID actor) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          UUID start = tx.nextId();
          UUID message = tx.nextId();
          var settings = branchSettings();
          var identity =
              new TurnIdentity(
                  tx.nextId(),
                  actor,
                  new TurnIdentity.AgentSnapshot(
                      TestIds.id(1000), actor, "1", settings.execution().driver(), settings, "{}"),
                  null,
                  "test-grant",
                  thread.headEntryId(),
                  0);
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      thread.sessionId(),
                      thread.headEntryId(),
                      new TurnStartPayload(
                          TurnStartReason.INPUT,
                          settings,
                          threadId,
                          null,
                          null,
                          null,
                          null,
                          null,
                          identity),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      message,
                      thread.sessionId(),
                      start,
                      new MessagePayload(AgentMessage.user("question"), null, null),
                      T0));
          tx.threads().update(thread.advanceHead(message, T0));
          return tx.exits()
              .register(
                  new ExecutionExitFact(
                      tx.nextId(),
                      threadId,
                      start,
                      tx.nextId(),
                      1,
                      UUID.randomUUID(),
                      ExecutionExitKind.TOOL,
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      T0,
                      null,
                      null));
        });
  }
}
