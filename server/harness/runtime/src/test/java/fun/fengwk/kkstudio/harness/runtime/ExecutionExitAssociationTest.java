package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.util.UUID;

/** Explicit execution-to-turn association validation and remote inheritance tests. */
class ExecutionExitAssociationTest {

  @Test
  void explicitRegistrationRequiresOwnedTurnStartAndRemoteInheritsParent() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.TurnBaseline baseline = HarnessRuntimeTestSupport.seedOpenTurn(store);
    Long parentId = TestIds.id(101);
    Long invocationId = TestIds.id(102);
    UUID leaseToken = TestIds.key(103);

    ExecutionExitFact parent =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              return ExecutionExitLedger.register(
                  tx,
                  parentId,
                  baseline.threadId(),
                  invocationId,
                  1,
                  leaseToken,
                  ExecutionExitKind.DRIVER,
                  null,
                  null,
                  baseline.turnStartEntryId());
            });

    assertEquals(baseline.turnStartEntryId(), parent.turnStartEntryId());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  return ExecutionExitLedger.register(
                      tx,
                      TestIds.id(104),
                      baseline.threadId(),
                      TestIds.id(105),
                      1,
                      leaseToken,
                      ExecutionExitKind.DRIVER,
                      null,
                      null,
                      baseline.rootEntryId());
                }));

    ExecutionExitFact remote =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              return ExecutionExitLedger.register(
                  tx,
                  TestIds.id(106),
                  baseline.threadId(),
                  invocationId,
                  1,
                  leaseToken,
                  ExecutionExitKind.REMOTE,
                  parentId,
                  EnvironmentId.of(TestIds.id(107)));
            });
    assertEquals(parent.turnStartEntryId(), remote.turnStartEntryId());
    assertFalse(parent.identity().equals(remote.identity()));
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId());
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  ExecutionExitLedger.register(
                      tx,
                      TestIds.id(109),
                      baseline.threadId(),
                      invocationId,
                      1,
                      leaseToken,
                      ExecutionExitKind.REMOTE,
                      TestIds.id(199),
                      EnvironmentId.of(TestIds.id(107))));
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  ExecutionExitLedger.register(
                      tx,
                      TestIds.id(109),
                      baseline.threadId(),
                      invocationId,
                      1,
                      leaseToken,
                      ExecutionExitKind.REMOTE,
                      parentId,
                      EnvironmentId.of(TestIds.id(107)),
                      baseline.rootEntryId()));
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  ExecutionExitLedger.register(
                      tx,
                      TestIds.id(109),
                      baseline.threadId(),
                      invocationId,
                      1,
                      leaseToken,
                      ExecutionExitKind.DRIVER,
                      null,
                      null,
                      TestIds.id(199)));
          return null;
        });
  }
}
