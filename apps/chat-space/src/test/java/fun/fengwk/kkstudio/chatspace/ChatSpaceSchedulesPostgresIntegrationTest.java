package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.canvas.CanvasDocuments;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobReleaser;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasCommandDedupJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasDocumentJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionResourcePinJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasGroupJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasNodeJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasResourceJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasResourceLifecycle;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasChangeNotifier;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionResourcePinRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasResourceRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO.Type;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.task.BuiltinHostPreparation;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Testcontainers
class ChatSpaceSchedulesPostgresIntegrationTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static DriverManagerDataSource dataSource;

  private AnnotationConfigApplicationContext context;
  private JdbcClient jdbc;
  private HarnessStore harnessStore;
  private HarnessRuntime harness;
  private ChatSpaceService spaces;
  private ChatSpaceSchedules schedules;
  private UUID actor;
  private UUID space;
  private UUID agent;
  private UUID thread;
  private UUID environment;
  private UUID rootEntry;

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
        AgentAccessQuery.class,
        EnvironmentAccessQuery.class,
        ChatSpaceDirectoryInputs.class,
        ChatSpaceAccess.class,
        HarnessPlacementQuery.class,
        HarnessTurnAuthorization.class,
        CanvasDocuments.class,
        CanvasDocumentJdbcStore.class,
        CanvasNodeJdbcStore.class,
        CanvasGroupJdbcStore.class,
        CanvasCommandDedupJdbcStore.class,
        PostgresqlCanvasChangeNotifier.class,
        PostgresqlCanvasStore.class,
        CanvasResourceJdbcStore.class,
        PostgresqlCanvasResourceRepository.class,
        CanvasFunctionRunJdbcStore.class,
        CanvasFunctionResourcePinJdbcStore.class,
        PostgresqlCanvasFunctionResourcePinRepository.class,
        PostgresqlCanvasFunctionRunRepository.class,
        CanvasResourceLifecycle.class);
    JdbcTransactionManager transactions = new JdbcTransactionManager(dataSource);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
    context.registerBean(JdbcTransactionManager.class, () -> transactions);
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    harnessStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactions, UUID::randomUUID, mock(NotificationBus.class));
    harness =
        new HarnessRuntime(
            harnessStore,
            new DriverRegistry(
                new BuiltinAgentDriver((threadId, sessionId, path, preparation) -> null)),
            () -> new CompactionConfig(20_000));
    context.registerBean(HarnessRuntime.class, () -> harness);
    context.registerBean(
        SessionDeletionOrchestrator.class, () -> mock(SessionDeletionOrchestrator.class));
    context.registerBean(HarnessStore.class, () -> harnessStore);
    context.registerBean(
        EnvironmentCapabilityTransport.class, () -> mock(EnvironmentCapabilityTransport.class));
    context.registerBean(
        CanvasFunctionRunTransactions.class, () -> mock(CanvasFunctionRunTransactions.class));
    context.registerBean(AgentService.class, () -> mock(AgentService.class));
    context.registerBean(
        CanvasFunctionRunStateCodec.class, () -> mock(CanvasFunctionRunStateCodec.class));
    context.registerBean(DurableWorkStore.class, () -> mock(DurableWorkStore.class));
    context.registerBean(
        CanvasBlobReleaser.class, () -> new CanvasBlobReleaser(mock(StorageBlobManager.class)));
    context.registerBean(
        SessionCwdProbe.class,
        () -> {
          var probe = mock(SessionCwdProbe.class);
          try {
            when(probe.probe(any(), any()))
                .thenAnswer(
                    invocation -> {
                      assertEquals(
                          false, TransactionSynchronizationManager.isActualTransactionActive());
                      return SessionCwdProbe.Outcome.VALID;
                    });
          } catch (InterruptedException unexpected) {
            throw new AssertionError(unexpected);
          }
          return probe;
        });
    context.registerBean(SessionDirectoryProbe.class, () -> mock(SessionDirectoryProbe.class));
    context.registerBean(SessionInitialSettings.class, this::mockSettings);
    context.registerBean(BuiltinHostPreparation.class, this::mockHostPreparation);
    context.registerBean(HarnessCommandAcceptanceOrchestrator.class, this::mockAcceptance);
    context.registerBean(
        ModelImageCountLimitResolver.class, () -> mock(ModelImageCountLimitResolver.class));
    context.refresh();

    jdbc = context.getBean(JdbcClient.class);
    spaces = context.getBean(ChatSpaceService.class);
    schedules = context.getBean(ChatSpaceSchedules.class);
    actor = user("schedule-owner");
    space = spaces.create(actor, "Schedules").id();
    agent = agent(actor);
    environment = environment(actor);
    thread = UUID.randomUUID();
    rootEntry = UUID.randomUUID();
    BranchSettings branch =
        new BranchSettings(
            "scheduled-agent",
            new ExecutionSelection("builtin", "{\"modelName\":\"test\",\"variant\":null}"));
    seedRoot(thread, rootEntry, branch);
    jdbc.sql(
            "insert into chat_space_item(chat_space_id,group_id,position,harness_session_id,environment_id,cwd,created_by_user_id)"
                + " values(:space,null,0,:session,:environment,'/schedule-work',:actor)")
        .param("space", space)
        .param("session", harness.findThreadState(thread).orElseThrow().sessionId())
        .param("environment", environment)
        .param("actor", actor)
        .update();
  }

  @AfterEach
  void closeContext() {
    context.close();
  }

  @Test
  void automaticContinueSubmitsAndManualRunRecordsBusyWithoutAppending() {
    var trigger =
        new ScheduleTriggerDTO(
            ScheduleTriggerDTO.Type.REPEAT,
            ScheduleTriggerDTO.Frequency.CRON,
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
            new ChatSpaceScheduleTargetDTO(Type.CONTINUE, thread, null, null, null));
    var schedule = schedules.create(actor, space, UUID.randomUUID(), draft);

    jdbc.sql(
            "update durable_work set available_at=date_trunc('minute',statement_timestamp()) - interval '1 minute'"
                + " where target_type='SCHEDULE' and target_id=:schedule")
        .param("schedule", schedule.id())
        .update();
    var claim = schedules.claim().orElseThrow();
    schedules.dispatch(claim);
    var submitted = schedules.runs(actor, space, schedule.id(), null).items().getFirst();
    var busy = schedules.run(actor, space, schedule.id(), UUID.randomUUID());

    assertEquals(
        ChatSpaceScheduleRunDTO.Result.SUBMITTED,
        submitted.result(),
        () -> "first run reason=" + submitted.reason());
    assertEquals(thread, submitted.outputThreadId());
    assertEquals(actor, submitted.actorUserId());
    assertEquals(ChatSpaceScheduleRunDTO.Result.SKIPPED, busy.result());
    assertEquals("BUSY", busy.reason());
    assertEquals(actor, busy.actorUserId());
    assertEquals(
        2L,
        jdbc.sql("select count(*) from chat_space_schedule_run where schedule_id=:schedule")
            .param("schedule", schedule.id())
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from harness_thread_command where thread_id=:thread")
            .param("thread", thread)
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from durable_work where target_type='SCHEDULE' and target_id=:schedule"
                    + " and lease_token is null and available_at > statement_timestamp()")
            .param("schedule", schedule.id())
            .query(Long.class)
            .single());
  }

  @Test
  void ownerCanPauseWithVersionAndRemovesScheduleWork() {
    var trigger =
        new ScheduleTriggerDTO(
            ScheduleTriggerDTO.Type.REPEAT,
            ScheduleTriggerDTO.Frequency.CRON,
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
            new ChatSpaceScheduleTargetDTO(Type.CONTINUE, thread, null, null, null));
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
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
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
            agent,
            List.of(new HarnessUserMessageContentDTO.TextDTO("first")));
    var created = service.create(actor, space, key, request);
    assertEquals(created, service.create(actor, space, key, request));
    assertEquals(key, created.initialCommandId());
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
                            "Different", null, environment, "/different", agent, null)))
            .reason());
    var placement =
        context
            .getBean(ChatSpaceRelations.class)
            .placement(ItemKind.SESSION, created.sessionId())
            .orElseThrow();
    assertEquals(environment, placement.environmentId());
    assertEquals("/schedule-work", placement.cwd());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from harness_thread_command where thread_id=:thread")
            .param("thread", created.threadId())
            .query(Long.class)
            .single());
  }

  @Test
  void newSessionScheduleUsesCreatorAndReplayDoesNotCreateAnotherRoot() {
    var target =
        new ChatSpaceScheduleTargetDTO(Type.NEW_SESSION, null, null, environment, "/schedule-work");
    var schedule =
        schedules.create(
            actor,
            space,
            UUID.randomUUID(),
            new ChatSpaceScheduleDraftDTO(
                "Fresh session",
                "scheduled input",
                false,
                new ScheduleTriggerDTO(
                    ScheduleTriggerDTO.Type.REPEAT,
                    ScheduleTriggerDTO.Frequency.CRON,
                    null,
                    null,
                    null,
                    null,
                    "* * * * *",
                    null),
                "UTC",
                agent,
                target));
    var key = UUID.randomUUID();
    var run = schedules.run(actor, space, schedule.id(), key);
    assertEquals(ChatSpaceScheduleRunDTO.Result.SUBMITTED, run.result(), run::reason);
    assertEquals(run, schedules.run(actor, space, schedule.id(), key));
    var state = harness.findThreadState(run.outputThreadId()).orElseThrow();
    var placement =
        context
            .getBean(ChatSpaceRelations.class)
            .placement(ItemKind.SESSION, state.sessionId())
            .orElseThrow();
    assertEquals(environment, placement.environmentId());
    assertEquals(actor, run.actorUserId());
  }

  @Test
  void branchScheduleOpensNewRootAtTheClosedSourceHead() {
    UUID head =
        harnessStore.transaction(
            tx -> {
              var source = tx.threads().lock(thread).orElseThrow();
              var settings =
                  ((RootPayload) tx.entries().find(rootEntry).orElseThrow().payload()).settings();
              UUID start = tx.nextId();
              UUID end = tx.nextId();
              var now = tx.now();
              tx.entries()
                  .insert(
                      new Entry(
                          start,
                          source.sessionId(),
                          rootEntry,
                          new TurnStartPayload(TurnStartReason.INPUT, settings, thread),
                          now));
              UUID user = tx.nextId();
              UUID assistant = tx.nextId();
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
                          new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null, null),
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
                    ScheduleTriggerDTO.Type.REPEAT,
                    ScheduleTriggerDTO.Frequency.CRON,
                    null,
                    null,
                    null,
                    null,
                    "* * * * *",
                    null),
                "UTC",
                agent,
                new ChatSpaceScheduleTargetDTO(Type.BRANCH, thread, null, null, null)));
    long treeVersion = spaces.requireMember(actor, space).treeVersion();
    UUID requestKey = UUID.randomUUID();
    var run = schedules.run(actor, space, schedule.id(), requestKey);
    assertEquals(ChatSpaceScheduleRunDTO.Result.SUBMITTED, run.result(), run::reason);
    assertEquals(treeVersion + 1, spaces.requireMember(actor, space).treeVersion());
    assertEquals(run, schedules.run(actor, space, schedule.id(), requestKey));
    assertEquals(treeVersion + 1, spaces.requireMember(actor, space).treeVersion());
    var source = harness.findThreadState(thread).orElseThrow();
    var branch = harness.findThreadState(run.outputThreadId()).orElseThrow();
    assertEquals(source.sessionId(), branch.sessionId());
    assertEquals(head, source.headEntryId());
    assertEquals(head, branch.headEntryId());
    assertEquals(branch.id(), branch.rootThreadId());

    var sessionCreation = context.getBean(ChatSpaceSessionCreation.class);
    long beforeManualBranch = spaces.requireMember(actor, space).treeVersion();
    UUID manualKey = UUID.randomUUID();
    var request =
        new ChatSpaceBranchCreateDTO(
            "Manual branch",
            head,
            null,
            agent,
            List.of(new HarnessUserMessageContentDTO.TextDTO("manual input")));
    var manual = sessionCreation.branch(actor, space, thread, manualKey, request);
    assertEquals(beforeManualBranch + 1, spaces.requireMember(actor, space).treeVersion());
    assertEquals(manual, sessionCreation.branch(actor, space, thread, manualKey, request));
    assertEquals(beforeManualBranch + 1, spaces.requireMember(actor, space).treeVersion());
  }

  private SessionInitialSettings mockSettings() {
    SessionInitialSettings settings = mock(SessionInitialSettings.class);
    BranchSettings agentSettings =
        new BranchSettings(
            "scheduled-agent",
            new ExecutionSelection("builtin", "{\"modelName\":\"test\",\"variant\":null}"));
    when(settings.resolve(any(), any(), isNull()))
        .thenAnswer(
            invocation ->
                new TurnIdentity.AgentSnapshot(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    "v1",
                    "builtin",
                    agentSettings,
                    "{}"));
    return settings;
  }

  private BuiltinHostPreparation mockHostPreparation() {
    BuiltinHostPreparation host = mock(BuiltinHostPreparation.class);
    when(host.prepare(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
    return host;
  }

  private HarnessCommandAcceptanceOrchestrator mockAcceptance() {
    HarnessCommandAcceptanceOrchestrator acceptance =
        mock(HarnessCommandAcceptanceOrchestrator.class);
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
    return acceptance;
  }

  private void seedRoot(UUID threadId, UUID head, BranchSettings branch) {
    UUID sessionId = UUID.randomUUID();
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
                      false,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0,
                      1,
                      0,
                      now,
                      now));
          return null;
        });
  }

  private UUID user(String username) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role) values(:id,:username,'x','USER')")
        .param("id", id)
        .param("username", username + "-" + id.toString().substring(0, 8))
        .update();
    return id;
  }

  private UUID agent(UUID owner) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,config) values(:id,:owner,:name,'local','{}'::jsonb)")
        .param("id", id)
        .param("owner", owner)
        .param("name", "scheduled-agent-" + id.toString().substring(0, 8))
        .update();
    return id;
  }

  private UUID environment(UUID owner) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,daemon_config) values(:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", owner)
        .param("name", "scheduled-environment-" + id.toString().substring(0, 8))
        .update();
    return id;
  }

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement(proxyTargetClass = true)
  @ComponentScan(
      basePackages = "fun.fengwk.kkstudio.chatspace",
      excludeFilters =
          @ComponentScan.Filter(
              type = FilterType.ASSIGNABLE_TYPE,
              classes = {
                ChatSpaceConfiguration.class,
                SessionCwdProbe.class,
                ChatSpacePostgresIntegrationTest.TestConfiguration.class,
                ScheduleTestConfiguration.class
              }))
  static class ScheduleTestConfiguration {}
}
