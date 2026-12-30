package fun.fengwk.kkstudio.chatspace;

import static fun.fengwk.kkstudio.chatspace.ChatSpaceTestIds.nextId;
import static fun.fengwk.kkstudio.chatspace.ExecutionTestRequests.admitted;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.ToStringSerializer;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerType;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlWorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

@Testcontainers
class ChatSpaceSchedulesPostgresIntegrationTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static DriverManagerDataSource dataSource;

  private AnnotationConfigApplicationContext context;
  private JdbcClient jdbc;
  private final AtomicInteger definitionsRead = new AtomicInteger();
  private final List<Long> reservations = new CopyOnWriteArrayList<>();
  private Instant scheduleNow;
  private AgentRuntimeReader agentRuntimes;
  private EnvironmentHostQueries hostQueries;
  private HostWorkspace hostWorkspace;
  private HarnessCommandAcceptanceOrchestrator acceptanceMock;
  private HarnessStore harnessStore;
  private HarnessRuntime harness;
  private ChatSpaceService spaces;
  private ChatSpaceSchedules schedules;
  private ChatSpaceScheduleDispatcher dispatcher;
  private Long actor;
  private Long space;
  private Long agent;
  private Long thread;
  private Long environment;
  private Long rootEntry;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .load()
        .migrate();
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  }

  @BeforeEach
  void openContextAndSeedContinueTarget() {
    context = new AnnotationConfigApplicationContext();
    context.register(
        ScheduleTestConfiguration.class,
        StudioUserLock.class,
        PostCommitDispatcher.class,
        AgentAccessQuery.class,
        EnvironmentAccessQuery.class,
        SpaceDirectoryInputs.class,
        SpaceAccess.class,
        HarnessPlacementQuery.class,
        ChatSpaceCreations.class,
        ChatSpaceDirectory.class,
        ChatSpaceJdbcRelations.class,
        ChatSpaceRevocations.class,
        ChatSpaceScheduleDispatcher.class,
        ChatSpaceSchedules.class,
        ChatSpaceScheduleTargets.class,
        ChatSpaceService.class,
        ChatSpaceSessionCreation.class,
        ChatSpaceSessions.class,
        ChatSpaceShares.class,
        ChatSpaceThreadOperations.class,
        ChatSpaceThreadWorkspaces.class,
        ChatSpaceTreeProjection.class,
        ExecutionScheduleOperations.class,
        ExecutionTransactions.class,
        HarnessTurnAuthorization.class,
        ThreadOperationAdmission.class);
    JdbcTransactionManager transactions = new JdbcTransactionManager(dataSource);
    context.registerBean(IdGenerator.class, () -> ChatSpaceTestIds::nextId);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
    context.registerBean(
        ObjectMapper.class,
        () ->
            JsonMapper.builder()
                .addModule(
                    new SimpleModule()
                        .addSerializer(Long.class, new ToStringSerializer(Long.class))
                        .addSerializer(Long.TYPE, new ToStringSerializer(Long.TYPE)))
                .build());
    context.registerBean(JdbcTransactionManager.class, () -> transactions);
    context.registerBean(
        WorkspaceVersions.class,
        () -> new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource)));
    // Control only schedule decisions; work claims and leases still use PostgreSQL time.
    var scheduleJdbc =
        new NamedParameterJdbcTemplate(dataSource) {
          @Override
          public <T> List<T> query(String sql, SqlParameterSource params, RowMapper<T> mapper) {
            var rows = super.query(sql, params, mapper);
            if (!rows.isEmpty() && rows.getFirst() instanceof ScheduleDefinition) {
              definitionsRead.addAndGet(rows.size());
            }
            return rows;
          }
        };
    context.registerBean(
        ChatSpaceScheduleRepository.class,
        () ->
            new ChatSpaceScheduleRepository(JdbcClient.create(scheduleJdbc)) {
              @Override
              boolean reserve(Long actor, Long spaceId, UUID key, Long id, String hash) {
                boolean inserted = super.reserve(actor, spaceId, key, id, hash);
                if (inserted) {
                  reservations.add(id);
                }
                return inserted;
              }

              @Override
              Instant now() {
                return scheduleNow == null ? super.now() : scheduleNow;
              }
            });
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    harnessStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactions, ChatSpaceTestIds::nextId, mock(NotificationBus.class));
    harness =
        new HarnessRuntime(
            harnessStore,
            new DriverRegistry(
                new BuiltinAgentDriver(
                    (threadId, sessionId, path, preparationJson) -> null,
                    mock(ModelProcessor.class))),
            () -> new CompactionConfig(20_000));
    context.registerBean(HarnessRuntime.class, () -> harness);
    context.registerBean(
        SessionDeletionOrchestrator.class, () -> mock(SessionDeletionOrchestrator.class));
    context.registerBean(
        SessionCwdProbe.class,
        () -> {
          var probe = mock(SessionCwdProbe.class);
          when(probe.probe(any(), any()))
              .thenAnswer(
                  invocation -> {
                    assertEquals(
                        false, TransactionSynchronizationManager.isActualTransactionActive());
                    var environmentId = invocation.getArgument(0, EnvironmentId.class);
                    return new HostStamp(environmentId, new UUID(0, 1));
                  });
          return probe;
        });
    hostQueries = mock(EnvironmentHostQueries.class);
    context.registerBean(EnvironmentHostQueries.class, () -> hostQueries);
    hostWorkspace = mock(HostWorkspace.class);
    context.registerBean(HostWorkspace.class, () -> hostWorkspace);
    agentRuntimes = mock(AgentRuntimeReader.class);
    context.registerBean(AgentRuntimeReader.class, () -> agentRuntimes);
    context.registerBean(TurnPreparation.class, this::mockTurnPreparation);
    context.registerBean(HarnessCommandAcceptanceOrchestrator.class, this::mockAcceptance);
    context.registerBean(
        ModelImageCountLimitResolver.class, () -> mock(ModelImageCountLimitResolver.class));
    context.refresh();

    jdbc = context.getBean(JdbcClient.class);
    when(agentRuntimes.resolve(any(), isNull()))
        .thenAnswer(invocation -> runtimeAgent(invocation.getArgument(0)));
    spaces = context.getBean(ChatSpaceService.class);
    schedules = context.getBean(ChatSpaceSchedules.class);
    dispatcher = context.getBean(ChatSpaceScheduleDispatcher.class);
    actor = user("schedule-owner");
    space = spaces.create(actor, "Schedules").id();
    agent = agent(actor);
    environment = environment(actor);
    thread = nextId();
    rootEntry = nextId();
    BranchSettings branch = new BranchSettings(nextId(), BuiltinExecution.of(nextId(), null));
    seedRoot(thread, rootEntry, branch);
    jdbc.sql(
            "insert into chat_space_session(workspace_mode, space_id,group_id,position,session_id,environment_id,cwd,created_by_user_id)"
                + " values('EXISTING',:space,(select id from chat_space_group where space_id=:space and kind='ROOT'),0,:session,:environment,'/schedule-work',:actor)")
        .param("space", space)
        .param("session", harness.findThreadState(thread).orElseThrow().sessionId())
        .param("environment", environment)
        .param("actor", actor)
        .update();
  }

  @AfterEach
  void closeContext() {
    try {
      // Only this test's schedules may be eligible for the next test's unscoped claim.
      if (space != null) {
        jdbc.sql(
                "delete from durable_work where target_kind='SCHEDULE' and target_id in"
                    + " (select id from chat_space_schedule where space_id=:space)")
            .param("space", space)
            .update();
      }
    } finally {
      context.close();
    }
  }

  private Execution execution() {
    var session = harness.findThreadState(thread).orElseThrow().sessionId();
    return new Execution(
        nextId(), actor, session, session, thread, space, environment, "/schedule-work", null);
  }

  @Test
  void scheduleReadChecksInsideAndAfterSnapshotEvenWhenInitiallyDenied() {
    var cli = context.getBean(ExecutionScheduleOperations.class);
    for (boolean initiallyAuthorized : List.of(true, false)) {
      var first = new AtomicBoolean(true);
      var checkedAfter = new AtomicBoolean();
      var result =
          cli.scheduleList()
              .execute(
                  new ExecutionRequest(
                      execution(),
                      nextId(),
                      initiallyAuthorized ? List.of() : List.of("--limit", "0"),
                      "op",
                      null,
                      () -> {
                        if (first.getAndSet(false)) {
                          assertTrue(
                              TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                          assertEquals(
                              TransactionDefinition.ISOLATION_REPEATABLE_READ,
                              TransactionSynchronizationManager
                                  .getCurrentTransactionIsolationLevel());
                          return initiallyAuthorized;
                        }
                        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                        assertFalse(checkedAfter.getAndSet(true));
                        return !initiallyAuthorized;
                      }));
      assertTrue(checkedAfter.get());
      assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, result.getErrorCode());
      assertTrue(result.getResultJson().isEmpty());
    }
  }

  @Test
  void scheduleEncodingFailureRollsBackBeforeFinalRecheck() {
    var row = create(once("2099-01-01"));
    var mapper = mock(ObjectMapper.class);
    var failure = new IllegalStateException("cannot encode");
    when(mapper.writeValueAsString(any()))
        .thenAnswer(
            invocation -> {
              assertEquals(
                  TransactionDefinition.ISOLATION_READ_COMMITTED,
                  TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
              assertEquals("changed", schedules.info(actor, space, row.id()).title());
              throw failure;
            });
    var cli = new ExecutionScheduleOperations(context.getBean(ExecutionTransactions.class), mapper);
    var first = new AtomicBoolean(true);
    var args = List.of(row.id().toString(), "--expect-version", "1", "--title", "changed");
    assertEquals(
        failure,
        assertThrows(
            IllegalStateException.class,
            () ->
                cli.scheduleModify()
                    .execute(
                        new ExecutionRequest(
                            execution(),
                            nextId(),
                            args,
                            "op",
                            null,
                            () -> {
                              assertTrue(first.getAndSet(false));
                              return true;
                            }))));
    assertFalse(first.get());
    assertEquals(row, schedules.info(actor, space, row.id()));
  }

  @Test
  void scheduleCommandsShareWebIdentityVersionsAndAuthorization() {
    var cli = context.getBean(ExecutionScheduleOperations.class);
    var execution = execution();
    var session = execution.session();
    var create =
        List.of(
            "--key",
            UUID.randomUUID().toString(),
            "--agent",
            agent.toString(),
            "--target",
            "CONTINUE",
            "--thread",
            thread.toString(),
            "--title",
            "test",
            "--message",
            "input",
            "--time-zone",
            "UTC",
            "--trigger",
            "{\"type\":\"ONCE\",\"localDate\":\"2099-01-01\",\"time\":\"12:00\"}");
    var response = cli.scheduleCreate().execute(admitted(execution, create));
    var row = schedules.list(actor, space).getFirst();
    String id = row.id().toString();
    var json = context.getBean(ObjectMapper.class);
    var created = json.readTree(response.getResultJson());
    assertEquals(id, created.path("id").stringValue());
    assertEquals(space.toString(), created.path("chatSpaceId").stringValue());
    assertEquals(actor.toString(), created.path("ownerUserId").stringValue());
    assertEquals(agent.toString(), created.path("agentId").stringValue());
    assertEquals(thread.toString(), created.path("target").path("threadId").stringValue());
    assertEquals(actor, row.ownerUserId());
    assertEquals(response, cli.scheduleCreate().execute(admitted(execution, create)));
    assertEquals(List.of(row), schedules.list(actor, space));
    assertEquals(response, cli.scheduleInfo().execute(admitted(execution, List.of(id))));
    var other = create(once("2099-01-01"));
    var third = create(once("2099-01-01"));
    assertEquals(List.of(row, other, third), schedules.list(actor, space));
    definitionsRead.set(0);
    var page =
        json.readTree(
            cli.scheduleList()
                .execute(admitted(execution, List.of("--limit", "1")))
                .getResultJson());
    assertEquals(2, definitionsRead.getAndSet(0));
    assertEquals(1, page.path("items").size());
    assertEquals(created, page.path("items").path(0));
    assertEquals(id, page.path("nextFrom").stringValue());
    var next =
        json.readTree(
            cli.scheduleList()
                .execute(admitted(execution, List.of("--from", id, "--limit", "1")))
                .getResultJson());
    assertEquals(2, definitionsRead.getAndSet(0));
    assertEquals(1, next.path("items").size());
    assertEquals(other.id().toString(), next.path("items").path(0).path("id").stringValue());
    assertEquals(other.id().toString(), next.path("nextFrom").stringValue());
    var last =
        json.readTree(
            cli.scheduleList()
                .execute(
                    admitted(execution, List.of("--from", other.id().toString(), "--limit", "1")))
                .getResultJson());
    assertEquals(1, definitionsRead.get());
    assertEquals(1, last.path("items").size());
    assertEquals(third.id().toString(), last.path("items").path(0).path("id").stringValue());
    assertFalse(last.has("nextFrom"));
    schedules.delete(actor, space, third.id(), third.version());
    schedules.delete(actor, space, other.id(), other.version());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        cli.scheduleInfo().execute(admitted(execution, List.of("0" + id))).getErrorCode());
    var change = List.of(id, "--expect-version", "1", "--title", "changed");
    var valid = new AtomicBoolean(true);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        cli.scheduleModify()
            .execute(
                new ExecutionRequest(
                    execution,
                    nextId(),
                    change,
                    "op",
                    null,
                    () -> {
                      if (valid.getAndSet(false)) {
                        return true;
                      }
                      // Source lookup requires a snapshot, even while the schedule write is
                      // pending.
                      assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                      assertEquals(
                          TransactionDefinition.ISOLATION_REPEATABLE_READ,
                          TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
                      assertEquals(row, schedules.info(actor, space, row.id()));
                      return false;
                    }))
            .getErrorCode());
    assertEquals(row, schedules.info(actor, space, row.id()));
    cli.scheduleModify().execute(admitted(execution, change));
    assertEquals("changed", schedules.info(actor, space, row.id()).title());
    var stale =
        JsonValues.readTree(
            cli.scheduleRemove()
                .execute(admitted(execution, List.of(id, "--expect-version", "1")))
                .getResultJson());
    assertEquals("VERSION_CONFLICT", stale.path("code").asString());
    assertEquals("NOT_STARTED", stale.path("outcome").asString());
    cli.scheduleDisable().execute(admitted(execution, List.of(id, "--expect-version", "2")));
    assertNull(workDue(row.id()));
    cli.scheduleEnable().execute(admitted(execution, List.of(id, "--expect-version", "3")));
    assertNotNull(workDue(row.id()));
    var member =
        new Execution(
            nextId(),
            addMember("MEMBER"),
            session,
            session,
            thread,
            space,
            environment,
            "/schedule-work",
            null);
    var remove = List.of(id, "--expect-version", "4");
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        cli.scheduleRemove().execute(admitted(member, remove)).getErrorCode());
    cli.scheduleRemove().execute(admitted(execution, remove));
    assertTrue(schedules.list(actor, space).isEmpty());
    var deleted =
        JsonValues.readTree(
            cli.scheduleCreate().execute(admitted(execution, create)).getResultJson());
    assertEquals("SCHEDULE_DELETED", deleted.path("code").asString());
    assertEquals("NOT_STARTED", deleted.path("outcome").asString());
  }

  @Test
  void trashedThreadCannotBeScheduledOrReenabled() {
    var created = create(once("2099-01-01"));
    schedules.patch(actor, space, created.id(), pause("1"));
    jdbc.sql(
            "update chat_space_session set group_id=(select id from chat_space_group where space_id=:space and kind='TRASH') where space_id=:space")
        .param("space", space)
        .update();
    assertThrows(DomainException.class, () -> create(once("2099-01-01")));
    assertThrows(
        DomainException.class,
        () ->
            schedules.patch(
                actor,
                space,
                created.id(),
                new ChatSpaceSchedulePatchDTO("2", null, null, true, null, null, null, null)));
    assertNull(workDue(created.id()));
  }

  @Test
  void liveChildJobMakesScheduledConversationBusy() {
    harnessStore.transaction(
        tx -> {
          var parent = tx.threads().lock(thread).orElseThrow();
          var session = tx.nextId();
          Long child = tx.nextId();
          var head = tx.nextId();
          tx.sessions().insert(new Session(session, "child", tx.now()));
          tx.entries()
              .insert(
                  new Entry(
                      head,
                      session,
                      null,
                      new RootPayload(tx.entries().loadBranchSettings(parent.headEntryId())),
                      tx.now()));
          tx.threads()
              .insert(
                  new ThreadState(
                      child,
                      session,
                      thread,
                      head,
                      null,
                      "child",
                      thread,
                      null,
                      ThreadKind.SUBAGENT,
                      parent.maxOutputTokens(),
                      parent.executionControl(),
                      0,
                      2,
                      0,
                      tx.now(),
                      tx.now()));
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          child,
                          1,
                          new CustomMessageCommandPayload(AgentMessage.user("child")),
                          new UUID(0, 1),
                          "0".repeat(64),
                          null,
                          null,
                          null,
                          tx.now())));
          tx.joins()
              .insert(
                  new ThreadJoin(
                      tx.nextId(),
                      thread,
                      child,
                      1,
                      null,
                      null,
                      null,
                      tx.now(),
                      tx.now(),
                      JoinDelivery.NOTIFY_PARENT,
                      "Agent task",
                      null));
          return null;
        });
    assertEquals("WAITING", harness.getThreadSnapshot(thread).runtimeStatus().name());
    var draft =
        new ChatSpaceScheduleDraftDTO(
            "Waiting",
            "scheduled input",
            true,
            new ScheduleTriggerDTO(
                ScheduleTriggerType.REPEAT,
                ScheduleTriggerFrequency.CRON,
                null,
                null,
                null,
                null,
                "* * * * *",
                null),
            "UTC",
            agent,
            new ChatSpaceScheduleTargetDTO(
                ScheduleTargetType.CONTINUE, thread, null, null, null, null));
    var schedule = schedules.create(actor, space, UUID.randomUUID(), draft);
    var result = dispatcher.run(actor, space, schedule.id(), UUID.randomUUID());
    assertEquals(ScheduleRunOutcome.SKIPPED, result.result());
    assertEquals("BUSY", result.reason());
  }

  @Test
  void automaticContinueSubmitsAndManualRunRecordsBusyWithoutAppending() {
    var trigger =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            null);
    var draft =
        new ChatSpaceScheduleDraftDTO(
            "Continue later",
            "scheduled input",
            true,
            trigger,
            "UTC",
            agent,
            new ChatSpaceScheduleTargetDTO(
                ScheduleTargetType.CONTINUE, thread, null, null, null, null));
    var schedule = schedules.create(actor, space, UUID.randomUUID(), draft);

    Instant tick = previousMinute();
    scheduleNow = tick.plusSeconds(30);
    setWorkDue(schedule.id(), tick);
    dispatcher.dispatch(dispatcher.claim().orElseThrow());
    var submitted = schedules.runs(actor, space, schedule.id(), null).items().getFirst();
    setWorkDue(schedule.id(), tick);
    dispatcher.dispatch(dispatcher.claim().orElseThrow());
    assertEquals(List.of(submitted), schedules.runs(actor, space, schedule.id(), null).items());
    var busy = dispatcher.run(actor, space, schedule.id(), UUID.randomUUID());

    assertEquals(
        ScheduleRunOutcome.SUBMITTED,
        submitted.result(),
        () -> "first run reason=" + submitted.reason());
    assertEquals(tick, submitted.scheduledAt());
    assertEquals(thread, submitted.outputThreadId());
    assertEquals(actor, submitted.actorUserId());
    UUID expectedKey =
        UUID.nameUUIDFromBytes((schedule.id() + ":auto:" + tick).getBytes(StandardCharsets.UTF_8));
    var command =
        jdbc.sql(
                "select idempotency_key, key_kind from harness_thread_command where thread_id=:thread")
            .param("thread", thread)
            .query(
                (rs, row) ->
                    Map.entry(
                        rs.getObject("idempotency_key", UUID.class), rs.getString("key_kind")))
            .single();
    assertEquals(Map.entry(expectedKey, "SCHEDULE"), command);
    assertEquals(ScheduleRunOutcome.SKIPPED, busy.result());
    assertEquals("BUSY", busy.reason());
    assertEquals(actor, busy.actorUserId());
    assertEquals(
        2L,
        jdbc.sql("select count(*) from chat_space_schedule_run where schedule_id=:schedule")
            .param("schedule", schedule.id())
            .query(Long.class)
            .single());
    assertEquals(scheduleNow, submitted.startedAt());
    assertEquals(
        submitted.startedAt().truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES),
        jdbc.sql(
                "select available_at from durable_work where target_kind='SCHEDULE' and target_id=:schedule"
                    + " and lease_token is null")
            .param("schedule", schedule.id())
            .query(OffsetDateTime.class)
            .single()
            .toInstant());
  }

  @Test
  void ownerCanPauseWithVersionAndRemovesScheduleWork() {
    var trigger =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            null);
    var draft =
        new ChatSpaceScheduleDraftDTO(
            "Pause later",
            "scheduled input",
            true,
            trigger,
            "UTC",
            agent,
            new ChatSpaceScheduleTargetDTO(
                ScheduleTargetType.CONTINUE, thread, null, null, null, null));
    var schedule = schedules.create(actor, space, UUID.randomUUID(), draft);

    var paused =
        schedules.patch(
            actor,
            space,
            schedule.id(),
            new ChatSpaceSchedulePatchDTO(
                Long.toString(schedule.version()), null, null, false, null, null, null, null));

    assertEquals(false, paused.enabled());
    assertEquals(schedule.version() + 1, paused.version());
    assertEquals(
        0L,
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
            .param("id", schedule.id())
            .query(Long.class)
            .single());
  }

  /**
   * A create receipt can be replayed without touching the Environment or admitting a second turn.
   */
  @Test
  void createsSessionWithOpeningTurnAndReplaysPlacement() {
    var service = context.getBean(ChatSpaceSessionCreation.class);
    var key = UUID.randomUUID();
    var request =
        new ChatSpaceSessionCreateDTO(
            "New session",
            null,
            environment,
            "/schedule-work",
            WorkspaceMode.EXISTING,
            agent,
            List.of(new HarnessUserMessageContentDTO.TextDTO("first")));
    var created = service.create(actor, space, key, request);
    assertEquals(created, service.create(actor, space, key, request));
    assertEquals(
        key,
        jdbc.sql("select idempotency_key from harness_thread_command where thread_id=:thread")
            .param("thread", created.threadId())
            .query(UUID.class)
            .single());
    assertEquals(
        "IDEMPOTENCY_KEY_REUSED",
        assertThrows(
                DomainException.class,
                () ->
                    service.create(
                        actor,
                        space,
                        key,
                        new ChatSpaceSessionCreateDTO(
                            "Different",
                            null,
                            environment,
                            "/different",
                            WorkspaceMode.EXISTING,
                            agent,
                            null)))
            .reason());
    var placement =
        context.getBean(SpaceRelations.class).placement(created.sessionId()).orElseThrow();
    assertEquals(environment, placement.environmentId());
    assertEquals("/schedule-work", placement.cwd());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from harness_thread_command where thread_id=:thread")
            .param("thread", created.threadId())
            .query(Long.class)
            .single());
  }

  /** Manual replay returns the recorded run without adding a second history entry. */
  @Test
  void newSessionScheduleUsesCreatorAndReplayDoesNotCreateAnotherRoot() {
    var target =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            environment,
            "/schedule-work",
            WorkspaceMode.EXISTING);
    var key = UUID.randomUUID();
    var schedule =
        schedules.create(
            actor,
            space,
            key,
            new ChatSpaceScheduleDraftDTO(
                "Fresh session",
                "scheduled input",
                false,
                new ScheduleTriggerDTO(
                    ScheduleTriggerType.REPEAT,
                    ScheduleTriggerFrequency.CRON,
                    null,
                    null,
                    null,
                    null,
                    "* * * * *",
                    null),
                "UTC",
                agent,
                target));
    var run = dispatcher.run(actor, space, schedule.id(), key);
    assertEquals(ScheduleRunOutcome.SUBMITTED, run.result(), run::reason);
    assertEquals(run, dispatcher.run(actor, space, schedule.id(), key));
    assertEquals(List.of(run), schedules.runs(actor, space, schedule.id(), null).items());
    var state = harness.findThreadState(run.outputThreadId()).orElseThrow();
    var placement =
        context.getBean(SpaceRelations.class).placement(state.sessionId()).orElseThrow();
    assertEquals(environment, placement.environmentId());
    assertEquals(actor, run.actorUserId());
    assertFalse(run.id().equals(schedule.id()));
    var manual =
        context
            .getBean(ChatSpaceSessionCreation.class)
            .create(
                actor,
                space,
                key,
                new ChatSpaceSessionCreateDTO(
                    "Manual",
                    null,
                    environment,
                    "/schedule-work",
                    WorkspaceMode.EXISTING,
                    agent,
                    List.of(new HarnessUserMessageContentDTO.TextDTO("manual input"))));
    assertFalse(manual.threadId().equals(run.outputThreadId()));
    assertFalse(manual.sessionId().equals(state.sessionId()));
    assertEquals(run, dispatcher.run(actor, space, schedule.id(), key));
  }

  @Test
  void trashedOccurrenceOutputIsNotVisibleOrReplayableUntilRestored() {
    var target =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            environment,
            "/schedule-work",
            WorkspaceMode.EXISTING);
    var schedule =
        schedules.create(
            actor, space, UUID.randomUUID(), draft("new session", once("2099-01-01"), target));
    UUID key = UUID.randomUUID();
    var run = dispatcher.run(actor, space, schedule.id(), key);
    assertEquals(ScheduleRunOutcome.SUBMITTED, run.result(), run::reason);
    var session = harness.findThreadState(run.outputThreadId()).orElseThrow().sessionId();
    harness.stopRoot(run.outputThreadId());
    var sessions = context.getBean(ChatSpaceSessions.class);
    sessions.removeCurrent(actor, space, session);

    Long member = addMember("MEMBER");
    var hidden = schedules.runs(member, space, schedule.id(), null).items().getFirst();
    assertEquals(run.id(), hidden.id());
    assertEquals(ScheduleRunOutcome.SUBMITTED, hidden.result());
    assertNull(hidden.outputThreadId());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> dispatcher.run(actor, space, schedule.id(), key))
            .code());

    sessions.restore(actor, space, new ChatSpaceSessions.Restore(session, null));
    assertEquals(List.of(run), schedules.runs(member, space, schedule.id(), null).items());
    assertEquals(run, dispatcher.run(actor, space, schedule.id(), key));
    verify(context.getBean(SessionCwdProbe.class), times(1)).probe(any(), any());
  }

  @Test
  void branchScheduleOpensNewRootAtTheClosedSourceHead() {
    Long head =
        harnessStore.transaction(
            tx -> {
              var source = tx.threads().lock(thread).orElseThrow();
              var settings =
                  ((RootPayload) tx.entries().find(rootEntry).orElseThrow().payload()).settings();
              Long start = tx.nextId();
              Long end = tx.nextId();
              var now = tx.now();
              tx.entries()
                  .insert(
                      new Entry(
                          start,
                          source.sessionId(),
                          rootEntry,
                          new TurnStartPayload(TurnStartReason.INPUT, settings, thread),
                          now));
              Long user = tx.nextId();
              Long assistant = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          user,
                          source.sessionId(),
                          start,
                          new MessagePayload(AgentMessage.user("Question"), null, null),
                          now));
              tx.entries()
                  .insert(
                      new Entry(
                          assistant,
                          source.sessionId(),
                          user,
                          new MessagePayload(
                              new AgentMessage(
                                  AgentMessageRole.ASSISTANT,
                                  List.of(new TextMessageContent("Answer"))),
                              new AssistantMessageMetadata(
                                  GenerationStopReason.COMPLETE,
                                  new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L)),
                              null),
                          now));
              tx.entries()
                  .insert(
                      new Entry(
                          end,
                          source.sessionId(),
                          assistant,
                          new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null),
                          now));
              tx.threads().update(source.advanceHead(end, now));
              return end;
            });
    var schedule =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            new ChatSpaceScheduleDraftDTO(
                "Branch from source",
                "scheduled input",
                false,
                new ScheduleTriggerDTO(
                    ScheduleTriggerType.REPEAT,
                    ScheduleTriggerFrequency.CRON,
                    null,
                    null,
                    null,
                    null,
                    "* * * * *",
                    null),
                "UTC",
                agent,
                new ChatSpaceScheduleTargetDTO(
                    ScheduleTargetType.BRANCH, thread, null, null, null, null)));
    UUID requestKey = UUID.randomUUID();
    var run = dispatcher.run(actor, space, schedule.id(), requestKey);
    assertEquals(ScheduleRunOutcome.SUBMITTED, run.result(), run::reason);
    assertEquals(run, dispatcher.run(actor, space, schedule.id(), requestKey));
    var source = harness.findThreadState(thread).orElseThrow();
    var branch = harness.findThreadState(run.outputThreadId()).orElseThrow();
    assertEquals(source.sessionId(), branch.sessionId());
    assertEquals(head, source.headEntryId());
    assertEquals(head, branch.headEntryId());
    assertEquals(branch.id(), branch.rootThreadId());

    var sessionCreation = context.getBean(ChatSpaceSessionCreation.class);
    UUID manualKey = UUID.randomUUID();
    var request =
        new ChatSpaceBranchCreateDTO(
            "Manual branch",
            head,
            null,
            agent,
            List.of(new HarnessUserMessageContentDTO.TextDTO("manual input")),
            false);
    var manual = sessionCreation.branch(actor, space, thread, manualKey, request);
    assertEquals(manual, sessionCreation.branch(actor, space, thread, manualKey, request));
  }

  /** Reject incompatible placements before a schedule can enqueue future work. */
  @Test
  void rejectsLocalAgentBoundToAnotherEnvironmentBeforeSaving() {
    Long other = environment(actor);
    when(agentRuntimes.resolve(agent, null))
        .thenReturn(
            new AgentRuntime(
                Agent.builder()
                    .id(agent)
                    .ownerUserId(actor)
                    .name("local-agent")
                    .config(new AgentConfig.Local(other, "claude", null, null, null, List.of()))
                    .version(1L)
                    .build(),
                null,
                null,
                List.of(),
                null));
    var input = draft("input", once("2099-01-01"), continueTarget());
    var failure =
        assertThrows(
            DomainException.class, () -> schedules.create(actor, space, UUID.randomUUID(), input));
    assertEquals("LOCAL_ENVIRONMENT_MISMATCH", failure.reason());
    assertTrue(schedules.list(actor, space).isEmpty());
  }

  @Test
  void concurrentCreationReplaysTheCommittedWinner() throws Exception {
    UUID key = UUID.randomUUID();
    var input = draft("input", once("2099-01-01"), continueTarget());
    var transaction = new TransactionTemplate(context.getBean(JdbcTransactionManager.class));
    try (var pool = Executors.newSingleThreadExecutor()) {
      var contender =
          transaction.execute(
              status -> {
                int blocker = jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
                schedules.create(actor, space, key, input);
                var pending = pool.submit(() -> schedules.create(actor, space, key, input));
                awaitBlocked(pending, blocker);
                assertFalse(pending.isDone());
                return pending;
              });
      var replay = contender.get(10, TimeUnit.SECONDS);
      assertEquals(List.of(replay), schedules.list(actor, space));
      assertEquals(replay.nextDueAt(), workDue(replay.id()));
    }
  }

  @Test
  void deletedKeyAndLateOperationsCannotAffectReplacement() {
    UUID key = UUID.randomUUID();
    var input = draft("input", once("2099-01-01"), continueTarget());
    var changed = draft("other", once("2099-01-01"), continueTarget());
    var old = schedules.create(actor, space, key, input);
    schedules.delete(actor, space, old.id(), 1);
    var current = schedules.create(actor, space, UUID.randomUUID(), changed);
    assertFalse(old.id().equals(current.id()));
    seedRuns(current.id(), 1, "1 second");
    var history = schedules.runs(actor, space, current.id(), null);
    for (var replay : List.of(input, changed)) {
      assertEquals(
          "SCHEDULE_DELETED",
          assertThrows(DomainException.class, () -> schedules.create(actor, space, key, replay))
              .reason());
    }
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(DomainException.class, () -> schedules.delete(actor, space, old.id(), 1))
            .reason());
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(
                DomainException.class, () -> schedules.patch(actor, space, old.id(), pause("1")))
            .reason());
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(
                DomainException.class,
                () -> dispatcher.run(actor, space, old.id(), UUID.randomUUID()))
            .reason());
    assertEquals(List.of(current), schedules.list(actor, space));
    assertNull(workDue(old.id()));
    assertEquals(current.nextDueAt(), workDue(current.id()));
    assertEquals(history, schedules.runs(actor, space, current.id(), null));
    assertNoTurn();
  }

  /** The create key identifies one draft, and list returns its persisted work-backed due time. */
  @Test
  void createReplaysOnlyTheSameDraft() {
    var key = UUID.randomUUID();
    var trigger = once("2099-01-01");
    var draft = draft("scheduled input", trigger, continueTarget());
    var created = schedules.create(actor, space, key, draft);
    assertEquals(Instant.parse("2099-01-01T12:00:00Z"), created.nextDueAt());

    assertEquals(created, schedules.create(actor, space, key, draft));
    assertEquals(
        "IDEMPOTENCY_KEY_REUSED",
        assertThrows(
                DomainException.class,
                () ->
                    schedules.create(
                        actor, space, key, draft("different", trigger, continueTarget())))
            .reason());
    assertEquals(List.of(created), schedules.list(actor, space));
  }

  /** Metadata edits preserve an existing due time; timing edits and resume recompute it. */
  @Test
  void patchChecksVersionAndUpdatesWorkOnlyForTheEffectiveTiming() {
    var created = create(once("2099-01-01"));
    var renamed =
        schedules.patch(
            actor,
            space,
            created.id(),
            new ChatSpaceSchedulePatchDTO("1", "Renamed", "Updated", null, null, null, null, null));
    assertEquals("Renamed", renamed.title());
    assertEquals("Updated", renamed.message());
    assertEquals(created.nextDueAt(), renamed.nextDueAt());
    assertEquals(2L, renamed.version());
    assertEquals(
        DomainErrorCode.VERSION_CONFLICT,
        assertThrows(
                DomainException.class,
                () -> schedules.patch(actor, space, created.id(), pause("1")))
            .code());
    assertEquals(
        DomainErrorCode.VERSION_CONFLICT,
        assertThrows(DomainException.class, () -> schedules.delete(actor, space, created.id(), 1L))
            .code());

    var retimed =
        schedules.patch(
            actor,
            space,
            created.id(),
            new ChatSpaceSchedulePatchDTO(
                "2", null, null, null, once("2099-01-02"), "Asia/Tokyo", null, null));
    assertEquals(Instant.parse("2099-01-02T03:00:00Z"), retimed.nextDueAt());
    var editedWhilePausing =
        schedules.patch(
            actor,
            space,
            created.id(),
            new ChatSpaceSchedulePatchDTO(
                "3", null, "Pause and edit", false, null, null, null, null));
    assertFalse(editedWhilePausing.enabled());
    assertNull(editedWhilePausing.nextDueAt());
    assertNull(workDue(created.id()));

    var resumed =
        schedules.patch(
            actor,
            space,
            created.id(),
            new ChatSpaceSchedulePatchDTO("4", null, null, true, null, null, null, null));
    assertTrue(resumed.enabled());
    assertEquals(5L, resumed.version());
    assertEquals(retimed.nextDueAt(), resumed.nextDueAt());
    assertEquals(resumed.nextDueAt(), workDue(created.id()));
  }

  /** A patch cannot carry an omitted Agent across a version change, even with the new version. */
  @ParameterizedTest
  @ValueSource(strings = {"1", "2"})
  void concurrentPatchesCannotCarryAnOldAgentIntoTheNewVersion(String expectedVersion) {
    var created = create(once("2099-01-01"));
    Long replacement = agent(actor);
    var transaction = new TransactionTemplate(context.getBean(JdbcTransactionManager.class));
    try (var pool = Executors.newSingleThreadExecutor()) {
      record Contention(ChatSpaceScheduleDTO winner, Future<ChatSpaceScheduleDTO> contender) {}
      var contention =
          transaction.execute(
              status -> {
                int blocker = jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
                var winner =
                    schedules.patch(
                        actor,
                        space,
                        created.id(),
                        new ChatSpaceSchedulePatchDTO(
                            "1", null, null, null, null, null, replacement, null));
                var contender =
                    pool.submit(
                        () -> schedules.patch(actor, space, created.id(), rename(expectedVersion)));
                awaitBlocked(contender, blocker);
                if ("1".equals(expectedVersion)) {
                  assertFalse(contender.isDone(), "Current version must wait for the row lock");
                }
                return new Contention(winner, contender);
              });
      var failure =
          assertThrows(
              ExecutionException.class, () -> contention.contender().get(10, TimeUnit.SECONDS));
      assertEquals(
          DomainErrorCode.VERSION_CONFLICT,
          assertInstanceOf(DomainException.class, failure.getCause()).code());
      assertEquals(List.of(contention.winner()), schedules.list(actor, space));
    }
  }

  /** Reusing a creation key after deletion can recreate a schedule with the same ID and version. */
  @Test
  void patchCannotRestoreAnOmittedAgentFromBeforeRecreation() {
    UUID key = UUID.randomUUID();
    var trigger = once("2099-01-01");
    var created = schedules.create(actor, space, key, draft("input", trigger, continueTarget()));
    Long replacement = agent(actor);
    var transaction = new TransactionTemplate(context.getBean(JdbcTransactionManager.class));
    try (var pool = Executors.newSingleThreadExecutor()) {
      var contender =
          transaction.execute(
              status -> {
                int blocker = jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
                schedules.delete(actor, space, created.id(), created.version());
                var recreated =
                    schedules.create(
                        actor,
                        space,
                        UUID.randomUUID(),
                        new ChatSpaceScheduleDraftDTO(
                            created.title(),
                            created.message(),
                            true,
                            trigger,
                            "UTC",
                            replacement,
                            created.target()));
                assertFalse(created.id().equals(recreated.id()));
                assertEquals(created.version(), recreated.version());
                var pending =
                    pool.submit(() -> schedules.patch(actor, space, created.id(), rename("1")));
                awaitBlocked(pending, blocker);
                assertFalse(pending.isDone(), "Patch must wait for the space lock");
                return pending;
              });
      var failure =
          assertThrows(ExecutionException.class, () -> contender.get(10, TimeUnit.SECONDS));
      assertEquals(
          "RESOURCE_NOT_FOUND",
          assertInstanceOf(DomainException.class, failure.getCause()).reason());
      assertEquals(replacement, schedules.list(actor, space).getFirst().agentId());
    }
  }

  /** Membership, including space OWNER, does not allow target discovery through schedule edits. */
  @Test
  void onlyCreatorMayEditRegardlessOfTargetAvailability() {
    var created = create(once("2099-01-01"));
    Long editor = addMember("OWNER");
    Long editorAgent = agent(editor);
    var available =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            environment(editor),
            "/schedule-work",
            WorkspaceMode.EXISTING);
    var missing =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            nextId(),
            "/schedule-work",
            WorkspaceMode.EXISTING);
    var privateTarget =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            environment,
            "/schedule-work",
            WorkspaceMode.EXISTING);
    var malformed =
        new ChatSpaceScheduleTargetDTO(ScheduleTargetType.CONTINUE, null, null, null, null, null);

    assertAll(
        () -> assertEditRequiresCreator(created.id(), editor, editorAgent, available),
        () -> assertEditRequiresCreator(created.id(), editor, editorAgent, missing),
        () -> assertEditRequiresCreator(created.id(), editor, editorAgent, privateTarget),
        () -> assertEditRequiresCreator(created.id(), editor, editorAgent, malformed));
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> schedules.patch(actor, space, created.id(), retarget(agent, available)))
            .code());
    assertEquals(
        "INVALID_SCHEDULE",
        assertThrows(
                DomainException.class,
                () -> schedules.patch(actor, space, created.id(), retarget(agent, malformed)))
            .reason());
    assertEquals(List.of(created), schedules.list(actor, space));
  }

  /** A space OWNER can pause another user's schedule without using the private target assets. */
  @Test
  void onlyCreatorOrSpaceOwnerCanPauseButOutsidersCannotSeeSchedules() {
    var created = create(once("2099-01-01"));
    Long outsider = user("outsider");
    Long member = addMember("MEMBER");
    Long owner = addMember("OWNER");
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> schedules.list(outsider, space)).code());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> schedules.patch(outsider, space, created.id(), pause("1")))
            .code());
    assertEquals(
        "SCHEDULE_OWNER_REQUIRED",
        assertThrows(
                DomainException.class,
                () -> schedules.patch(member, space, created.id(), pause("1")))
            .reason());
    assertEquals(
        "SCHEDULE_OWNER_REQUIRED",
        assertThrows(
                DomainException.class,
                () -> dispatcher.run(owner, space, created.id(), UUID.randomUUID()))
            .reason());

    var paused = schedules.patch(owner, space, created.id(), pause("1"));
    assertFalse(paused.enabled());
    assertEquals(actor, paused.ownerUserId());
    assertEquals(2L, paused.version());
    assertNull(workDue(created.id()));
    assertEquals(paused, schedules.patch(owner, space, created.id(), pause("2")));
  }

  /** Rejects invalid target shapes and targets that are not available in this space. */
  @Test
  void validatesEachTargetBeforePersistingASchedule() {
    var trigger = once("2099-01-01");
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(ScheduleTargetType.CONTINUE, null, null, null, null, null));
    assertTargetRejected(
        "RESOURCE_NOT_FOUND",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.CONTINUE, nextId(), null, null, null, null));
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.BRANCH, thread, null, environment, null, null));
    assertTargetRejected(
        "RESOURCE_NOT_FOUND",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.BRANCH, nextId(), null, null, null, null));
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            environment,
            "relative",
            WorkspaceMode.EXISTING));
    assertTargetRejected(
        "RESOURCE_NOT_FOUND",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            nextId(),
            "/schedule-work",
            WorkspaceMode.EXISTING));
    assertTrue(schedules.list(actor, space).isEmpty());
  }

  /** Enabled schedules require a future occurrence, and invalid timing is a domain error. */
  @Test
  void rejectsInvalidTimingAndEnablingAnElapsedOnceSchedule() {
    assertEquals(
        "INVALID_SCHEDULE",
        assertThrows(
                DomainException.class,
                () ->
                    schedules.create(
                        actor,
                        space,
                        UUID.randomUUID(),
                        new ChatSpaceScheduleDraftDTO(
                            "Bad zone",
                            "input",
                            true,
                            once("2099-01-01"),
                            "no/such-zone",
                            agent,
                            continueTarget())))
            .reason());
    assertEquals(
        "INVALID_SCHEDULE",
        assertThrows(DomainException.class, () -> create(once("2000-01-01"))).reason());
    var elapsed =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            new ChatSpaceScheduleDraftDTO(
                "Elapsed", "input", false, once("2000-01-01"), "UTC", agent, continueTarget()));
    assertEquals(
        "INVALID_SCHEDULE",
        assertThrows(
                DomainException.class,
                () ->
                    schedules.patch(
                        actor,
                        space,
                        elapsed.id(),
                        new ChatSpaceSchedulePatchDTO(
                            "1", null, null, null, null, "no/such-zone", null, null)))
            .reason());
    assertEquals(
        "INVALID_SCHEDULE",
        assertThrows(
                DomainException.class,
                () ->
                    schedules.patch(
                        actor,
                        space,
                        elapsed.id(),
                        new ChatSpaceSchedulePatchDTO(
                            "1", null, null, true, null, null, null, null)))
            .reason());
    assertEquals(List.of(elapsed), schedules.list(actor, space));
    assertNull(workDue(elapsed.id()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void zeroWindowSubmitsDuringTheScheduledMinute(boolean once) {
    Instant tick = previousMinute();
    var local = tick.atOffset(ZoneOffset.UTC);
    var trigger =
        once
            ? new ScheduleTriggerDTO(
                ScheduleTriggerType.ONCE,
                null,
                local.toLocalDate().toString(),
                local.toLocalTime().toString(),
                null,
                null,
                null,
                0)
            : new ScheduleTriggerDTO(
                ScheduleTriggerType.REPEAT,
                ScheduleTriggerFrequency.CRON,
                null,
                null,
                null,
                null,
                "* * * * *",
                0);
    scheduleNow = tick.minusSeconds(1);
    var created = create(trigger);
    setWorkDue(created.id(), tick);
    scheduleNow = tick.plusMillis(59999);
    dispatcher.dispatch(dispatcher.claim().orElseThrow());
    var run = schedules.runs(actor, space, created.id(), null).items().getFirst();
    assertEquals(ScheduleRunOutcome.SUBMITTED, run.result());
    assertEquals(tick, run.scheduledAt());
    assertEquals(once ? null : tick.plusSeconds(60), workDue(created.id()));
  }

  @Test
  void expiredBacklogAndReplayAdvanceDirectlyToFutureAlarm() {
    Instant missed = previousMinute().minusSeconds(3600);
    var created =
        create(
            new ScheduleTriggerDTO(
                ScheduleTriggerType.REPEAT,
                ScheduleTriggerFrequency.CRON,
                null,
                null,
                null,
                null,
                missed.atOffset(ZoneOffset.UTC).getMinute() % 10 + "/10 * * * *",
                0));
    scheduleNow = missed.plusSeconds(3900);
    for (int attempt = 0; attempt < 2; attempt++) {
      setWorkDue(created.id(), missed);
      dispatcher.dispatch(dispatcher.claim().orElseThrow());
      var runs = schedules.runs(actor, space, created.id(), null).items();
      assertEquals(1, runs.size());
      assertEquals("EXPIRED", runs.getFirst().reason());
      assertEquals(missed, runs.getFirst().scheduledAt());
      assertEquals(missed.plusSeconds(4200), workDue(created.id()));
      assertTrue(dispatcher.claim().isEmpty());
    }
    assertNoTurn();
  }

  @Test
  void gapOnlyScheduleCanBeSavedPausedButNotEnabled() {
    var trigger =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "30 2 * 3 SUN#2",
            0);
    var paused =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            new ChatSpaceScheduleDraftDTO(
                "Gap", "input", false, trigger, "America/New_York", agent, continueTarget()));
    assertEquals(
        "INVALID_SCHEDULE",
        assertThrows(
                DomainException.class,
                () ->
                    schedules.patch(
                        actor,
                        space,
                        paused.id(),
                        new ChatSpaceSchedulePatchDTO(
                            "1", null, null, true, null, null, null, null)))
            .reason());
    assertEquals(List.of(paused), schedules.list(actor, space));
    assertNull(workDue(paused.id()));
  }

  /** A missed daily tick is recorded once, and replay advances the same wake without a turn. */
  @Test
  void dispatchSkipsAnExpiredTickAndIgnoresItsReplay() {
    var missed = databaseNow().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MINUTES);
    var daily =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.DAILY,
            null,
            missed.atOffset(ZoneOffset.UTC).toLocalTime().toString(),
            null,
            null,
            null,
            null);
    var created = create(daily);
    setWorkDue(created.id(), missed);
    var claim = dispatcher.claim().orElseThrow();
    assertEquals(created.id(), claim.targetId());
    dispatcher.release(claim);
    assertEquals(missed, workDue(created.id()));
    dispatcher.dispatch(dispatcher.claim().orElseThrow());

    var page = schedules.runs(actor, space, created.id(), null);
    assertEquals(1, page.items().size());
    var expired = page.items().getFirst();
    assertEquals(ScheduleRunOutcome.SKIPPED, expired.result());
    assertEquals("EXPIRED", expired.reason());
    assertEquals(missed, expired.scheduledAt());
    assertNull(expired.startedAt());
    assertEquals(created.nextDueAt(), workDue(created.id()));

    setWorkDue(created.id(), missed);
    dispatcher.dispatch(dispatcher.claim().orElseThrow());
    assertEquals(page, schedules.runs(actor, space, created.id(), null));
    assertEquals(created.nextDueAt(), workDue(created.id()));
    assertNoTurn();
  }

  /**
   * A reconfiguration during host preparation fences the old occurrence and leaves the new wake.
   */
  @Test
  void dispatchLeavesTheNewConfigurationWhenItsClaimIsSuperseded() {
    var created = create(everyMinute());
    var due = databaseNow().minus(Duration.ofMinutes(1)).truncatedTo(ChronoUnit.MINUTES);
    setWorkDue(created.id(), due);
    var claim = dispatcher.claim().orElseThrow();
    when(context.getBean(TurnPreparation.class).prepare(any()))
        .thenAnswer(
            invocation -> {
              schedules.patch(
                  actor,
                  space,
                  created.id(),
                  new ChatSpaceSchedulePatchDTO(
                      "1", null, "New message", null, null, null, null, null));
              return mock(TurnPreparation.Prepared.class);
            });

    dispatcher.dispatch(claim);

    var updated = schedules.list(actor, space).getFirst();
    assertEquals(2L, updated.version());
    assertEquals("New message", updated.message());
    assertEquals(due, updated.nextDueAt());
    assertEquals(created.id(), dispatcher.claim().orElseThrow().targetId());
    assertTrue(schedules.runs(actor, space, created.id(), null).items().isEmpty());
    assertNoTurn();
  }

  /** Dispatch fails closed when eligibility disappears without the normal suspension path. */
  @Test
  void dispatchPausesWhenTheCreatorsAgentIsDeleted() {
    var created = create(everyMinute());
    setWorkDue(created.id(), databaseNow().minus(Duration.ofMinutes(1)));
    var claim = dispatcher.claim().orElseThrow();
    deleteAgent();

    dispatcher.dispatch(claim);

    assertPausedWithoutRun(created.id());
  }

  /** A manual attempt returns the authorization error and also stops future work. */
  @Test
  void manualRunPausesWhenTheCreatorsAgentIsDeleted() {
    var created = create(once("2099-01-01"));
    deleteAgent();

    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> dispatcher.run(actor, space, created.id(), UUID.randomUUID()))
            .code());
    assertPausedWithoutRun(created.id());
  }

  @Test
  void archiveDoesNotTouchClaimAndDispatchAdvancesWithoutSubmitting() {
    var created = create(everyMinute());
    Instant due = previousMinute();
    setWorkDue(created.id(), due);
    var claim = dispatcher.claim().orElseThrow();

    var archived = spaces.setArchived(actor, space, 0, true);
    assertNotNull(archived.archivedAt());
    var whileArchived = schedules.list(actor, space).getFirst();
    assertTrue(whileArchived.enabled());
    assertEquals(1L, whileArchived.version());
    assertEquals(due, workDue(created.id()));
    assertEquals(
        "SPACE_ARCHIVED",
        assertThrows(
                DomainException.class,
                () -> dispatcher.run(actor, space, created.id(), UUID.randomUUID()))
            .reason());
    assertTrue(schedules.list(actor, space).getFirst().enabled());

    dispatcher.dispatch(claim);
    assertTrue(schedules.list(actor, space).getFirst().enabled());
    Instant next = workDue(created.id());
    assertTrue(next.isAfter(due));
    assertTrue(schedules.runs(actor, space, created.id(), null).items().isEmpty());

    var restored = spaces.setArchived(actor, space, archived.version(), false);
    assertNull(restored.archivedAt());
    assertTrue(schedules.list(actor, space).getFirst().enabled());
    assertEquals(next, workDue(created.id()));
    assertNoTurn();
  }

  @Test
  void unarchiveBeforeDispatchDoesNotCatchUpAnArchivedTick() {
    Instant tick = previousMinute();
    var created = create(dailyAt(tick));
    setWorkDue(created.id(), tick);
    var archived = spaces.setArchived(actor, space, 0, true);
    spaces.setArchived(actor, space, archived.version(), false);
    assertEquals(tick, workDue(created.id()));
    dispatcher.dispatch(dispatcher.claim().orElseThrow());
    assertEquals(created.nextDueAt(), workDue(created.id()));
    assertTrue(schedules.runs(actor, space, created.id(), null).items().isEmpty());
    assertNoTurn();
  }

  /** Dispatch advances a repeating alarm even if the creator was disabled after claim. */
  @Test
  void dispatchDoesNotDisableScheduleWhenAccountIsTemporarilyDisabled() {
    var created = create(everyMinute());
    setWorkDue(created.id(), databaseNow().minus(Duration.ofMinutes(1)));
    var claim = dispatcher.claim().orElseThrow();
    jdbc.sql("update studio_user set disabled_at = statement_timestamp() where id = :id")
        .param("id", actor)
        .update();

    Instant disabledAt = databaseNow();
    dispatcher.dispatch(claim);

    var afterDisable =
        jdbc.sql("select enabled from chat_space_schedule where id = :id")
            .param("id", created.id())
            .query(Boolean.class)
            .single();
    assertTrue(afterDisable);
    assertTrue(workDue(created.id()).isAfter(disabledAt));
    assertNoTurn();
  }

  /** Cursor pagination uses the run ID as a tiebreaker and is scoped to the schedule. */
  @Test
  void paginatesManualRunsWithEqualTimestampsAndRejectsAForeignCursor() {
    var created = create(once("2099-01-01"));
    var other = create(once("2099-01-01"));
    var runIds =
        IntStream.range(0, 6)
            .mapToObj(i -> dispatcher.run(actor, space, created.id(), UUID.randomUUID()).id())
            .sorted(Comparator.reverseOrder())
            .toList();
    jdbc.sql("update chat_space_schedule_run set scheduled_at = :at where schedule_id=:id")
        .param("at", databaseNow().atOffset(ZoneOffset.UTC))
        .param("id", created.id())
        .update();

    var first = schedules.runs(actor, space, created.id(), null);
    assertEquals(
        runIds.subList(0, 5), first.items().stream().map(ChatSpaceScheduleRunDTO::id).toList());
    assertNotNull(first.olderCursor());
    var older = schedules.runs(actor, space, created.id(), first.olderCursor());
    assertEquals(
        List.of(runIds.getLast()),
        older.items().stream().map(ChatSpaceScheduleRunDTO::id).toList());
    assertNull(older.olderCursor());
    assertEquals(
        "INVALID_ARGUMENT",
        assertThrows(
                DomainException.class,
                () -> schedules.runs(actor, space, other.id(), first.olderCursor()))
            .reason());
  }

  /** Each write keeps the newest 100 runs of its own schedule, always including itself. */
  @Test
  void keepsTheLatestHundredRunsOfEachSchedule() {
    var created = create(once("2099-01-01"));
    var other = create(once("2099-01-01"));
    seedRuns(created.id(), 100, "1 minute");
    seedRuns(other.id(), 101, "1 minute");
    // Give the oldest write the fifth most recent scheduled time so pruning removes the cursor row.
    jdbc.sql(
            "update chat_space_schedule_run set scheduled_at = (select scheduled_at from chat_space_schedule_run where schedule_id=:id and occurrence_key='seed:4') - interval '30 seconds' where schedule_id=:id and occurrence_key='seed:100'")
        .param("id", created.id())
        .update();
    var page = schedules.runs(actor, space, created.id(), null);
    var next = schedules.runs(actor, space, created.id(), page.olderCursor());
    assertEquals(5, next.items().size());
    UUID key = UUID.randomUUID();

    var written = dispatcher.run(actor, space, created.id(), key);

    assertEquals(100, runCount(created.id()));
    assertEquals(0, seededRun(created.id(), 100), "the oldest run is removed");
    assertEquals(1, seededRun(created.id(), 99));
    assertEquals(101, runCount(other.id()));
    assertEquals(written.id(), dispatcher.run(actor, space, created.id(), key).id());
    assertEquals(100, runCount(created.id()));

    assertEquals(
        0L,
        jdbc.sql("select count(*) from chat_space_schedule_run where id=:cursor")
            .param("cursor", page.items().getLast().id())
            .query(Long.class)
            .single());
    assertEquals(next, schedules.runs(actor, space, created.id(), page.olderCursor()));
  }

  @Test
  void keepsTheRunJustWrittenEvenWhenOthersCarryLaterTimes() {
    var created = create(once("2099-01-01"));
    seedRuns(created.id(), 100, "-1 minute");

    var written = dispatcher.run(actor, space, created.id(), UUID.randomUUID());

    assertEquals(100, runCount(created.id()));
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_schedule_run where id=:id")
            .param("id", written.id())
            .query(Long.class)
            .single());
  }

  /** Inserts runs whose write time is n steps before now, keyed {@code seed:n}. */
  private void seedRuns(Long schedule, int count, String step) {
    jdbc.sql(
            """
        insert into chat_space_schedule_run
            (id, schedule_id, actor_user_id, occurrence_key, scheduled_at, outcome, created_at)
        select id, :schedule, :actor, 'seed:' || n,
            current_timestamp - n * cast(:step as interval), 'SKIPPED',
            current_timestamp - n * cast(:step as interval)
        from unnest(array[:ids]) with ordinality as seed(id,n)
        """)
        .param("schedule", schedule)
        .param("actor", actor)
        .param("step", step)
        .param("ids", IntStream.range(0, count).mapToObj(i -> nextId()).toList())
        .update();
  }

  private long runCount(Long schedule) {
    return jdbc.sql("select count(*) from chat_space_schedule_run where schedule_id=:id")
        .param("id", schedule)
        .query(Long.class)
        .single();
  }

  private long seededRun(Long schedule, int index) {
    return jdbc.sql(
            "select count(*) from chat_space_schedule_run where schedule_id=:id and occurrence_key=:key")
        .param("id", schedule)
        .param("key", "seed:" + index)
        .query(Long.class)
        .single();
  }

  /** A claim received before deletion cannot resurrect the schedule or its history. */
  @Test
  void deleteRemovesRunsAndWorkEvenWithAnOutstandingClaim() {
    var created = create(everyMinute());
    dispatcher.run(actor, space, created.id(), UUID.randomUUID());
    Instant due = databaseNow().minus(Duration.ofMinutes(1));
    setWorkDue(created.id(), due);
    var unrelatedWork =
        new DurableWorkStore(
            "TURN",
            jdbc,
            context.getBean(JdbcTransactionManager.class),
            context.getBean(NotificationBus.class));
    Instant unrelatedDue = due.minusSeconds(60);
    unrelatedWork.requestAt(created.id(), unrelatedDue);
    assertEquals(due, schedules.info(actor, space, created.id()).nextDueAt());
    var claim = dispatcher.claim().orElseThrow();
    assertEquals(created.id(), claim.targetId());

    schedules.delete(actor, space, created.id(), created.version());
    dispatcher.dispatch(claim);

    assertTrue(schedules.list(actor, space).isEmpty());
    assertNull(workDue(created.id()));
    assertTrue(dispatcher.claim().isEmpty());
    assertEquals(unrelatedDue, unrelatedWork.find(created.id()).orElseThrow().availableAt());
    assertEquals(
        0L,
        jdbc.sql("select count(*) from chat_space_schedule_run where schedule_id=:id")
            .param("id", created.id())
            .query(Long.class)
            .single());
  }

  /** 多线程同键不同草稿并发创建：至多一个草稿胜出，其余抛幂等键冲突，不产生重复定义、创建事实或闹钟。 */
  @Test
  void concurrentSameKeyWithDifferentDraftsCreatesExactlyOneSchedule() throws Exception {
    UUID key = UUID.randomUUID();
    var start = new CountDownLatch(1);
    List<Future<ChatSpaceScheduleDTO>> futures = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(12)) {
      for (int i = 0; i < 12; i++) {
        var draft = draft("draft-" + (i % 3), once("2099-01-01"), continueTarget());
        futures.add(
            pool.submit(
                () -> {
                  start.await(5, TimeUnit.SECONDS);
                  try {
                    return schedules.create(actor, space, key, draft);
                  } catch (DomainException conflict) {
                    assertEquals("IDEMPOTENCY_KEY_REUSED", conflict.reason());
                    return null;
                  }
                }));
      }
      start.countDown();
      Set<Long> createdIds = new HashSet<>();
      for (Future<ChatSpaceScheduleDTO> future : futures) {
        ChatSpaceScheduleDTO result = future.get(10, TimeUnit.SECONDS);
        if (result != null) {
          createdIds.add(result.id());
          assertEquals(1L, result.version());
        }
      }
      assertEquals(1, createdIds.size());
      assertEquals(1, schedules.list(actor, space).size());
      assertEquals(
          1L,
          jdbc.sql("select count(*) from chat_space_schedule_creation where request_key=:key")
              .param("key", key)
              .query(Long.class)
              .single());
      assertEquals(
          1L,
          jdbc.sql(
                  "select count(*) from durable_work where target_kind='SCHEDULE' and target_id in"
                      + " (select id from chat_space_schedule where space_id=:space)")
              .param("space", space)
              .query(Long.class)
              .single());
    }
  }

  /** reserve 之后校验时点失败必须连同创建事实一起回滚，同一键仍可携带修正后的草稿重新创建。 */
  @Test
  void rolledBackCreateReleasesReservedKeyForCorrectedDraft() {
    UUID key = UUID.randomUUID();
    var invalid = draft("corrected", once("2000-01-01"), continueTarget());
    assertEquals(
        "INVALID_SCHEDULE",
        assertThrows(DomainException.class, () -> schedules.create(actor, space, key, invalid))
            .reason());
    assertEquals(
        0L,
        jdbc.sql("select count(*) from chat_space_schedule_creation where request_key=:key")
            .param("key", key)
            .query(Long.class)
            .single());

    assertEquals(1, reservations.size());
    assertNull(workDue(reservations.getFirst()));
    assertEquals(List.of(), schedules.list(actor, space));
    var valid = draft("corrected", once("2099-01-01"), continueTarget());
    var created = schedules.create(actor, space, key, valid);
    assertEquals(created, schedules.create(actor, space, key, valid));
    assertEquals(2, reservations.size());
    assertEquals(created.nextDueAt(), workDue(created.id()));
    assertEquals(List.of(created), schedules.list(actor, space));
  }

  /** 创建事实外键与原定时任务一致限制硬删；支持的空间归档/恢复与账号停用/恢复路径均不受保留事实影响。 */
  @Test
  void creationFactsPreserveSpaceArchiveAndAccountLifecyclePaths() {
    UUID key = UUID.randomUUID();
    var input = draft("input", once("2099-01-01"), continueTarget());
    var first = schedules.create(actor, space, key, input);
    schedules.delete(actor, space, first.id(), 1);
    var second = create(everyMinute());

    var archived = spaces.setArchived(actor, space, 0, true);
    assertNotNull(archived.archivedAt());
    var unarchived = spaces.setArchived(actor, space, 1, false);
    assertNull(unarchived.archivedAt());

    disableAccount(actor, databaseNow());
    restoreAccount(actor);
    assertEquals(List.of(second), schedules.list(actor, space));
    assertEquals(
        2L,
        jdbc.sql("select count(*) from chat_space_schedule_creation where space_id=:space")
            .param("space", space)
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_schedule_creation where space_id=:space and deleted_at is not null")
            .param("space", space)
            .query(Long.class)
            .single());
  }

  /**
   * Replaying a creation idempotency key returns the same schedule; mutating the body conflicts.
   */
  @Test
  void createReplaysMatchingIdempotencyKeyAndRejectsChangedDraft() {
    UUID key = UUID.randomUUID();
    var firstDraft = draft("scheduled input", once("2099-01-01"), continueTarget());
    var created = schedules.create(actor, space, key, firstDraft);

    var replayed = schedules.create(actor, space, key, firstDraft);
    assertEquals(created.id(), replayed.id());
    assertEquals(created.version(), replayed.version());

    var changedDraft = draft("different input", once("2099-01-01"), continueTarget());
    var conflict =
        assertThrows(
            DomainException.class, () -> schedules.create(actor, space, key, changedDraft));
    assertEquals("IDEMPOTENCY_KEY_REUSED", conflict.reason());
    assertEquals(1, schedules.list(actor, space).size());
  }

  /** Preparation failure during dispatch records NOT_SUBMITTED and reschedules the next alarm. */
  @Test
  void dispatchRecordsNotSubmittedAndAdvancesAlarmWhenPreparationFails() {
    var created = create(everyMinute());
    when(context.getBean(TurnPreparation.class).prepare(any()))
        .thenThrow(DomainException.unavailable("ENVIRONMENT_OFFLINE", "Environment is offline"));
    setWorkDue(created.id(), databaseNow().minus(Duration.ofMinutes(1)));
    var claim = dispatcher.claim().orElseThrow();

    dispatcher.dispatch(claim);

    var runs = schedules.runs(actor, space, created.id(), null).items();
    assertEquals(1, runs.size());
    assertEquals(ScheduleRunOutcome.NOT_SUBMITTED, runs.getFirst().result());
    assertEquals("ENVIRONMENT_OFFLINE", runs.getFirst().reason());
    assertNotNull(workDue(created.id()));
    assertTrue(workDue(created.id()).isAfter(databaseNow().minusSeconds(2)));
    assertNoTurn();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void dispatchDoesNotCatchUpTicksMissedBeforeSharedAssetOwnerRecovered(boolean agentOwner) {
    Long assetOwner = addMember("MEMBER");
    if (agentOwner) {
      agent = agent(assetOwner);
      jdbc.sql(
              "insert into chat_space_agent(space_id, agent_id, shared_by_user_id) values(:space,:asset,:owner)")
          .param("space", space)
          .param("asset", agent)
          .param("owner", assetOwner)
          .update();
    } else {
      environment = environment(assetOwner);
      jdbc.sql(
              "insert into chat_space_environment(space_id, environment_id, shared_by_user_id) values(:space,:asset,:owner)")
          .param("space", space)
          .param("asset", environment)
          .param("owner", assetOwner)
          .update();
      jdbc.sql(
              "update chat_space_session set updated_at = current_timestamp, environment_id=:asset where space_id=:space")
          .param("space", space)
          .param("asset", environment)
          .update();
    }
    Instant tick = previousMinute();
    var created = create(dailyAt(tick));
    setWorkDue(created.id(), tick);
    disableAccount(assetOwner, tick.minusSeconds(60));
    restoreAccount(assetOwner);

    dispatcher.dispatch(dispatcher.claim().orElseThrow());

    assertEquals(created.nextDueAt(), workDue(created.id()));
    assertEquals(created.version(), schedules.list(actor, space).getFirst().version());
    assertTrue(schedules.runs(actor, space, created.id(), null).items().isEmpty());
    assertNoTurn();
  }

  @Test
  void recoveryDuringPreparationDoesNotSubmitTheOldOccurrence() {
    Instant tick = previousMinute();
    var created = create(dailyAt(tick));
    setWorkDue(created.id(), tick);
    when(context.getBean(TurnPreparation.class).prepare(any()))
        .thenAnswer(
            invocation -> {
              disableAccount(actor, databaseNow());
              restoreAccount(actor);
              return mock(TurnPreparation.Prepared.class);
            });

    dispatcher.dispatch(dispatcher.claim().orElseThrow());

    assertEquals(created.nextDueAt(), workDue(created.id()));
    assertTrue(schedules.runs(actor, space, created.id(), null).items().isEmpty());
    assertNoTurn();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void permanentLossDuringPreparationDisablesWithoutRecordingARun(boolean unshare) {
    Long owner = addMember("MEMBER");
    agent = agent(owner);
    var shares = context.getBean(ChatSpaceShares.class);
    shares.share(owner, space, AssetKind.AGENT, agent);
    Instant tick = previousMinute();
    var created = create(dailyAt(tick));
    setWorkDue(created.id(), tick);
    when(context.getBean(TurnPreparation.class).prepare(any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              if (unshare) {
                shares.unshare(owner, space, AssetKind.AGENT, agent);
              } else {
                deleteAgent();
              }
              return mock(TurnPreparation.Prepared.class);
            });

    dispatcher.dispatch(dispatcher.claim().orElseThrow());

    assertPausedWithoutRun(created.id());
  }

  @Test
  void onceDueWhileDisabledIsConsumedWithoutARun() {
    Instant tick = previousMinute();
    var local = tick.atOffset(ZoneOffset.UTC);
    var trigger =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.ONCE,
            null,
            local.toLocalDate().toString(),
            local.toLocalTime().toString(),
            null,
            null,
            null,
            10);
    var target =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            environment,
            "/work",
            WorkspaceMode.EXISTING);
    var created =
        schedules.create(
            actor, space, UUID.randomUUID(), draft("once", once("2099-01-01"), target));
    jdbc.sql(
            "update chat_space_schedule set updated_at = current_timestamp, trigger=cast(:trigger as jsonb) where id=:id")
        .param("id", created.id())
        .param("trigger", StrictJson.standard().write(trigger, "trigger"))
        .update();
    setWorkDue(created.id(), tick);
    disableAccount(actor, tick.minusSeconds(60));

    dispatcher.dispatch(dispatcher.claim().orElseThrow());

    assertNull(workDue(created.id()));
    restoreAccount(actor);
    assertTrue(schedules.list(actor, space).getFirst().enabled());
    assertTrue(schedules.runs(actor, space, created.id(), null).items().isEmpty());
    assertNoTurn();
  }

  @Test
  void scheduleTargetsRequireExplicitModeAndStrictDirectoryShape() {
    var trigger = once("2099-01-01");
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION, null, null, environment, "/work", null));
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            environment,
            "/work",
            WorkspaceMode.MANAGED));
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION, null, null, environment, null, WorkspaceMode.EXISTING));
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION, null, null, environment, " ", WorkspaceMode.EXISTING));
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.CONTINUE, thread, null, null, null, WorkspaceMode.EXISTING));
    assertTargetRejected(
        "INVALID_SCHEDULE",
        trigger,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.BRANCH, thread, null, null, null, WorkspaceMode.MANAGED));

    var managedTarget =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION, null, null, environment, null, WorkspaceMode.MANAGED);
    UUID key = UUID.randomUUID();
    var draft = draft("input", trigger, managedTarget);
    var created = schedules.create(actor, space, key, draft);
    assertEquals(created, schedules.create(actor, space, key, draft));
    assertEquals(
        "IDEMPOTENCY_KEY_REUSED",
        assertThrows(
                DomainException.class,
                () ->
                    schedules.create(
                        actor,
                        space,
                        key,
                        draft(
                            "input",
                            trigger,
                            new ChatSpaceScheduleTargetDTO(
                                ScheduleTargetType.NEW_SESSION,
                                null,
                                null,
                                environment,
                                "/work",
                                WorkspaceMode.EXISTING))))
            .reason());
    assertEquals(WorkspaceMode.MANAGED, created.target().workspaceMode());
    assertNull(created.target().cwd());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_schedule where id=:id"
                    + " and workspace_mode='MANAGED' and cwd is null")
            .param("id", created.id())
            .query(Long.class)
            .single());

    var patched =
        schedules.patch(
            actor,
            space,
            created.id(),
            new ChatSpaceSchedulePatchDTO(
                Long.toString(created.version()),
                null,
                null,
                null,
                null,
                null,
                null,
                new ChatSpaceScheduleTargetDTO(
                    ScheduleTargetType.NEW_SESSION,
                    null,
                    null,
                    environment,
                    "/work",
                    WorkspaceMode.EXISTING)));
    assertEquals(WorkspaceMode.EXISTING, patched.target().workspaceMode());
    assertEquals("/work", patched.target().cwd());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_schedule where id=:id"
                    + " and workspace_mode='EXISTING' and cwd='/work'")
            .param("id", created.id())
            .query(Long.class)
            .single());
    assertEquals(List.of(patched), schedules.list(actor, space));
  }

  @Test
  void managedNewSessionSchedulePreparesWorkspaceAndPersistsThreadCwd() {
    stubManagedHost();
    String commit = "b".repeat(40);
    when(hostWorkspace.prepare(any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              HostWorkspace.Target target = invocation.getArgument(0);
              return new HostWorkspace.Checkout("/managed/" + target.threadId(), commit);
            });
    var target =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION, null, null, environment, null, WorkspaceMode.MANAGED);
    var schedule =
        schedules.create(
            actor, space, UUID.randomUUID(), draft("managed", once("2099-01-01"), target));

    UUID requestKey = UUID.randomUUID();
    var run = dispatcher.run(actor, space, schedule.id(), requestKey);
    assertEquals(ScheduleRunOutcome.SUBMITTED, run.result(), run::reason);
    Long branchRoot = run.outputThreadId();
    assertEquals(run, dispatcher.run(actor, space, schedule.id(), requestKey));
    verify(hostWorkspace, times(1)).prepare(any());

    String expectedCwd = "/managed/" + branchRoot;
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_session s join harness_thread t on t.session_id=s.session_id"
                    + " where t.id=:thread and s.workspace_mode='MANAGED' and s.cwd is null")
            .param("thread", branchRoot)
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_thread_workspace where thread_id=:thread"
                    + " and cwd=:cwd and initial_commit=:commit")
            .param("thread", branchRoot)
            .param("cwd", expectedCwd)
            .param("commit", commit)
            .query(Long.class)
            .single());
    var directory = context.getBean(ChatSpaceThreadWorkspaces.class).find(branchRoot).orElseThrow();
    assertEquals(WorkspaceMode.MANAGED, directory.mode());
    assertEquals(expectedCwd, directory.cwd());
    assertEquals(
        expectedCwd,
        context.getBean(ChatSpaceTreeProjection.class).project(actor, space).sessions().stream()
            .filter(s -> s.id().equals(directory.sessionId()))
            .findFirst()
            .orElseThrow()
            .threads()
            .stream()
            .filter(t -> t.id().equals(branchRoot))
            .findFirst()
            .orElseThrow()
            .cwd());
  }

  @Test
  void managedBranchScheduleForksCurrentFilesIntoIndependentWorkspace() {
    var source = seedManagedSource("/managed/source-root");
    stubManagedHost();
    String snapshotCommit = "c".repeat(40);
    when(hostWorkspace.snapshot(any(), any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              return snapshotCommit;
            });
    when(hostWorkspace.fork(any(), any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              HostWorkspace.Target target = invocation.getArgument(0);
              assertEquals(source.sessionId(), target.sessionId());
              assertEquals(snapshotCommit, invocation.getArgument(1));
              return new HostWorkspace.Checkout(
                  "/managed/branch-" + target.threadId(), snapshotCommit);
            });
    var schedule =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            draft(
                "managed branch",
                once("2099-01-01"),
                new ChatSpaceScheduleTargetDTO(
                    ScheduleTargetType.BRANCH, source.threadId(), null, null, null, null)));

    UUID requestKey = UUID.randomUUID();
    var run = dispatcher.run(actor, space, schedule.id(), requestKey);
    assertEquals(ScheduleRunOutcome.SUBMITTED, run.result(), run::reason);
    Long branchThread = run.outputThreadId();
    assertEquals(run, dispatcher.run(actor, space, schedule.id(), requestKey));
    verify(hostWorkspace, times(1)).snapshot(any(), any());
    verify(hostWorkspace, times(1)).fork(any(), any());

    String branchCwd = "/managed/branch-" + branchThread;
    assertEquals(
        source.cwd(),
        context
            .getBean(ChatSpaceThreadWorkspaces.class)
            .find(source.threadId())
            .orElseThrow()
            .cwd());
    assertEquals(
        branchCwd,
        context.getBean(ChatSpaceThreadWorkspaces.class).find(branchThread).orElseThrow().cwd());
    assertEquals(2L, workspaceRowCount(source.sessionId()));
    assertEquals(
        source.sessionId(),
        jdbc.sql("select session_id from harness_thread where id=:id")
            .param("id", branchThread)
            .query(Long.class)
            .single());
    var acceptance = acceptanceMock;
    ArgumentCaptor<OpeningTurn> openings = ArgumentCaptor.forClass(OpeningTurn.class);
    verify(acceptance)
        .createExecutionBranch(
            eq(source.threadId()),
            eq(source.head()),
            isNull(),
            eq(branchThread),
            any(),
            openings.capture(),
            any());
    assertEquals(branchCwd, openings.getValue().placement().cwd());
  }

  @Test
  void continueOnManagedThreadUsesActualThreadWorkspaceDirectory() {
    var source = seedManagedSource("/managed/continue-cwd");
    var schedule =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            draft(
                "continue managed",
                once("2099-01-01"),
                new ChatSpaceScheduleTargetDTO(
                    ScheduleTargetType.CONTINUE, source.threadId(), null, null, null, null)));
    var run = dispatcher.run(actor, space, schedule.id(), UUID.randomUUID());
    assertEquals(ScheduleRunOutcome.SUBMITTED, run.result(), run::reason);

    var acceptance = acceptanceMock;
    ArgumentCaptor<TurnCommand> commands = ArgumentCaptor.forClass(TurnCommand.class);
    verify(acceptance).submitTurn(commands.capture(), any(), isNull());
    TurnCommand.Start start = (TurnCommand.Start) commands.getValue();
    assertEquals(source.threadId(), start.threadId());
    assertEquals(source.cwd(), start.placement().cwd());
  }

  @Test
  void managedBranchWaitsForPendingCheckpointBeforeTouchingHost() {
    var source = seedManagedSource("/managed/pending-source");
    stubManagedHost();
    jdbc.sql(
            "insert into workspace_checkpoint(session_id,turn_end_entry_id,thread_id,environment_id,daemon_instance_id)"
                + " values(:session,:end,:thread,:env,:daemon)")
        .param("session", source.sessionId())
        .param("end", source.head())
        .param("thread", source.threadId())
        .param("env", environment)
        .param("daemon", UUID.randomUUID())
        .update();
    var schedule =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            draft(
                "branch pending",
                once("2099-01-01"),
                new ChatSpaceScheduleTargetDTO(
                    ScheduleTargetType.BRANCH, source.threadId(), null, null, null, null)));

    var blocked = dispatcher.run(actor, space, schedule.id(), UUID.randomUUID());
    assertEquals(ScheduleRunOutcome.NOT_SUBMITTED, blocked.result());
    assertEquals("WORKSPACE_CHECKPOINT_PENDING", blocked.reason());
    verify(hostWorkspace, never()).snapshot(any(), any());
    verify(hostWorkspace, never()).fork(any(), any());

    jdbc.sql("delete from workspace_checkpoint where turn_end_entry_id=:end")
        .param("end", source.head())
        .update();
    when(hostWorkspace.snapshot(any(), any())).thenReturn("e".repeat(40));
    when(hostWorkspace.fork(any(), any()))
        .thenAnswer(
            inv -> new HostWorkspace.Checkout("/managed/after-pending", inv.getArgument(1)));
    var submitted = dispatcher.run(actor, space, schedule.id(), UUID.randomUUID());
    assertEquals(ScheduleRunOutcome.SUBMITTED, submitted.result(), submitted::reason);
    verify(hostWorkspace, times(1)).snapshot(any(), any());
    verify(hostWorkspace, times(1)).fork(any(), any());
  }

  @Test
  void managedBranchHeadChangeDuringSnapshotDoesNotCommitWorkspaceRow() {
    var source = seedManagedSource("/managed/head-source");
    stubManagedHost();
    when(hostWorkspace.snapshot(any(), any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              harnessStore.transaction(
                  tx -> {
                    var locked = tx.threads().lock(source.threadId()).orElseThrow();
                    Long moved = tx.nextId();
                    tx.entries()
                        .insert(
                            new Entry(
                                moved,
                                source.sessionId(),
                                source.head(),
                                new TurnStartPayload(
                                    TurnStartReason.INPUT,
                                    new BranchSettings(agent, null),
                                    source.threadId()),
                                tx.now()));
                    tx.threads().update(locked.advanceHead(moved, tx.now()));
                    return null;
                  });
              return "c".repeat(40);
            });
    when(hostWorkspace.fork(any(), any()))
        .thenReturn(new HostWorkspace.Checkout("/managed/discarded-branch", "c".repeat(40)));
    var schedule =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            draft(
                "branch head race",
                once("2099-01-01"),
                new ChatSpaceScheduleTargetDTO(
                    ScheduleTargetType.BRANCH, source.threadId(), null, null, null, null)));

    var failed = dispatcher.run(actor, space, schedule.id(), UUID.randomUUID());
    assertEquals(ScheduleRunOutcome.NOT_SUBMITTED, failed.result());
    assertEquals("TURN_HEAD_CHANGED", failed.reason());
    assertEquals(1L, workspaceRowCount(source.sessionId()));
    assertEquals(
        1L,
        jdbc.sql("select count(*) from harness_thread where session_id=:session")
            .param("session", source.sessionId())
            .query(Long.class)
            .single());
  }

  @Test
  void managedBranchAuthorizationLossDuringSnapshotDisablesWithoutWorkspaceRow() {
    Instant tick = previousMinute();
    var source = seedManagedSource("/managed/revoke-source");
    stubManagedHost();
    when(hostWorkspace.snapshot(any(), any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              deleteAgent();
              return "c".repeat(40);
            });
    when(hostWorkspace.fork(any(), any()))
        .thenReturn(new HostWorkspace.Checkout("/managed/revoked-branch", "c".repeat(40)));
    var created =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            new ChatSpaceScheduleDraftDTO(
                "Scheduled branch",
                "branch input",
                true,
                dailyAt(tick),
                "UTC",
                agent,
                new ChatSpaceScheduleTargetDTO(
                    ScheduleTargetType.BRANCH, source.threadId(), null, null, null, null)));
    setWorkDue(created.id(), tick);

    dispatcher.dispatch(dispatcher.claim().orElseThrow());

    assertFalse(schedules.list(actor, space).getFirst().enabled());
    assertTrue(schedules.runs(actor, space, created.id(), null).items().isEmpty());
    assertEquals(1L, workspaceRowCount(source.sessionId()));
    assertEquals(
        1L,
        jdbc.sql("select count(*) from harness_thread where session_id=:session")
            .param("session", source.sessionId())
            .query(Long.class)
            .single());
  }

  private record ManagedSource(Long sessionId, Long threadId, Long head, String cwd) {}

  private ManagedSource seedManagedSource(String cwd) {
    Long managedThread = nextId();
    Long rootHead = nextId();
    BranchSettings settings = new BranchSettings(nextId(), BuiltinExecution.of(nextId(), null));
    seedRoot(managedThread, rootHead, settings);
    Long sessionId = harness.findThreadState(managedThread).orElseThrow().sessionId();
    jdbc.sql(
            "insert into chat_space_session(workspace_mode,space_id,group_id,position,session_id,environment_id,cwd,created_by_user_id)"
                + " select 'MANAGED',:space,(select id from chat_space_group where space_id=:space and kind='ROOT'),coalesce(max(position)+1,0),:session,:environment,null,:actor"
                + " from chat_space_session where space_id=:space")
        .param("space", space)
        .param("session", sessionId)
        .param("environment", environment)
        .param("actor", actor)
        .update();
    jdbc.sql(
            "insert into chat_space_thread_workspace(session_id,thread_id,cwd,initial_commit)"
                + " values(:session,:thread,:cwd,:commit)")
        .param("session", sessionId)
        .param("thread", managedThread)
        .param("cwd", cwd)
        .param("commit", "a".repeat(40))
        .update();
    Long end =
        harnessStore.transaction(
            tx -> {
              var state = tx.threads().lock(managedThread).orElseThrow();
              var turnSettings =
                  ((RootPayload) tx.entries().find(rootHead).orElseThrow().payload()).settings();
              Long start = tx.nextId();
              Long user = tx.nextId();
              Long assistant = tx.nextId();
              Long endId = tx.nextId();
              var now = tx.now();
              tx.entries()
                  .insert(
                      new Entry(
                          start,
                          sessionId,
                          rootHead,
                          new TurnStartPayload(TurnStartReason.INPUT, turnSettings, managedThread),
                          now));
              tx.entries()
                  .insert(
                      new Entry(
                          user,
                          sessionId,
                          start,
                          new MessagePayload(AgentMessage.user("Question"), null, null),
                          now));
              tx.entries()
                  .insert(
                      new Entry(
                          assistant,
                          sessionId,
                          user,
                          new MessagePayload(
                              new AgentMessage(
                                  AgentMessageRole.ASSISTANT,
                                  List.of(new TextMessageContent("Answer"))),
                              new AssistantMessageMetadata(
                                  GenerationStopReason.COMPLETE,
                                  new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L)),
                              null),
                          now));
              tx.entries()
                  .insert(
                      new Entry(
                          endId,
                          sessionId,
                          assistant,
                          new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null),
                          now));
              tx.threads().update(state.advanceHead(endId, now));
              return endId;
            });
    return new ManagedSource(sessionId, managedThread, end, cwd);
  }

  private void stubManagedHost() {
    UUID instanceId = UUID.randomUUID();
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation ->
                Optional.of(
                    new HostStamp(invocation.getArgument(0, EnvironmentId.class), instanceId)));
    when(hostWorkspace.available(any())).thenReturn(true);
  }

  private long workspaceRowCount(Long sessionId) {
    return jdbc.sql("select count(*) from chat_space_thread_workspace where session_id=:session")
        .param("session", sessionId)
        .query(Long.class)
        .single();
  }

  private Instant previousMinute() {
    return databaseNow().truncatedTo(ChronoUnit.MINUTES).minusSeconds(60);
  }

  private static ScheduleTriggerDTO dailyAt(Instant tick) {
    return new ScheduleTriggerDTO(
        ScheduleTriggerType.REPEAT,
        ScheduleTriggerFrequency.DAILY,
        null,
        tick.atOffset(ZoneOffset.UTC).toLocalTime().toString(),
        null,
        null,
        null,
        null);
  }

  private void disableAccount(Long account, Instant time) {
    jdbc.sql("update studio_user set disabled_at=:at where id=:id")
        .param("id", account)
        .param("at", time.atOffset(ZoneOffset.UTC))
        .update();
  }

  private void restoreAccount(Long account) {
    jdbc.sql(
            "update studio_user set disabled_at=null, reenabled_at=statement_timestamp() where id=:id")
        .param("id", account)
        .update();
  }

  private ChatSpaceScheduleDTO create(ScheduleTriggerDTO trigger) {
    return schedules.create(
        actor, space, UUID.randomUUID(), draft("scheduled input", trigger, continueTarget()));
  }

  private ChatSpaceScheduleDraftDTO draft(
      String message, ScheduleTriggerDTO trigger, ChatSpaceScheduleTargetDTO target) {
    return new ChatSpaceScheduleDraftDTO("Scheduled", message, true, trigger, "UTC", agent, target);
  }

  private ChatSpaceScheduleTargetDTO continueTarget() {
    return new ChatSpaceScheduleTargetDTO(
        ScheduleTargetType.CONTINUE, thread, null, null, null, null);
  }

  private static ScheduleTriggerDTO once(String date) {
    return new ScheduleTriggerDTO(
        ScheduleTriggerType.ONCE, null, date, "12:00", null, null, null, null);
  }

  private static ScheduleTriggerDTO everyMinute() {
    return new ScheduleTriggerDTO(
        ScheduleTriggerType.REPEAT,
        ScheduleTriggerFrequency.CRON,
        null,
        null,
        null,
        null,
        "* * * * *",
        null);
  }

  @Test
  void catchUpDefaultIsAppliedOnceAtAcceptanceAndStoredStrictly() {
    var omittedDefault = create(everyMinute());
    assertEquals(10, omittedDefault.trigger().catchUpMinutes());

    var explicitZeroTrigger =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            0);
    var explicitZero = create(explicitZeroTrigger);
    assertEquals(0, explicitZero.trigger().catchUpMinutes());
    String zeroColumn =
        jdbc.sql("select trigger->>'catchUpMinutes' from chat_space_schedule where id=:id")
            .param("id", explicitZero.id())
            .query(String.class)
            .single();
    assertEquals("0", zeroColumn);

    var patched = schedules.patch(actor, space, explicitZero.id(), rename("1"));
    assertEquals(0, patched.trigger().catchUpMinutes());
    assertEquals(
        0,
        schedules.list(actor, space).stream()
            .filter(value -> value.id().equals(explicitZero.id()))
            .findFirst()
            .orElseThrow()
            .trigger()
            .catchUpMinutes());

    UUID key = UUID.randomUUID();
    var first =
        schedules.create(
            actor, space, key, draft("default replay", everyMinute(), continueTarget()));
    var replayWithExplicitTen =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            10);
    assertEquals(
        first.id(),
        schedules
            .create(
                actor, space, key, draft("default replay", replayWithExplicitTen, continueTarget()))
            .id());
    var reused =
        assertThrows(
            DomainException.class,
            () ->
                schedules.create(
                    actor,
                    space,
                    key,
                    draft("default replay", explicitZeroTrigger, continueTarget())));
    assertEquals("IDEMPOTENCY_KEY_REUSED", reused.reason());

    jdbc.sql("update chat_space_schedule set trigger=trigger-'catchUpMinutes' where id=:id")
        .param("id", omittedDefault.id())
        .update();
    assertThrows(RuntimeException.class, () -> schedules.list(actor, space));
  }

  private void awaitBlocked(Future<?> patch, int blocker) {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      if (patch.isDone()
          || jdbc.sql(
                  "select exists(select 1 from pg_locks where not granted"
                      + " and :blocker = any(pg_blocking_pids(pid)))")
              .param("blocker", blocker)
              .query(Boolean.class)
              .single()) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("Request neither completed nor waited on the concurrent transaction");
  }

  private void assertEditRequiresCreator(
      Long schedule, Long editor, Long editorAgent, ChatSpaceScheduleTargetDTO target) {
    var failure =
        assertThrows(
            DomainException.class,
            () -> schedules.patch(editor, space, schedule, retarget(editorAgent, target)));
    assertEquals("SCHEDULE_OWNER_REQUIRED", failure.reason(), target::toString);
    assertEquals(DomainErrorCode.FORBIDDEN, failure.code());
  }

  private static ChatSpaceSchedulePatchDTO rename(String version) {
    return new ChatSpaceSchedulePatchDTO(version, "Renamed", null, null, null, null, null, null);
  }

  private static ChatSpaceSchedulePatchDTO retarget(Long agent, ChatSpaceScheduleTargetDTO target) {
    return new ChatSpaceSchedulePatchDTO("1", null, null, null, null, null, agent, target);
  }

  private static ChatSpaceSchedulePatchDTO pause(String version) {
    return new ChatSpaceSchedulePatchDTO(version, null, null, false, null, null, null, null);
  }

  private Long addMember(String role) {
    Long id = user("extra-member");
    jdbc.sql("insert into chat_space_member(space_id,user_id,role) values(:space,:user,:role)")
        .param("space", space)
        .param("user", id)
        .param("role", role)
        .update();
    return id;
  }

  private void assertTargetRejected(
      String reason, ScheduleTriggerDTO trigger, ChatSpaceScheduleTargetDTO target) {
    assertEquals(
        reason,
        assertThrows(
                DomainException.class,
                () ->
                    schedules.create(
                        actor, space, UUID.randomUUID(), draft("input", trigger, target)))
            .reason());
  }

  private Instant databaseNow() {
    return jdbc.sql("select date_trunc('milliseconds', statement_timestamp())")
        .query(OffsetDateTime.class)
        .single()
        .toInstant();
  }

  private void setWorkDue(Long scheduleId, Instant due) {
    assertEquals(
        1,
        jdbc.sql(
                "update durable_work set available_at=:due where target_kind='SCHEDULE' and target_id=:id")
            .param("due", due.atOffset(ZoneOffset.UTC))
            .param("id", scheduleId)
            .update());
  }

  private Instant workDue(Long scheduleId) {
    return jdbc.sql(
            "select available_at from durable_work where target_kind='SCHEDULE' and target_id=:id")
        .param("id", scheduleId)
        .query(OffsetDateTime.class)
        .optional()
        .map(OffsetDateTime::toInstant)
        .orElse(null);
  }

  private void deleteAgent() {
    jdbc.sql("update agent set deleted_at=statement_timestamp(),default_model_id=null where id=:id")
        .param("id", agent)
        .update();
  }

  private void assertPausedWithoutRun(Long scheduleId) {
    var paused = schedules.list(actor, space).getFirst();
    assertEquals(scheduleId, paused.id());
    assertFalse(paused.enabled());
    assertEquals(2L, paused.version());
    assertNull(workDue(scheduleId));
    assertTrue(schedules.runs(actor, space, scheduleId, null).items().isEmpty());
    assertNoTurn();
  }

  private void assertNoTurn() {
    assertEquals(
        0L,
        jdbc.sql("select count(*) from harness_thread_command where thread_id=:thread")
            .param("thread", thread)
            .query(Long.class)
            .single());
  }

  private AgentRuntime runtimeAgent(Long agentId) {
    Long owner =
        jdbc.sql("select owner_user_id from agent where id=:id")
            .param("id", agentId)
            .query(Long.class)
            .optional()
            .orElseThrow();
    Agent agent =
        Agent.builder()
            .id(agentId)
            .ownerUserId(owner)
            .name("agent")
            .config(new AgentConfig.Builtin(null, null, null, List.of()))
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, List.of(), null);
  }

  private TurnPreparation mockTurnPreparation() {
    TurnPreparation preparation = mock(TurnPreparation.class);
    when(preparation.select(any(), any(), any(), any(), any(), any()))
        .thenReturn(mock(TurnPreparation.Selection.class));
    when(preparation.prepare(any())).thenReturn(mock(TurnPreparation.Prepared.class));
    when(preparation.prepare(any(), any())).thenReturn(mock(TurnPreparation.Prepared.class));
    when(preparation.freeze(any(), any())).thenReturn("{}");
    return preparation;
  }

  private HarnessCommandAcceptanceOrchestrator mockAcceptance() {
    HarnessCommandAcceptanceOrchestrator acceptance =
        this.acceptanceMock = mock(HarnessCommandAcceptanceOrchestrator.class);
    when(acceptance.submitTurn(any(), any(), any()))
        .thenAnswer(
            invocation ->
                harness.submitTurn(invocation.getArgument(0), AcceptancePreflight.IDENTITY));
    when(acceptance.createSession(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                harness.createSession(
                    call.getArgument(0),
                    call.getArgument(1),
                    call.getArgument(2),
                    call.getArgument(3),
                    call.getArgument(4),
                    call.getArgument(5),
                    AcceptancePreflight.IDENTITY));
    when(acceptance.createExecutionBranch(any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                harness.createExecutionBranch(
                    call.getArgument(0),
                    call.getArgument(1),
                    call.getArgument(2),
                    call.getArgument(3),
                    call.getArgument(4),
                    call.getArgument(5),
                    AcceptancePreflight.IDENTITY));
    when(acceptance.createExecutionBranch(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                harness.createExecutionBranch(
                    call.getArgument(0),
                    call.getArgument(1),
                    call.getArgument(2),
                    call.getArgument(3),
                    call.getArgument(4),
                    call.getArgument(5),
                    AcceptancePreflight.IDENTITY,
                    call.getArgument(7)));
    return acceptance;
  }

  private void seedRoot(Long threadId, Long head, BranchSettings branch) {
    Long sessionId = nextId();
    harnessStore.transaction(
        tx -> {
          Instant now = tx.now();
          tx.sessions().insert(new Session(sessionId, "Scheduled", now));
          tx.entries().insert(new Entry(head, sessionId, null, new RootPayload(branch), now));
          tx.threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      null,
                      head,
                      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                      "main",
                      threadId,
                      null,
                      ThreadKind.USER,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0,
                      1,
                      0,
                      now,
                      now));
          return null;
        });
  }

  private Long user(String username) {
    Long id = nextId();
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role) values(:id,:username,'x','USER')")
        .param("id", id)
        .param("username", username + "-" + id)
        .update();
    return id;
  }

  private Long agent(Long owner) {
    Long id = nextId();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,runtime) values(:id,:owner,:name,'local',:environment,'claude')")
        .param("id", id)
        .param("owner", owner)
        .param("name", "scheduled-agent-" + id)
        .param("environment", environment(owner))
        .update();
    return id;
  }

  private Long environment(Long owner) {
    Long id = nextId();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config) values(:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", owner)
        .param("name", "scheduled-environment-" + id)
        .update();
    return id;
  }

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement(proxyTargetClass = true)
  static class ScheduleTestConfiguration {}
}
