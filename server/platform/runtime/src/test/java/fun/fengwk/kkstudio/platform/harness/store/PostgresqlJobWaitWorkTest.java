package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.processor.JobWaitReminders;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore.JobWait;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

class PostgresqlJobWaitWorkTest {
  @Test
  void consumesOneDueClaimWithItsNumericControlAndPublishesOneOrderedNotification() {
    var store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var baseline = seedTurnBaseline(store);
    Long thread = baseline.threadId();
    Long environment = store.nextId();
    PostgresqlHarnessStoreFixture.seedEnvironment(environment);
    var target = new WorkTarget(WorkTargetType.JOB_WAIT, thread);
    Long jobId =
        store.transaction(
            tx -> {
              tx.threads().lockTree(thread);
              var parent = tx.threads().lock(thread).orElseThrow();
              var start =
                  (TurnStartPayload)
                      tx.entries().find(baseline.turnStartEntryId()).orElseThrow().payload();
              var now = tx.now();
              var job =
                  new ShellJob(
                      tx.nextId(),
                      thread,
                      baseline.turnStartEntryId(),
                      EnvironmentId.of(environment),
                      "call",
                      "Build",
                      "{}",
                      ShellJobStatus.READY,
                      null,
                      null,
                      null,
                      now.minusSeconds(1800),
                      now.minusSeconds(1800),
                      null,
                      null,
                      now.plusSeconds(3600));
              tx.shellJobs().insert(job);
              tx.shellJobs().update(job.start(job.createdAt()));
              Long end = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          end,
                          parent.sessionId(),
                          parent.headEntryId(),
                          new TurnEndPayload(
                              baseline.turnStartEntryId(),
                              TurnEndOutcome.CANCELLED,
                              false,
                              TurnEndReason.HISTORY_CUT),
                          now));
              tx.threads().update(parent.advanceHead(end, now));
              tx.work()
                  .putJobWait(
                      thread,
                      new JobWait(
                          baseline.turnStartEntryId(),
                          start.identity().controlId(),
                          now.minusSeconds(960)));
              tx.work().requestAt(target, now.minusSeconds(60));
              return job.id();
            });
    var reopened = PostgresqlHarnessStoreFixture.create();
    var reminders =
        new JobWaitReminders(
            reopened,
            builtinRegistry(reopened, (threadId, rootSessionId, path, preparationJson) -> null),
            () -> 15,
            "builtin",
            (parent, identity) -> assertEquals(thread, parent.id()));
    var claim =
        reopened.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.JOB_WAIT, UUID.randomUUID(), Duration.ofSeconds(30), null)
                    .orElseThrow());
    reminders.process(claim);
    reminders.process(claim);
    inTransaction(
        reopened,
        tx -> {
          var commands = tx.commands().listQueued(thread);
          assertEquals(1, commands.size());
          var notification =
              ((NotificationCommandPayload) commands.getFirst().payload()).notification();
          assertEquals(NotificationKind.JOB_WAIT_REMINDER, notification.kind());
          assertEquals(thread, notification.sourceThreadId());
          assertTrue(notification.waitReminder().elapsedMinutes() >= 16);
          assertEquals(jobId.toString(), notification.waitReminder().jobs().getFirst().id());
          assertTrue(tx.work().find(target).isEmpty());
          assertTrue(tx.work().find(new WorkTarget(WorkTargetType.THREAD, thread)).isPresent());
        });
  }

  @Test
  void jobWaitViewRejectsForeignAndClosedAccessBeforeJdbc() {
    PostgresqlHarnessStoreFixture.resetAndCreate();
    var queries = new AtomicInteger();
    var store =
        PostgresqlHarnessStoreFixture.create(
            PostgresqlEntryPathCteCounter.countingDataSource(
                PostgresqlHarnessStoreFixture.dataSource(),
                queries,
                sql -> sql.contains("harness_job_wait")));
    var baseline = seedTurnBaseline(store);
    Long thread = baseline.threadId();
    var wait = new JobWait(baseline.turnStartEntryId(), store.nextId(), Instant.EPOCH);
    var view =
        store.transaction(
            tx -> {
              tx.threads().lockTree(thread);
              tx.threads().lock(thread).orElseThrow();
              var work = tx.work();
              assertTrue(work.findJobWait(thread).isEmpty());
              assertEquals(1, queries.get());
              CompletableFuture.runAsync(
                      () ->
                          assertAll(
                              () ->
                                  assertThrows(
                                      IllegalStateException.class, () -> work.findJobWait(thread)),
                              () -> assertEquals(1, queries.get())))
                  .join();
              return work;
            });
    assertAll(
        () -> assertThrows(IllegalStateException.class, () -> view.findJobWait(thread)),
        () -> assertThrows(IllegalStateException.class, () -> view.putJobWait(thread, wait)),
        () -> assertEquals(1, queries.get()));
  }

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
