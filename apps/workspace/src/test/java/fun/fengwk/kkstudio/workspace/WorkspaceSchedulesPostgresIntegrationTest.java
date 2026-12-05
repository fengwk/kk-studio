package fun.fengwk.kkstudio.workspace;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.workspace.dto.ScheduleDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleDraftDTO;
import fun.fengwk.kkstudio.workspace.dto.SchedulePatchDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleRunDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleTargetDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleTriggerDTO.Frequency;
import fun.fengwk.kkstudio.workspace.dto.ScheduleTriggerDTO.Type;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Real PostgreSQL persistence coverage for schedule configuration, due work, and run history. */
@Testcontainers
class WorkspaceSchedulesPostgresIntegrationTest {
  private static final int RACE_TIMEOUT_SECONDS = 15;

  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .load()
        .migrate();
  }

  @BeforeEach
  void resetScheduleWork() {
    // claim() scans the entire mailbox, so no test may see another test's overdue schedule.
    var jdbc =
        JdbcClient.create(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    jdbc.sql("delete from durable_work where target_type='SCHEDULE'").update();
  }

  /** A schedule's configuration, due work, execution record, and deletion stay in sync. */
  @Test
  void scheduleCreateChangeDueDisableAndDelete() {
    try (var context = serviceContext()) {
      var jdbc = context.getBean(JdbcClient.class);
      var spaces = context.getBean(WorkspaceService.class);
      var schedules = context.getBean(WorkspaceSchedules.class);
      var owner = testUser(context, "schedule-lifecycle");
      var space =
          spaces.create(
              owner,
              UUID.randomUUID(),
              new WorkspaceService.Create("Schedules", "Root", null, null, false));
      spaces.addMember(owner, space.id(), owner.userId());
      UUID folder =
          jdbc.sql("select id from workspace_folder where workspace_id=:space")
              .param("space", space.id())
              .query(UUID.class)
              .single();
      jdbc.sql("insert into agent (name, config) values ('test-agent', '{}'::jsonb)").update();
      var target =
          new ScheduleTargetDTO(
              ScheduleTargetDTO.Type.NEW_SESSION, folder, "test-agent", null, null, null, null);
      var trigger =
          new ScheduleTriggerDTO(Type.REPEAT, Frequency.CRON, null, null, null, null, "* * * * *");
      UUID key = UUID.randomUUID();
      var created =
          schedules.create(
              owner,
              space.id(),
              key,
              new ScheduleDraftDTO("Daily check", "Check status", true, trigger, "UTC", target));
      assertEquals(1, created.version());
      assertEquals(owner.userId(), created.runAsUserId());
      assertNotNull(created.nextDueAt());
      assertEquals(created.id(), schedules.list(owner, space.id()).getFirst().id());
      assertEquals(
          1,
          jdbc.sql(
                  "select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(Integer.class)
              .single());

      jdbc.sql(
              "update durable_work set available_at=statement_timestamp() - interval '1 minute'"
                  + " where target_type='SCHEDULE' and target_id=:id")
          .param("id", created.id())
          .update();
      var previousConfigurationClaim = schedules.claim().orElseThrow();
      var claimedSchedule = schedules.list(owner, space.id()).getFirst();
      assertEquals(created.id(), claimedSchedule.id());
      assertNotNull(claimedSchedule.nextDueAt());
      var changedTrigger =
          new ScheduleTriggerDTO(
              Type.REPEAT, Frequency.CRON, null, null, null, null, "*/2 * * * *");
      var changed =
          schedules.patch(
              owner,
              space.id(),
              created.id(),
              new SchedulePatchDTO(
                  "1", "Changed", "Updated message", null, changedTrigger, null, null, null));
      assertEquals(2, changed.version());
      assertEquals("Changed", changed.title());
      assertEquals("Updated message", changed.message());
      assertTrue(changed.nextDueAt().isAfter(claimedSchedule.nextDueAt()));
      assertEquals(changedTrigger, changed.trigger());
      schedules.release(previousConfigurationClaim);
      assertTrue(
          jdbc.sql(
                  "select lease_token is null from durable_work"
                      + " where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(Boolean.class)
              .single());
      assertEquals(
          changed.nextDueAt(),
          jdbc.sql(
                  "select available_at from durable_work"
                      + " where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(OffsetDateTime.class)
              .single()
              .toInstant());
      schedules.patch(
          owner,
          space.id(),
          created.id(),
          new SchedulePatchDTO("2", null, null, null, trigger, null, null, null));

      jdbc.sql(
              "update durable_work set available_at=date_trunc('milliseconds', statement_timestamp() - interval '2 minutes') where target_type='SCHEDULE' and target_id=:id")
          .param("id", created.id())
          .update();
      var claim = schedules.claim().orElseThrow();
      assertEquals(created.id(), claim.targetId());
      String dueBeforeRelease =
          jdbc.sql(
                  "select available_at::text from durable_work where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(String.class)
              .single();
      // Returning an unprocessed schedule claim preserves its due time and makes it claimable
      // again.
      schedules.release(claim);
      assertEquals(
          dueBeforeRelease,
          jdbc.sql(
                  "select available_at::text from durable_work where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(String.class)
              .single());
      var reclaimed = schedules.claim().orElseThrow();
      assertEquals(created.id(), reclaimed.targetId());
      schedules.auto(reclaimed);
      var run = schedules.runs(owner, space.id(), created.id(), null).items().getFirst();
      assertEquals("SKIPPED", run.result().name());
      assertEquals("EXECUTION_NOT_SETTLED", run.reason());
      assertNotNull(run.scheduledAt());
      assertNotNull(schedules.list(owner, space.id()).getFirst().nextDueAt());

      var disabled =
          schedules.patch(
              owner,
              space.id(),
              created.id(),
              new SchedulePatchDTO("3", null, null, false, null, null, null, null));
      assertEquals(4, disabled.version());
      assertFalse(disabled.enabled());
      assertNull(disabled.nextDueAt());
      assertEquals(
          0,
          jdbc.sql(
                  "select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(Integer.class)
              .single());

      var enabled =
          schedules.patch(
              owner,
              space.id(),
              created.id(),
              new SchedulePatchDTO("4", null, null, true, null, null, null, null));
      assertEquals(5, enabled.version());
      assertTrue(enabled.enabled());
      assertNotNull(enabled.nextDueAt());
      assertEquals(
          1,
          jdbc.sql(
                  "select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(Integer.class)
              .single());

      schedules.delete(owner, space.id(), created.id(), 5);
      assertTrue(schedules.list(owner, space.id()).isEmpty());
      assertEquals(
          0,
          jdbc.sql(
                  "select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
              .param("id", created.id())
              .query(Integer.class)
              .single());
      assertEquals(
          0,
          jdbc.sql("select count(*) from workspace_schedule_run where schedule_id=:id")
              .param("id", created.id())
              .query(Integer.class)
              .single());
    }
  }

  /** Revocation is scoped to the assigned workspace and execution account. */
  @Test
  void workspaceRevocationAccountSuspensionTakeoverAndManualIdentity() {
    try (var context = serviceContext()) {
      var jdbc = context.getBean(JdbcClient.class);
      var spaces = context.getBean(WorkspaceService.class);
      var schedules = context.getBean(WorkspaceSchedules.class);
      var admin = testUser(context, "schedule-revocation-admin");
      var runner = testUser(context, "schedule-revocation-runner");
      var observer = testUser(context, "schedule-revocation-observer");
      UUID workspaceOne = createSpace(spaces, admin, "Schedule revocation one");
      UUID workspaceTwo = createSpace(spaces, admin, "Schedule revocation two");
      spaces.addMember(admin, workspaceOne, runner.userId());
      spaces.addMember(admin, workspaceOne, observer.userId());
      spaces.addMember(admin, workspaceTwo, runner.userId());
      spaces.addMember(admin, workspaceTwo, observer.userId());

      // A request key is idempotent per creator, not shared by all workspace members.
      UUID sharedCreateKey = UUID.randomUUID();
      var runnerScoped =
          createSchedule(
              jdbc,
              schedules,
              runner,
              workspaceOne,
              sharedCreateKey,
              "Actor-scoped creation",
              "schedule-actor-scoped-agent");
      var observerScoped =
          createSchedule(
              jdbc,
              schedules,
              observer,
              workspaceOne,
              sharedCreateKey,
              "Actor-scoped creation",
              "schedule-actor-scoped-agent");
      assertNotEquals(runnerScoped.id(), observerScoped.id());
      assertEquals(runner.userId(), runnerScoped.runAsUserId());
      assertEquals(observer.userId(), observerScoped.runAsUserId());

      // Other members can pause but not edit; explicit takeover leaves the task paused.
      var takeoverTarget =
          createSchedule(
              jdbc,
              schedules,
              runner,
              workspaceOne,
              UUID.randomUUID(),
              "Takeover target",
              "schedule-takeover-agent");
      assertThrows(
          DomainException.class,
          () ->
              schedules.patch(
                  observer,
                  workspaceOne,
                  takeoverTarget.id(),
                  new SchedulePatchDTO(
                      "1", "Unauthorized edit", null, null, null, null, null, null)));
      var paused =
          schedules.patch(
              observer,
              workspaceOne,
              takeoverTarget.id(),
              new SchedulePatchDTO("1", null, null, false, null, null, null, null));
      assertFalse(paused.enabled());
      assertEquals(
          "INVALID_SCHEDULE",
          assertThrows(
                  DomainException.class,
                  () ->
                      schedules.patch(
                          observer,
                          workspaceOne,
                          takeoverTarget.id(),
                          new SchedulePatchDTO("2", null, null, true, null, null, null, true)))
              .reason());
      var takenOver =
          schedules.patch(
              observer,
              workspaceOne,
              takeoverTarget.id(),
              new SchedulePatchDTO("2", null, null, null, null, null, null, true));
      assertEquals(observer.userId(), takenOver.runAsUserId());
      assertFalse(takenOver.enabled());

      var observerWorkspaceOneSchedule = observerScoped;
      var runnerWorkspaceTwoSchedule =
          createSchedule(
              jdbc,
              schedules,
              runner,
              workspaceTwo,
              UUID.randomUUID(),
              "Runner in workspace two",
              "schedule-w2-runner-agent");

      // The same manual key from two members is distinct and records each clicking identity.
      UUID manualKey = UUID.randomUUID();
      var runnerManual =
          schedules.run(runner, workspaceTwo, runnerWorkspaceTwoSchedule.id(), manualKey);
      var observerManual =
          schedules.run(observer, workspaceTwo, runnerWorkspaceTwoSchedule.id(), manualKey);
      assertEquals(runner.userId(), runnerManual.actorUserId());
      assertEquals(observer.userId(), observerManual.actorUserId());
      assertNotEquals(runnerManual.id(), observerManual.id());
      assertEquals(runner.userId(), runnerWorkspaceTwoSchedule.runAsUserId());

      // Revoking W1 access fences even a claim that already left the mailbox.
      jdbc.sql(
              "update durable_work set available_at='2000-01-01T00:00:00Z' where target_type='SCHEDULE' and target_id=:id")
          .param("id", runnerScoped.id())
          .update();
      var revokedClaim = schedules.claim().orElseThrow();
      assertEquals(runnerScoped.id(), revokedClaim.targetId());
      spaces.removeMember(admin, workspaceOne, runner.userId());
      schedules.auto(revokedClaim);
      assertTrue(schedules.runs(observer, workspaceOne, runnerScoped.id(), null).items().isEmpty());
      assertFalse(
          schedules.list(observer, workspaceOne).stream()
              .filter(schedule -> schedule.id().equals(runnerScoped.id()))
              .findFirst()
              .orElseThrow()
              .enabled());
      assertEquals(0, workCount(jdbc, runnerScoped.id()));
      assertTrue(
          schedules.list(observer, workspaceOne).stream()
              .filter(schedule -> schedule.id().equals(observerWorkspaceOneSchedule.id()))
              .findFirst()
              .orElseThrow()
              .enabled());
      assertEquals(1, workCount(jdbc, observerWorkspaceOneSchedule.id()));
      assertTrue(
          schedules.list(observer, workspaceTwo).stream()
              .filter(schedule -> schedule.id().equals(runnerWorkspaceTwoSchedule.id()))
              .findFirst()
              .orElseThrow()
              .enabled());
      assertEquals(1, workCount(jdbc, runnerWorkspaceTwoSchedule.id()));

      // Account suspension pauses the runner's W2 work and restoring access does not resume it.
      new TransactionTemplate(context.getBean(JdbcTransactionManager.class))
          .executeWithoutResult(
              status -> {
                jdbc.sql("update studio_user set disabled_at=statement_timestamp() where id=:user")
                    .param("user", runner.userId())
                    .update();
                context.getBean(WorkspaceScheduleSuspension.class).suspend(runner.userId());
              });
      assertFalse(
          schedules.list(observer, workspaceTwo).stream()
              .filter(schedule -> schedule.id().equals(runnerWorkspaceTwoSchedule.id()))
              .findFirst()
              .orElseThrow()
              .enabled());
      assertEquals(0, workCount(jdbc, runnerWorkspaceTwoSchedule.id()));
      jdbc.sql("update studio_user set disabled_at=null where id=:user")
          .param("user", runner.userId())
          .update();
      spaces.addMember(admin, workspaceOne, runner.userId());
      assertFalse(
          schedules.list(runner, workspaceTwo).stream()
              .filter(schedule -> schedule.id().equals(runnerWorkspaceTwoSchedule.id()))
              .findFirst()
              .orElseThrow()
              .enabled());
      assertEquals(0, workCount(jdbc, runnerWorkspaceTwoSchedule.id()));

      var fallbackSchedule =
          createSchedule(
              jdbc,
              schedules,
              runner,
              workspaceTwo,
              UUID.randomUUID(),
              "Fallback revocation target",
              "schedule-fallback-agent");
      jdbc.sql(
              "update durable_work set available_at='2000-01-01T00:00:00Z' where target_type='SCHEDULE' and target_id=:id")
          .param("id", fallbackSchedule.id())
          .update();
      var staleClaim = schedules.claim().orElseThrow();
      assertEquals(fallbackSchedule.id(), staleClaim.targetId());
      jdbc.sql("delete from workspace_member where workspace_id=:space and user_id=:user")
          .param("space", workspaceTwo)
          .param("user", runner.userId())
          .update();

      // A still-valid claim whose execution identity lost membership is fenced without a run.
      schedules.auto(staleClaim);
      var suspended =
          schedules.list(observer, workspaceTwo).stream()
              .filter(schedule -> schedule.id().equals(fallbackSchedule.id()))
              .findFirst()
              .orElseThrow();
      assertFalse(suspended.enabled());
      assertEquals(fallbackSchedule.version() + 1, suspended.version());
      assertEquals(0, workCount(jdbc, fallbackSchedule.id()));
      assertEquals(
          0,
          jdbc.sql("select count(*) from workspace_schedule_run where schedule_id=:id")
              .param("id", fallbackSchedule.id())
              .query(Integer.class)
              .single());
    }
  }

  /** A claimed automatic run and member removal must serialize on the workspace row. */
  @ParameterizedTest(name = "automatic run locks first: {0}")
  @ValueSource(booleans = {true, false})
  void automaticRunSerializesWithMemberRemoval(boolean automaticFirst) throws Exception {
    try (var context = serviceContext();
        var executor = Executors.newFixedThreadPool(2)) {
      var jdbc = context.getBean(JdbcClient.class);
      var spaces = context.getBean(WorkspaceService.class);
      var schedules = context.getBean(WorkspaceSchedules.class);
      var targets = context.getBean(ScheduleTargets.class);
      String suffix = automaticFirst ? "auto" : "revoke";
      var admin = testUser(context, "schedule-race-admin-" + suffix);
      var runner = testUser(context, "schedule-race-runner-" + suffix);
      UUID space = createSpace(spaces, admin, "Schedule member removal race");
      spaces.addMember(admin, space, admin.userId());
      spaces.addMember(admin, space, runner.userId());
      UUID scheduleId =
          createSchedule(
                  jdbc,
                  schedules,
                  runner,
                  space,
                  UUID.randomUUID(),
                  "Automatic run versus member removal",
                  "schedule-race-agent")
              .id();
      jdbc.sql(
              """
              update durable_work set available_at=date_trunc('minute', statement_timestamp())
              where target_type='SCHEDULE' and target_id=:id
              """)
          .param("id", scheduleId)
          .update();
      var claim = schedules.claim().orElseThrow();
      assertEquals(scheduleId, claim.targetId());

      var atSubmit = new CompletableFuture<Integer>();
      var removed = new CompletableFuture<Integer>();
      var allowSubmit = new CountDownLatch(automaticFirst ? 1 : 0);
      var allowRemovalCommit = new CountDownLatch(1);
      doAnswer(
              invocation -> {
                atSubmit.complete(backendPid(jdbc));
                awaitGate(allowSubmit, "submit");
                return insertSubmittedThread(jdbc);
              })
          .when(targets)
          .submit(any(), any(), any(), any(), any());
      var tx = new TransactionTemplate(context.getBean(JdbcTransactionManager.class));
      Runnable removeMember =
          () ->
              tx.executeWithoutResult(
                  status -> {
                    spaces.removeMember(admin, space, runner.userId());
                    removed.complete(backendPid(jdbc));
                    awaitGate(allowRemovalCommit, "member removal commit");
                  });
      try {
        Future<?> automatic;
        Future<?> removal;
        if (automaticFirst) {
          automatic = executor.submit(() -> schedules.auto(claim));
          int autoPid = atSubmit.get(RACE_TIMEOUT_SECONDS, SECONDS);
          removal = executor.submit(removeMember);
          awaitWorkspaceLockWait(autoPid);
          allowSubmit.countDown();
          automatic.get(RACE_TIMEOUT_SECONDS, SECONDS);
          removed.get(RACE_TIMEOUT_SECONDS, SECONDS);

          // While removal is uncommitted, a separate connection still sees the committed next Due.
          var run = schedules.runs(admin, space, scheduleId, null).items().getFirst();
          assertEquals(
              run.scheduledAt().plus(Duration.ofMinutes(1)),
              schedules.list(admin, space).getFirst().nextDueAt());
        } else {
          removal = executor.submit(removeMember);
          int removalPid = removed.get(RACE_TIMEOUT_SECONDS, SECONDS);
          automatic = executor.submit(() -> schedules.auto(claim));
          awaitWorkspaceLockWait(removalPid);
        }
        allowRemovalCommit.countDown();
        removal.get(RACE_TIMEOUT_SECONDS, SECONDS);
        automatic.get(RACE_TIMEOUT_SECONDS, SECONDS);
      } finally {
        allowSubmit.countDown();
        allowRemovalCommit.countDown();
      }

      Instant pgNow =
          jdbc.sql("select statement_timestamp()").query(OffsetDateTime.class).single().toInstant();
      assertTrue(
          claim.leaseUntil().isAfter(pgNow), "The race must finish before the claim expires");
      verify(targets, times(automaticFirst ? 1 : 0)).submit(any(), any(), any(), any(), any());
      var runs = schedules.runs(admin, space, scheduleId, null).items();
      assertEquals(automaticFirst ? 1 : 0, runs.size());
      if (automaticFirst) {
        var run = runs.getFirst();
        assertEquals(runner.userId(), run.actorUserId());
        assertEquals(ScheduleRunDTO.Result.SUBMITTED, run.result());
        assertNull(run.reason());
      }
      assertFalse(spaces.allows(runner, space));
      var paused = schedules.list(admin, space).getFirst();
      assertFalse(paused.enabled());
      assertNull(paused.nextDueAt());
      assertEquals(0, workCount(jdbc, scheduleId));
    }
  }

  /**
   * A rejected automatic submission rolls back writes and preserves the next overdue occurrence.
   */
  @Test
  void rejectedAutomaticSubmissionRollsBackAndAdvancesFromRejectedOccurrence() {
    try (var context = serviceContext(true)) {
      var jdbc = context.getBean(JdbcClient.class);
      var spaces = context.getBean(WorkspaceService.class);
      var schedules = context.getBean(WorkspaceSchedules.class);
      var actor = testUser(context, "schedule-auto-rejection");
      UUID space = createSpace(spaces, actor, "Schedule auto rejection");
      spaces.addMember(actor, space, actor.userId());
      var schedule =
          createSchedule(
              jdbc,
              schedules,
              actor,
              space,
              UUID.randomUUID(),
              "Rejected automatic run",
              "schedule-auto-rejection-agent");

      Instant pgMinute =
          jdbc.sql("select date_trunc('minute', statement_timestamp())")
              .query(OffsetDateTime.class)
              .single()
              .toInstant();
      Instant rejectedAt = pgMinute.minus(Duration.ofMinutes(3));
      jdbc.sql(
              "update durable_work set available_at=:due"
                  + " where target_type='SCHEDULE' and target_id=:id")
          .param("due", rejectedAt.atOffset(ZoneOffset.UTC))
          .param("id", schedule.id())
          .update();
      var claim = schedules.claim().orElseThrow();
      assertEquals(schedule.id(), claim.targetId());

      var repository = context.getBean(ScheduleRepository.class);
      var fixedClock = new AtomicBoolean(true);
      var completionStatus = new AtomicInteger(-1);
      doAnswer(invocation -> fixedClock.get() ? rejectedAt : invocation.callRealMethod())
          .when(repository)
          .now();
      var targets = context.getBean(ScheduleTargets.class);
      doAnswer(
              invocation -> {
                jdbc.sql("update workspace_schedule set title='rolled back' where id=:id")
                    .param("id", schedule.id())
                    .update();
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCompletion(int status) {
                        completionStatus.set(status);
                        fixedClock.set(false);
                      }
                    });
                throw DomainException.validationReason(
                    "TEST_SUBMISSION_REJECTED", "Submission rejected for integration test");
              })
          .when(targets)
          .submit(
              any(StudioPrincipal.class),
              eq(space),
              any(ScheduleDTO.class),
              any(UUID.class),
              nullable(UUID.class));

      schedules.auto(claim);

      assertEquals(TransactionSynchronization.STATUS_ROLLED_BACK, completionStatus.get());
      assertFalse(fixedClock.get());
      assertEquals(
          "Rejected automatic run",
          jdbc.sql("select title from workspace_schedule where id=:id")
              .param("id", schedule.id())
              .query(String.class)
              .single());
      var run = schedules.runs(actor, space, schedule.id(), null).items().getFirst();
      assertEquals(ScheduleRunDTO.Result.NOT_SUBMITTED, run.result());
      assertEquals(actor.userId(), run.actorUserId());
      assertEquals(rejectedAt, run.scheduledAt());

      Instant nextDue =
          jdbc.sql(
                  "select available_at from durable_work"
                      + " where target_type='SCHEDULE' and target_id=:id")
              .param("id", schedule.id())
              .query(OffsetDateTime.class)
              .single()
              .toInstant();
      assertEquals(rejectedAt.plus(Duration.ofMinutes(1)), nextDue);
      Instant actualPgNow =
          jdbc.sql("select statement_timestamp()").query(OffsetDateTime.class).single().toInstant();
      assertFalse(nextDue.isAfter(actualPgNow));
    }
  }

  /** Manual rejection compensation must reauthorize after its failed submission transaction. */
  @Test
  void manualRejectionDoesNotRecordAfterMembershipIsRevoked() {
    try (var context = serviceContext()) {
      var jdbc = context.getBean(JdbcClient.class);
      var spaces = context.getBean(WorkspaceService.class);
      var schedules = context.getBean(WorkspaceSchedules.class);
      var actor = testUser(context, "schedule-manual-rejection");
      UUID space = createSpace(spaces, actor, "Schedule manual rejection");
      spaces.addMember(actor, space, actor.userId());
      var schedule =
          createSchedule(
              jdbc,
              schedules,
              actor,
              space,
              UUID.randomUUID(),
              "Rejected manual run",
              "schedule-manual-rejection-agent");
      var completionStatus = new AtomicInteger(-1);
      var deletedMemberships = new AtomicInteger(-1);
      var targets = context.getBean(ScheduleTargets.class);
      doAnswer(
              invocation -> {
                jdbc.sql("update workspace_schedule set title='rolled back' where id=:id")
                    .param("id", schedule.id())
                    .update();
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCompletion(int status) {
                        completionStatus.set(status);
                        deletedMemberships.set(
                            deleteMembershipIndependently(space, actor.userId()));
                      }
                    });
                throw DomainException.validationReason(
                    "TEST_SUBMISSION_REJECTED", "Submission rejected for integration test");
              })
          .when(targets)
          .submit(
              any(StudioPrincipal.class),
              eq(space),
              any(ScheduleDTO.class),
              any(UUID.class),
              nullable(UUID.class));

      assertThrows(
          DomainException.class,
          () -> schedules.run(actor, space, schedule.id(), UUID.randomUUID()));

      assertEquals(TransactionSynchronization.STATUS_ROLLED_BACK, completionStatus.get());
      assertEquals(1, deletedMemberships.get());
      assertEquals(
          "Rejected manual run",
          jdbc.sql("select title from workspace_schedule where id=:id")
              .param("id", schedule.id())
              .query(String.class)
              .single());
      assertEquals(
          0,
          jdbc.sql("select count(*) from workspace_schedule_run where schedule_id=:id")
              .param("id", schedule.id())
              .query(Integer.class)
              .single());
    }
  }

  /** A scheduled directory target rejects deletion with the shared conflict rule. */
  @Test
  void scheduledFolderCannotBeDeleted() {
    try (var context = serviceContext()) {
      var jdbc = context.getBean(JdbcClient.class);
      var spaces = context.getBean(WorkspaceService.class);
      var schedules = context.getBean(WorkspaceSchedules.class);
      var folders = context.getBean(FolderService.class);
      var owner = testUser(context, "schedule-folder-reference");
      var space =
          spaces.create(
              owner,
              UUID.randomUUID(),
              new WorkspaceService.Create("Schedule folder references", "Root", null, null, false));
      spaces.addMember(owner, space.id(), owner.userId());
      UUID folder =
          jdbc.sql("select id from workspace_folder where workspace_id=:space")
              .param("space", space.id())
              .query(UUID.class)
              .single();
      String agentName = "folder-guard-agent";
      jdbc.sql("insert into agent (name, config) values (:name, '{}'::jsonb)")
          .param("name", agentName)
          .update();
      var target =
          new ScheduleTargetDTO(
              ScheduleTargetDTO.Type.NEW_SESSION, folder, agentName, null, null, null, null);
      var trigger =
          new ScheduleTriggerDTO(Type.REPEAT, Frequency.CRON, null, null, null, null, "* * * * *");
      schedules.create(
          owner,
          space.id(),
          UUID.randomUUID(),
          new ScheduleDraftDTO("Daily check", "Check status", true, trigger, "UTC", target));

      var error =
          assertThrows(DomainException.class, () -> folders.delete(owner, space.id(), folder, 0));
      assertEquals(DomainErrorCode.CONFLICT, error.code());
      assertEquals("RESOURCE_IN_USE", error.reason());
    }
  }

  private static UUID createSpace(WorkspaceService spaces, StudioPrincipal admin, String title) {
    return spaces
        .create(
            admin,
            UUID.randomUUID(),
            new WorkspaceService.Create(title + " " + UUID.randomUUID(), "Root", null, null, false))
        .id();
  }

  private static ScheduleDTO createSchedule(
      JdbcClient jdbc,
      WorkspaceSchedules schedules,
      StudioPrincipal actor,
      UUID space,
      UUID key,
      String title,
      String agentName) {
    UUID folder =
        jdbc.sql("select id from workspace_folder where workspace_id=:space")
            .param("space", space)
            .query(UUID.class)
            .single();
    jdbc.sql(
            "insert into agent (name, config) values (:name, '{}'::jsonb) on conflict (name)"
                + " do nothing")
        .param("name", agentName)
        .update();
    var target =
        new ScheduleTargetDTO(
            ScheduleTargetDTO.Type.NEW_SESSION, folder, agentName, null, null, null, null);
    var trigger =
        new ScheduleTriggerDTO(Type.REPEAT, Frequency.CRON, null, null, null, null, "* * * * *");
    return schedules.create(
        actor,
        space,
        key,
        new ScheduleDraftDTO(title, "Check status", true, trigger, "UTC", target));
  }

  private static int backendPid(JdbcClient jdbc) {
    return jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
  }

  private static void awaitWorkspaceLockWait(int blockerPid) throws SQLException {
    try (var connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var statement =
            connection.prepareStatement(
                """
                select exists (
                  select 1 from pg_stat_activity
                  where datname=current_database() and wait_event_type='Lock'
                    and query like '%from workspace w%for update%'
                    and ? = any(pg_blocking_pids(pid))
                )
                """)) {
      statement.setInt(1, blockerPid);
      statement.setQueryTimeout(RACE_TIMEOUT_SECONDS);
      long deadline = System.nanoTime() + SECONDS.toNanos(RACE_TIMEOUT_SECONDS);
      while (System.nanoTime() < deadline) {
        try (var result = statement.executeQuery()) {
          if (result.next() && result.getBoolean(1)) {
            return;
          }
        }
      }
    }
    throw new AssertionError(
        "No workspace row lock wait blocked by PostgreSQL backend " + blockerPid);
  }

  private static void awaitGate(CountDownLatch gate, String step) {
    try {
      assertTrue(
          gate.await(2 * RACE_TIMEOUT_SECONDS, SECONDS), "Timed out waiting to release " + step);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted waiting to release " + step, ex);
    }
  }

  private static UUID insertSubmittedThread(JdbcClient jdbc) {
    // The successful submit stub writes a local thread for the run's output foreign key.
    return jdbc.sql(
            """
            with session as (
              insert into harness_session (id, name, created_at)
              values (gen_random_uuid(), 'Scheduled session', statement_timestamp()) returning id
            ), entry as (
              insert into harness_entry (id, session_id, entry_type, payload, created_at)
              select gen_random_uuid(), id, 'ROOT', '{}', statement_timestamp() from session
              returning id, session_id
            )
            insert into harness_thread
              (id, session_id, head_entry_id, creation_request_hash, name, root_thread_id, kind,
               constraints, execution_control, next_command_sequence, version, created_at, updated_at)
            select :thread, session_id, id, repeat('a', 64), 'Scheduled thread', :thread, 'USER',
                   '{"maxOutputTokens":null,"allowAutoCompaction":true}', 'RUNNABLE', 1, 0,
                   statement_timestamp(), statement_timestamp()
            from entry returning id
            """)
        .param("thread", UUID.randomUUID())
        .query(UUID.class)
        .single();
  }

  private static int deleteMembershipIndependently(UUID spaceId, UUID userId) {
    try (var connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var statement =
            connection.prepareStatement(
                "delete from workspace_member where workspace_id=? and user_id=?")) {
      statement.setObject(1, spaceId);
      statement.setObject(2, userId);
      return statement.executeUpdate();
    } catch (SQLException ex) {
      throw new AssertionError("Could not revoke membership after rejected submission", ex);
    }
  }

  private static int workCount(JdbcClient jdbc, UUID scheduleId) {
    return jdbc.sql(
            "select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
        .param("id", scheduleId)
        .query(Integer.class)
        .single();
  }

  private static StudioPrincipal testUser(
      AnnotationConfigApplicationContext context, String username) {
    UUID id = UUID.randomUUID();
    context
        .getBean(JdbcClient.class)
        .sql(
            """
        insert into studio_user (id, username, role, password_hash)
        values (:id, :username, 'ADMIN', '{noop}workspace-test-password')
        """)
        .param("id", id)
        .param("username", username)
        .update();
    return new StudioPrincipal(id, username, StudioRole.ADMIN);
  }

  private static AnnotationConfigApplicationContext serviceContext() {
    return serviceContext(false);
  }

  private static AnnotationConfigApplicationContext serviceContext(boolean spyScheduleRepository) {
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    var context = new AnnotationConfigApplicationContext();
    context.register(
        TransactionConfig.class,
        WorkspaceService.class,
        FolderService.class,
        WorkspacePlacements.class,
        WorkspaceResourceOwnership.class,
        WorkspaceSchedules.class,
        WorkspaceScheduleSuspension.class,
        StudioUserLock.class);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.registerBean(
        JdbcTransactionManager.class, () -> new JdbcTransactionManager(dataSource));
    context.registerBean(HarnessPlacementQuery.class, () -> mock(HarnessPlacementQuery.class));
    context.registerBean(StudioAccountService.class, () -> mock(StudioAccountService.class));
    context.registerBean(ScheduleTargets.class, () -> mock(ScheduleTargets.class));
    if (spyScheduleRepository) {
      context.registerBean(
          ScheduleRepository.class,
          () ->
              spy(
                  new ScheduleRepository(
                      context.getBean(JdbcClient.class),
                      context.getBean(HarnessPlacementQuery.class),
                      context.getBean(WorkspacePlacements.class))));
    } else {
      context.register(ScheduleRepository.class);
    }
    context.refresh();
    return context;
  }

  @EnableTransactionManagement(proxyTargetClass = true)
  static class TransactionConfig {}
}
