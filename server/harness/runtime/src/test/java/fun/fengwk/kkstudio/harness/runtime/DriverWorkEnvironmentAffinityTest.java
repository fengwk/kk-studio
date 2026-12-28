package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedOpenTurn;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessTransaction;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.util.UUID;

/**
 * Driver Work can retain and route its declared environment affinity through the typed Work store.
 */
class DriverWorkEnvironmentAffinityTest {

  private static final UUID NODE_ID = id(10L);
  private static final UUID WORK_ID = id(11L);
  private static final UUID LEASE_TOKEN = id(12L);
  private static final EnvironmentId ENVIRONMENT_ID =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");

  @Test
  void persistsReadsAndRoutesEnvironmentAffineDriverWork() {
    InMemoryHarnessStore store =
        new InMemoryHarnessStore(
            (nodeId, environmentId, now) ->
                NODE_ID.equals(nodeId) && ENVIRONMENT_ID.equals(environmentId));
    store.setNow(T5);
    HarnessRuntimeTestSupport.TurnBaseline baseline = seedOpenTurn(store);
    WorkTargetType writerType = WorkTargetType.driver("LOCAL_EXECUTION", true, 1);
    WorkTarget target = new WorkTarget(writerType, WORK_ID);

    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          ((InMemoryHarnessTransaction) tx)
              .insertDriverRow(WORK_ID, baseline.threadId(), new Object());
          tx.work().request(target, ENVIRONMENT_ID);
          return null;
        });

    // Construct a separate type instance as a different Driver/storage boundary would.
    WorkTargetType readerType = WorkTargetType.driver("LOCAL_EXECUTION", true, 1);
    WorkTarget readerTarget = new WorkTarget(readerType, WORK_ID);
    Work persisted = store.transaction(tx -> tx.work().find(readerTarget).orElseThrow());
    assertEquals(readerTarget, persisted.target());
    assertEquals(ENVIRONMENT_ID, persisted.requiredEnvironmentId());

    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(readerType, LEASE_TOKEN, Duration.ofSeconds(30), id(13L)))
            .isEmpty());

    ClaimedWork claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(readerType, LEASE_TOKEN, Duration.ofSeconds(30), NODE_ID)
                    .orElseThrow());
    assertEquals(target, claim.target());
    assertEquals(ENVIRONMENT_ID, claim.requiredEnvironmentId());
  }
}
