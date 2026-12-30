package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.spi.store.WorkStore.JobWait;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.util.UUID;

class PostgresqlJobWaitWorkTest {
  @Test
  void reservationAndSeparateDeadlineSurviveReopeningTheStore() {
    var store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var baseline = seedTurnBaseline(store);
    Long thread = baseline.threadId();
    var reminder = new WorkTarget(WorkTargetType.JOB_WAIT, thread);
    var normal = new WorkTarget(WorkTargetType.THREAD, thread);
    JobWait wait =
        store.transaction(
            tx -> {
              tx.threads().lockTree(thread);
              tx.threads().lock(thread).orElseThrow();
              var reservation = new JobWait(baseline.turnStartEntryId(), tx.nextId(), tx.now());
              tx.work().request(normal);
              tx.work().putJobWait(thread, reservation);
              tx.work().requestAt(reminder, reservation.startedAt().plusSeconds(900));
              return reservation;
            });
    var reopened = PostgresqlHarnessStoreFixture.create(PostgresqlHarnessStoreFixture.dataSource());
    inTransaction(
        reopened,
        tx -> {
          assertEquals(wait, tx.work().findJobWait(thread).orElseThrow());
          assertEquals(
              wait.startedAt().plusSeconds(900),
              tx.work().find(reminder).orElseThrow().availableAt());
          assertTrue(
              tx.work()
                  .claimNext(
                      WorkTargetType.JOB_WAIT, UUID.randomUUID(), Duration.ofSeconds(30), null)
                  .isEmpty());
          assertEquals(
              normal,
              tx.work()
                  .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null)
                  .orElseThrow()
                  .target());
        });
  }
}
