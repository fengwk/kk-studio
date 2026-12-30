package fun.fengwk.kkstudio.harness.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class JobWaitRemindersTest {
  private static final Instant WAIT_STARTED = Instant.parse("2026-05-01T00:00:00Z");
  private final InMemoryHarnessStore store = new InMemoryHarnessStore();
  private final TurnBaseline baseline = seedTurnBaseline(store);
  private final WorkTarget target = new WorkTarget(WorkTargetType.JOB_WAIT, baseline.threadId());
  private final AtomicInteger interval = new AtomicInteger(15);
  private final DriverRegistry drivers = new DriverRegistry(new FakeAgentDriver("builtin"));

  @Test
  void measuresWaitSeparatelyFromJobAgeAndSurvivesProcessorReplacementWithoutDuplicates() {
    var reminders = setupWaiting();
    store.setNow(WAIT_STARTED.plusSeconds(60));
    inTransaction(
        store, tx -> reminders.reserve(tx, tx.threads().lock(baseline.threadId()).orElseThrow()));
    assertEquals(
        WAIT_STARTED.plusSeconds(900),
        store.transaction(tx -> tx.work().find(target).orElseThrow().availableAt()));
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.JOB_WAIT,
                            UUID.randomUUID(),
                            Duration.ofMinutes(1),
                            UUID.randomUUID()))
            .isEmpty());
    store.setNow(WAIT_STARTED.plusSeconds(17 * 60));
    var claim = claim();
    var restarted =
        new JobWaitReminders(store, drivers, interval::get, "builtin", (thread, identity) -> {});
    restarted.process(claim);
    restarted.process(claim);
    var commands = store.transaction(tx -> tx.commands().listQueued(baseline.threadId()));
    assertEquals(1, commands.size());
    var notification = ((NotificationCommandPayload) commands.getFirst().payload()).notification();
    assertEquals(NotificationKind.JOB_WAIT_REMINDER, notification.kind());
    assertEquals(17L, notification.waitReminder().elapsedMinutes());
    assertEquals(22L, notification.waitReminder().jobs().getFirst().elapsedMinutes());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId())))
            .isPresent());
    assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
  }

  @Test
  void consumesDisabledReservationWithoutWakingTheParent() {
    setupWaiting();
    assertNoParentWork();
    store.setNow(WAIT_STARTED.plusSeconds(900));
    interval.set(0);
    new JobWaitReminders(
            store,
            drivers,
            interval::get,
            "builtin",
            (thread, identity) -> {
              throw new AssertionError("disabled reservation must not lock authorization");
            })
        .process(claim());
    assertNoWake();
  }

  @Test
  void revokedReservationIsConsumedWithoutWakingTheParent() {
    setupWaiting();
    assertNoParentWork();
    store.setNow(WAIT_STARTED.plusSeconds(900));
    new JobWaitReminders(
            store,
            drivers,
            interval::get,
            "builtin",
            (thread, identity) -> {
              throw new JobWaitReminders.AuthorizationDenied(new IllegalStateException("revoked"));
            })
        .process(claim());
    assertNoWake();
  }

  @Test
  void replacementInvalidatesPreviouslyClaimedTimerAndUsesNewDeadline() {
    var reminders = setupWaiting();
    Instant reentered = WAIT_STARTED.plusSeconds(900);
    store.setNow(reentered);
    var oldClaim = claim();
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          Long start = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      thread.sessionId(),
                      thread.headEntryId(),
                      resolvedTurnStartPayload(thread.id()),
                      tx.now()));
          Long end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      thread.sessionId(),
                      start,
                      new TurnEndPayload(
                          start, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      tx.now()));
          var closed = thread.advanceHead(end, tx.now());
          tx.threads().update(closed);
          reminders.reserve(tx, closed);
        });
    reminders.process(oldClaim);
    assertTrue(store.transaction(tx -> tx.commands().listQueued(baseline.threadId())).isEmpty());
    assertEquals(
        reentered.plusSeconds(900),
        store.transaction(tx -> tx.work().find(target).orElseThrow().availableAt()));
    store.setNow(reentered.plusSeconds(900));
    reminders.process(claim());
    assertEquals(1, store.transaction(tx -> tx.commands().listQueued(baseline.threadId())).size());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlyWakingCompletionDisplacesTheWait(boolean cancel) {
    var reminders = setupWaiting();
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          tx.threads().lock(baseline.threadId()).orElseThrow();
          var job =
              new ShellJob(
                  tx.nextId(),
                  baseline.threadId(),
                  baseline.turnStartEntryId(),
                  EnvironmentId.of(store.nextId()),
                  "call-2",
                  "Lint",
                  "{}",
                  ShellJobStatus.READY,
                  null,
                  null,
                  null,
                  tx.now(),
                  tx.now(),
                  null,
                  null,
                  tx.now().plusSeconds(3600));
          tx.shellJobs().insert(job);
          job = job.start(tx.now());
          tx.shellJobs().update(job);
          if (cancel) {
            job = job.requestCancellation(JobCancelReason.USER, tx.now());
            tx.shellJobs().update(job);
          }
          ShellJobs.finish(
              tx, job, cancel ? ShellJobStatus.CANCELLED : ShellJobStatus.SUCCEEDED, null);
        });
    store.setNow(WAIT_STARTED.plusSeconds(900));
    reminders.process(claim());
    var commands = store.transaction(tx -> tx.commands().listQueued(baseline.threadId()));
    assertEquals(cancel ? 2 : 1, commands.size());
    assertEquals(
        NotificationKind.JOB_RESULT,
        ((NotificationCommandPayload) commands.getFirst().payload()).notification().kind());
    if (cancel) {
      var reminder =
          ((NotificationCommandPayload) commands.getLast().payload()).notification().waitReminder();
      assertEquals(15, reminder.elapsedMinutes());
      assertEquals(1, reminder.jobs().size());
      assertEquals("Build", reminder.jobs().getFirst().title());
    }
  }

  @Test
  void combinesDirectLocalDelegationAndShellIntoOneReminder() {
    var reminders = setupWaiting();
    Long jobId = store.nextId();
    Long childId = store.nextId();
    var settings = StoreTestSupport.branchSettings();
    var local =
        new TurnIdentity(
            jobId,
            store.nextId(),
            store.nextId(),
            new TurnIdentity.AgentRef(settings.agentId(), store.nextId(), "local"),
            null,
            List.of(),
            1);
    SpawnTestSupport.acceptAndJoin(
        new HarnessRuntime(
            store,
            new DriverRegistry(new FakeAgentDriver("builtin"), new FakeAgentDriver("local")),
            () -> new CompactionConfig(20_000)),
        new SpawnTestSupport.Child(
            store.nextId(),
            childId,
            baseline.threadId(),
            new UserMessageCommandPayload(AgentMessage.user("work"), local, settings, "{}")),
        settings,
        SpawnTestSupport.Ticket.task(
            jobId, baseline.threadId(), null, SpawnTestSupport.HASH, "Local", 2, 3, 3),
        null);
    store.setNow(WAIT_STARTED.plusSeconds(900));
    reminders.process(claim());
    var commands = store.transaction(tx -> tx.commands().listQueued(baseline.threadId()));
    assertEquals(1, commands.size());
    var reminder =
        ((NotificationCommandPayload) commands.getFirst().payload()).notification().waitReminder();
    assertEquals(
        List.of(JobKind.SHELL, JobKind.SUBAGENT),
        reminder.jobs().stream().map(item -> item.kind()).toList());
    assertEquals(jobId.toString(), reminder.jobs().getLast().id());
  }

  private JobWaitReminders setupWaiting() {
    var reminders =
        new JobWaitReminders(store, drivers, interval::get, "builtin", (thread, identity) -> {});
    store.setNow(WAIT_STARTED);
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          Instant jobStart = WAIT_STARTED.minusSeconds(300);
          var job =
              new ShellJob(
                  tx.nextId(),
                  thread.id(),
                  baseline.turnStartEntryId(),
                  EnvironmentId.of(store.nextId()),
                  "call-1",
                  "Build",
                  "{}",
                  ShellJobStatus.READY,
                  null,
                  null,
                  null,
                  jobStart,
                  jobStart,
                  null,
                  null,
                  WAIT_STARTED.plusSeconds(3600));
          tx.shellJobs().insert(job);
          tx.shellJobs().update(job.start(jobStart));
          Long endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      thread.sessionId(),
                      thread.headEntryId(),
                      new TurnEndPayload(
                          baseline.turnStartEntryId(),
                          TurnEndOutcome.CANCELLED,
                          false,
                          TurnEndReason.HISTORY_CUT),
                      tx.now()));
          var closed = thread.advanceHead(endId, tx.now());
          tx.threads().update(closed);
          reminders.reserve(tx, closed);
        });
    return reminders;
  }

  private ClaimedWork claim() {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(
                    WorkTargetType.JOB_WAIT,
                    UUID.randomUUID(),
                    Duration.ofMinutes(1),
                    UUID.randomUUID())
                .orElseThrow());
  }

  private void assertNoParentWork() {
    WorkTarget parent = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    assertTrue(store.transaction(tx -> tx.work().find(parent)).isEmpty());
  }

  private void assertNoWake() {
    assertNoParentWork();
    assertTrue(store.transaction(tx -> tx.commands().listQueued(baseline.threadId())).isEmpty());
    assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
  }
}
