package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.ChatSpaceTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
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
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationGuard;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnController;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.http.TurnStartProbe;
import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;
import fun.fengwk.kkstudio.platform.harness.store.HarnessExecutionEligibility;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.store.LiveJobThreads;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccessRevocationListener;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTriggerType;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Real PostgreSQL lock, authorization and replay coverage for non-merge Thread write admission. */
@Testcontainers
class ChatSpaceOperationAdmissionPostgresTest {
  private static final String OCCUPANCY_REASON = "WORKSPACE_OPERATION_CONFLICT";
  private static final String MODEL_CONFIG =
      "{\"limit\":{\"context\":128000,\"output\":8192},\"abilities\":{\"tools\":true},\"defaultVariant\":\"default\",\"variants\":[{\"id\":\"default\"}]}";

  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static DriverManagerDataSource dataSource;
  private AnnotationConfigApplicationContext context;
  private JdbcClient jdbc;
  private TransactionTemplate tx;
  private HarnessStore harnessStore;
  private HarnessRuntime harness;
  private RecordingGuard guard;
  private HarnessTurnController turns;
  private ChatSpaceService spaces;
  private AgentRuntimeReader agentRuntimes;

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
  void openContext() {
    context = new AnnotationConfigApplicationContext();
    context.register(
        TestConfiguration.class,
        PostCommitDispatcher.class,
        StudioUserLock.class,
        AgentAccessQuery.class,
        EnvironmentAccessQuery.class,
        SpaceDirectoryInputs.class,
        SpaceAccess.class,
        HarnessPlacementQuery.class,
        PublicThreadHistoryQuery.class,
        BuiltinActiveRoots.class,
        LocalActiveRoots.class,
        LiveJobThreads.class,
        HarnessExecutionEligibility.class,
        HarnessRevocationQuery.class,
        HarnessAccessRevocationListener.class,
        HarnessTurnAuthorization.class,
        TurnStartProbe.class,
        ThreadOperationAdmission.class,
        WorkspaceMergeRuntimeQuery.class,
        SessionDeletionOrchestrator.class);
    JdbcTransactionManager transactionManager = new JdbcTransactionManager(dataSource);
    context.registerBean(ExecutionLookup.class, () -> mock(ExecutionLookup.class));
    context.registerBean(IdGenerator.class, () -> ChatSpaceTestIds::nextId);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
    context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
    context.registerBean(JdbcTransactionManager.class, () -> transactionManager);
    context.registerBean(
        TransactionTemplate.class, () -> new TransactionTemplate(transactionManager));
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.registerBean(SessionBlobRefManager.class, () -> mock(SessionBlobRefManager.class));
    context.registerBean(StorageBlobManager.class, () -> mock(StorageBlobManager.class));
    context.registerBean(EnvironmentHostQueries.class, () -> mock(EnvironmentHostQueries.class));
    context.registerBean(SessionDirectoryProbe.class, () -> mock(SessionDirectoryProbe.class));
    context.registerBean(AgentService.class, () -> mock(AgentService.class));
    context.registerBean(EnvironmentService.class, () -> mock(EnvironmentService.class));
    context.registerBean(DurableWorkStore.class, () -> mock(DurableWorkStore.class));
    context.registerBean(
        ModelImageCountLimitResolver.class, () -> mock(ModelImageCountLimitResolver.class));
    TurnPreparation turnPreparation = preparation();
    context.registerBean(TurnPreparation.class, () -> turnPreparation);

    HarnessCommandAcceptanceOrchestrator acceptance =
        mock(HarnessCommandAcceptanceOrchestrator.class);
    context.registerBean(HarnessCommandAcceptanceOrchestrator.class, () -> acceptance);

    harnessStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactionManager, ChatSpaceTestIds::nextId, mock(NotificationBus.class));
    harness =
        new HarnessRuntime(
            harnessStore,
            new DriverRegistry(
                new BuiltinAgentDriver(
                    (threadId, sessionId, path, preparationJson) -> null,
                    mock(ModelProcessor.class))),
            () -> new CompactionConfig(20_000));
    context.registerBean(HarnessRuntime.class, () -> harness);
    context.registerBean(HarnessStore.class, () -> harnessStore);

    agentRuntimes = mock(AgentRuntimeReader.class);
    when(agentRuntimes.resolve(any(), isNull()))
        .thenAnswer(inv -> runtimeAgent(inv.getArgument(0)));
    when(agentRuntimes.readCurrent(any(), any(), any()))
        .thenAnswer(inv -> runtimeAgent(inv.getArgument(0)));
    when(agentRuntimes.readCurrentAgent(any(), any()))
        .thenAnswer(inv -> runtimeAgent(inv.getArgument(0)));
    context.registerBean(AgentRuntimeReader.class, () -> agentRuntimes);

    when(acceptance.submitTurn(any(), any(), any()))
        .thenAnswer(inv -> harness.submitTurn(inv.getArgument(0), AcceptancePreflight.IDENTITY));
    when(acceptance.createExecutionBranch(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            inv ->
                harness.createExecutionBranch(
                    inv.getArgument(0),
                    inv.getArgument(1),
                    inv.getArgument(2),
                    inv.getArgument(3),
                    inv.getArgument(4),
                    inv.getArgument(5),
                    AcceptancePreflight.IDENTITY,
                    inv.getArgument(7)));

    context.registerBean(HostWorkspace.class, () -> mock(HostWorkspace.class));
    context.registerBean(WorkspaceVersions.class, () -> mock(WorkspaceVersions.class));
    context.registerBean(
        WorkspaceMergeMaterials.ReadOnlySnapshots.class,
        () -> mock(WorkspaceMergeMaterials.ReadOnlySnapshots.class));
    context.registerBean(WorkspaceMergeMaterials.class, () -> mock(WorkspaceMergeMaterials.class));
    context.registerBean(
        HarnessTurnSubmissionService.class, () -> mock(HarnessTurnSubmissionService.class));
    guard = new RecordingGuard();
    context.registerBean(
        ThreadOperationGuard.class, () -> guard, definition -> definition.setPrimary(true));

    context.refresh();
    jdbc = context.getBean(JdbcClient.class);
    tx = context.getBean(TransactionTemplate.class);
    turns = new HarnessTurnController(submissions());
    spaces = context.getBean(ChatSpaceService.class);
  }

  private HarnessTurnSubmissionService submissions() {
    return new HarnessTurnSubmissionService(
        harness,
        context.getBean(HarnessTurnAuthorization.class),
        agentRuntimes,
        context.getBean(HarnessCommandAcceptanceOrchestrator.class),
        context.getBean(ModelImageCountLimitResolver.class),
        context.getBean(PlatformTransactionManager.class),
        context.getBean(TurnPreparation.class),
        context.getBean(TurnStartProbe.class),
        context.getBean(ThreadOperationAdmission.class));
  }

  @AfterEach
  void closeContext() {
    context.close();
  }

  @Test
  void postgresRowLocksMutuallyExcludeMergeOccupancyAndGuardedAdmission() throws Exception {
    Long thread = nextId();
    seedHarnessRoot(nextId(), nextId(), thread, nextId());
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      var mergeHolder = new CompletableFuture<Integer>();
      CountDownLatch allowMergeCommit = new CountDownLatch(1);
      Future<?> merge =
          pool.submit(
              () ->
                  tx.execute(
                      status -> {
                        lockThreadRows(List.of(thread));
                        mergeHolder.complete(
                            jdbc.sql("select pg_backend_pid()").query(Integer.class).single());
                        await(allowMergeCommit);
                        guard.occupied.add(thread);
                        return null;
                      }));
      int mergePid = mergeHolder.get(5, TimeUnit.SECONDS);
      Future<Throwable> write =
          pool.submit(
              () ->
                  captureFailure(
                      () -> tx.executeWithoutResult(s -> admission().requireFree(thread))));

      assertTrue(awaitBlockedBy(mergePid), "admission did not wait for the merge row lock");
      assertThrows(TimeoutException.class, () -> write.get(300, TimeUnit.MILLISECONDS));
      allowMergeCommit.countDown();
      merge.get(10, TimeUnit.SECONDS);
      DomainException rejected =
          assertInstanceOf(DomainException.class, write.get(10, TimeUnit.SECONDS));
      assertEquals(OCCUPANCY_REASON, rejected.reason());

      Long second = nextId();
      seedHarnessRoot(nextId(), nextId(), second, nextId());
      var admissionHolder = new CompletableFuture<Integer>();
      CountDownLatch releaseAdmission = new CountDownLatch(1);
      guard.onCheck =
          checkedThread -> {
            if (checkedThread.equals(second)) {
              assertHeldByAnotherConnection(checkedThread);
            }
          };
      Future<String> guardedWrite =
          pool.submit(
              () ->
                  tx.execute(
                      status -> {
                        admission().requireFree(second);
                        admissionHolder.complete(
                            jdbc.sql("select pg_backend_pid()").query(Integer.class).single());
                        await(releaseAdmission);
                        return "accepted";
                      }));
      int admissionPid = admissionHolder.get(5, TimeUnit.SECONDS);

      Future<String> competingMerge =
          pool.submit(
              () ->
                  tx.execute(
                      status -> {
                        lockThreadRows(List.of(second));
                        return "merged";
                      }));
      assertTrue(awaitBlockedBy(admissionPid), "merge did not wait for the admission row lock");
      assertThrows(TimeoutException.class, () -> competingMerge.get(300, TimeUnit.MILLISECONDS));
      releaseAdmission.countDown();
      assertEquals("accepted", guardedWrite.get(10, TimeUnit.SECONDS));
      assertEquals("merged", competingMerge.get(10, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void unauthorizedActorIsRejectedBeforeOccupancyCheckOnOccupiedThread() {
    Fixture f = fixture("authz");
    Long outsider = user("guard-outsider");
    guard.occupied.add(f.threadId());

    DomainException outsiderError =
        assertThrows(
            DomainException.class,
            () ->
                turns.submit(
                    f.threadId().toString(),
                    UUID.randomUUID().toString(),
                    startDto(f, "intruder"),
                    principal(outsider)));
    assertEquals(DomainErrorCode.NOT_FOUND, outsiderError.code());
    assertEquals(
        0, guard.calls.get(), "occupancy must not be read before account/space authorization");

    DomainException forkError =
        assertThrows(
            DomainException.class,
            () ->
                forks().create(outsider, f.spaceId(), UUID.randomUUID(), forkRequest(f, nextId())));
    assertEquals(DomainErrorCode.NOT_FOUND, forkError.code());
    assertEquals(0, guard.calls.get());

    Long member = user("guard-member");
    spaces.putMember(f.actor(), f.spaceId(), member, Role.MEMBER);
    DomainException unsharedAgentError =
        assertThrows(
            DomainException.class,
            () ->
                turns.submit(
                    f.threadId().toString(),
                    UUID.randomUUID().toString(),
                    startDto(f, "no asset"),
                    principal(member)));
    assertEquals(DomainErrorCode.NOT_FOUND, unsharedAgentError.code());
    assertEquals(0, guard.calls.get(), "asset authorization must precede occupancy check");
  }

  @Test
  void occupiedThreadRejectsNewStartAndAppendWhileAllowingExactReplay() {
    Fixture f = fixture("send");
    Fixture idleOccupied = fixture("idle-send");
    UUID startKey = UUID.randomUUID();
    HarnessTurnReceiptDTO startReceipt =
        turns.submit(
            f.threadId().toString(),
            startKey.toString(),
            startDto(f, "opening"),
            principal(f.actor()));
    assertNotNull(startReceipt);

    UUID appendKey = UUID.randomUUID();
    Long controlId = DecimalLongs.parsePositive(startReceipt.controlId(), "controlId");
    HarnessTurnReceiptDTO appendReceipt =
        turns.submit(
            f.threadId().toString(),
            appendKey.toString(),
            appendDto(controlId, "next"),
            principal(f.actor()));
    assertNotNull(appendReceipt);

    guard.occupied.add(f.threadId());
    guard.occupied.add(idleOccupied.threadId());
    int callsBeforeReplays = guard.calls.get();

    assertEquals(
        startReceipt,
        turns.submit(
            f.threadId().toString(),
            startKey.toString(),
            startDto(f, "opening"),
            principal(f.actor())));
    assertEquals(
        appendReceipt,
        turns.submit(
            f.threadId().toString(),
            appendKey.toString(),
            appendDto(controlId, "next"),
            principal(f.actor())));
    assertEquals(
        callsBeforeReplays, guard.calls.get(), "accepted exact replays must skip occupancy");

    long commandsBefore = commandCount(f.threadId());
    DomainException appendConflict =
        assertThrows(
            DomainException.class,
            () ->
                turns.submit(
                    f.threadId().toString(),
                    UUID.randomUUID().toString(),
                    appendDto(controlId, "fresh append"),
                    principal(f.actor())));
    assertEquals(OCCUPANCY_REASON, appendConflict.reason());

    DomainException startConflict =
        assertThrows(
            DomainException.class,
            () ->
                turns.submit(
                    idleOccupied.threadId().toString(),
                    UUID.randomUUID().toString(),
                    startDto(idleOccupied, "fresh start"),
                    principal(idleOccupied.actor())));
    assertEquals(OCCUPANCY_REASON, startConflict.reason());
    assertEquals(commandsBefore, commandCount(f.threadId()));
    assertEquals(0, commandCount(idleOccupied.threadId()));
  }

  @Test
  void branchAdmissionTakesSessionUpdateLockBeforeRuntimeCreatesAnotherRoot() {
    Fixture f = fixture("session-lock");
    tx.executeWithoutResult(
        ignored -> {
          admission().requireFreeForBranch(f.threadId());
          // A second key-share would succeed if the first writer still needed a lock upgrade.
          try (Connection connection =
                  DriverManager.getConnection(
                      POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
              PreparedStatement statement =
                  connection.prepareStatement(
                      "select id from harness_session where id = ? for key share nowait")) {
            statement.setObject(1, f.sessionId());
            assertEquals(
                "55P03", sqlState(assertThrows(SQLException.class, statement::executeQuery)));
          } catch (SQLException e) {
            throw new AssertionError(e);
          }
        });
  }

  @Test
  void occupiedSourceBlocksBranchAndForkWhileAllowingAcceptedBranchReplay() {
    Fixture f = fixture("branch");
    Long turnEndId = appendTurnEnd(f);
    UUID branchKey = UUID.randomUUID();
    var request =
        new ChatSpaceBranchCreateDTO(
            "branched",
            null,
            turnEndId,
            f.agentId(),
            List.of(new HarnessUserMessageContentDTO.TextDTO("branch input")),
            false);
    var branchReceipt =
        sessionCreation().branch(f.actor(), f.spaceId(), f.threadId(), branchKey, request);
    assertNotNull(branchReceipt);

    guard.occupied.add(f.threadId());
    int callsBeforeReplay = guard.calls.get();
    assertEquals(
        branchReceipt,
        sessionCreation().branch(f.actor(), f.spaceId(), f.threadId(), branchKey, request));
    assertEquals(callsBeforeReplay, guard.calls.get());

    long branchesBefore = publicThreadCount(f.sessionId());
    DomainException branchConflict =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation()
                    .branch(f.actor(), f.spaceId(), f.threadId(), UUID.randomUUID(), request));
    assertEquals(OCCUPANCY_REASON, branchConflict.reason());
    assertEquals(branchesBefore, publicThreadCount(f.sessionId()));

    DomainException forkConflict =
        assertThrows(
            DomainException.class,
            () ->
                forks()
                    .create(f.actor(), f.spaceId(), UUID.randomUUID(), forkRequest(f, turnEndId)));
    assertEquals(OCCUPANCY_REASON, forkConflict.reason());
  }

  @Test
  void occupiedTargetBlocksScheduledRunAndSessionDeletionUntilReleased() {
    Fixture f = fixture("schedule-delete");
    var draft =
        new ChatSpaceScheduleDraftDTO(
            "Continue later",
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
            f.agentId(),
            new ChatSpaceScheduleTargetDTO(
                ScheduleTargetType.CONTINUE, f.threadId(), null, null, null, null));
    var schedule = schedules().create(f.actor(), f.spaceId(), UUID.randomUUID(), draft);
    var scheduledSessions = context.getBean(ChatSpaceSessions.class);
    assertEquals(
        "SESSION_SCHEDULE_TARGET",
        assertThrows(
                DomainException.class,
                () ->
                    scheduledSessions.remove(
                        f.actor(), f.spaceId(), new ChatSpaceSessions.Remove(f.sessionId(), null)))
            .reason());

    var dispatcher = context.getBean(ChatSpaceScheduleDispatcher.class);
    UUID runKey = UUID.randomUUID();
    ChatSpaceScheduleRunDTO acceptedRun =
        dispatcher.run(f.actor(), f.spaceId(), schedule.id(), runKey);
    assertEquals(ScheduleRunOutcome.SUBMITTED, acceptedRun.result());

    guard.occupied.add(f.threadId());
    assertEquals(acceptedRun, dispatcher.run(f.actor(), f.spaceId(), schedule.id(), runKey));
    long commandsBefore = commandCount(f.threadId());
    ChatSpaceScheduleRunDTO rejectedRun =
        dispatcher.run(f.actor(), f.spaceId(), schedule.id(), UUID.randomUUID());
    assertEquals(ScheduleRunOutcome.NOT_SUBMITTED, rejectedRun.result());
    assertEquals(OCCUPANCY_REASON, rejectedRun.reason());
    assertEquals(commandsBefore, commandCount(f.threadId()));

    Fixture other = fixture("delete");
    guard.occupied.add(other.threadId());
    var sessions = context.getBean(ChatSpaceSessions.class);
    DomainException deleteConflict =
        assertThrows(
            DomainException.class,
            () ->
                sessions.remove(
                    other.actor(),
                    other.spaceId(),
                    new ChatSpaceSessions.Remove(other.sessionId(), null)));
    assertEquals(OCCUPANCY_REASON, deleteConflict.reason());
    assertTrue(placementExists(other.sessionId()));

    guard.occupied.remove(other.threadId());
    sessions.remove(
        other.actor(), other.spaceId(), new ChatSpaceSessions.Remove(other.sessionId(), null));
    assertTrue(placementExists(other.sessionId()));
    assertTrue(
        sessions.trash(other.actor(), other.spaceId(), null, 20).stream()
            .anyMatch(item -> item.sessionId().equals(other.sessionId())));
  }

  @Test
  void pendingTrashMoveExcludesKnownThreadAdmissionOnAnotherConnection() throws Exception {
    var f = fixture("trash-race");
    var sessions = context.getBean(ChatSpaceSessions.class);
    var moved = new CompletableFuture<Integer>();
    var commit = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var removal =
          pool.submit(
              () ->
                  tx.executeWithoutResult(
                      status -> {
                        sessions.remove(
                            f.actor(),
                            f.spaceId(),
                            new ChatSpaceSessions.Remove(f.sessionId(), null));
                        moved.complete(
                            jdbc.sql("select pg_backend_pid()").query(Integer.class).single());
                        await(commit);
                      }));
      try {
        int holder = moved.get(5, TimeUnit.SECONDS);
        var start =
            pool.submit(
                () ->
                    captureFailure(
                        () ->
                            tx.executeWithoutResult(
                                status ->
                                    context
                                        .getBean(HarnessTurnAuthorization.class)
                                        .lockStart(f.actor(), f.threadId(), f.agentId()))));
        assertTrue(awaitBlockedBy(holder), "admission did not wait for the placement lock");
        commit.countDown();
        removal.get(10, TimeUnit.SECONDS);
        var denied = assertInstanceOf(DomainException.class, start.get(10, TimeUnit.SECONDS));
        assertEquals("RESOURCE_NOT_FOUND", denied.reason());
      } finally {
        commit.countDown();
      }
    }
  }

  private boolean awaitBlockedBy(int holder) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (System.nanoTime() < deadline) {
      if (jdbc.sql(
              """
          select exists(select 1 from pg_stat_activity
            where wait_event_type = 'Lock' and :holder = any(pg_blocking_pids(pid)))
          """)
          .param("holder", holder)
          .query(Boolean.class)
          .single()) {
        return true;
      }
      Thread.sleep(20);
    }
    return false;
  }

  private ThreadOperationAdmission admission() {
    return context.getBean(ThreadOperationAdmission.class);
  }

  private ChatSpaceForks forks() {
    return context.getBean(ChatSpaceForks.class);
  }

  private ChatSpaceSessionCreation sessionCreation() {
    return context.getBean(ChatSpaceSessionCreation.class);
  }

  private ChatSpaceSchedules schedules() {
    return context.getBean(ChatSpaceSchedules.class);
  }

  private static StudioPrincipal principal(Long actor) {
    return new StudioPrincipal(actor, StudioRole.USER);
  }

  private static ChatSpaceForks.Request forkRequest(Fixture f, Long cut) {
    return new ChatSpaceForks.Request(
        f.sessionId(),
        f.threadId(),
        cut,
        "forked",
        f.environmentId(),
        "/pinned",
        WorkspaceMode.EXISTING,
        null);
  }

  private void lockThreadRows(List<Long> ids) {
    jdbc.sql("select id from harness_thread where id in (:ids) order by id for update")
        .param("ids", ids)
        .query(Long.class)
        .list();
  }

  private void assertHeldByAnotherConnection(Long threadId) {
    try (Connection connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        PreparedStatement statement =
            connection.prepareStatement(
                "select id from harness_thread where id = ? for update nowait")) {
      statement.setObject(1, threadId);
      statement.executeQuery();
      throw new AssertionError("guard ran without holding the harness_thread row lock");
    } catch (SQLException ex) {
      assertEquals("55P03", sqlState(ex));
    }
    try (Connection connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        PreparedStatement statement =
            connection.prepareStatement(
                "select pg_try_advisory_xact_lock(hashtextextended('harness-tree:' || cast(? as text), 0))")) {
      statement.setObject(1, threadId);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
        assertTrue(!rows.getBoolean(1), "occupancy check must run under the tree advisory lock");
      }
    } catch (SQLException ex) {
      throw new IllegalStateException(ex);
    }
  }

  private static String sqlState(Throwable error) {
    Throwable current = error;
    while (current != null) {
      if (current instanceof SQLException sql) {
        return sql.getSQLState();
      }
      current = current.getCause();
    }
    return null;
  }

  private record Fixture(
      Long actor,
      Long spaceId,
      Long environmentId,
      Long sessionId,
      Long threadId,
      Long headId,
      Long agentId) {}

  private Fixture fixture(String name) {
    Long actor = user(name + "-owner");
    Long spaceId = spaces.create(actor, name + "-space").id();
    Long environmentId = environment(actor);
    Long agentId = agent(actor);
    Long sessionId = nextId();
    Long headId = nextId();
    Long threadId = nextId();
    var settings = new BranchSettings(agentId, BuiltinExecution.of(nextId(), null));
    seedHarnessRoot(sessionId, headId, threadId, settings);
    jdbc.sql(
            """
            insert into space_session
              (space_id, group_id, position, session_id, environment_id, workspace_mode, cwd, created_by_user_id)
            values (:space, :group, 0, :session, :environment, 'EXISTING', '/pinned', :actor)
            """)
        .param("space", spaceId)
        .param("group", ChatSpaceGroups.root(jdbc, spaceId))
        .param("session", sessionId)
        .param("environment", environmentId)
        .param("actor", actor)
        .update();
    return new Fixture(actor, spaceId, environmentId, sessionId, threadId, headId, agentId);
  }

  private static HarnessTurnSubmissionDTO startDto(Fixture f, String text) {
    return new HarnessTurnSubmissionDTO(
        f.headId().toString(),
        f.agentId().toString(),
        null,
        null,
        List.of(new HarnessUserMessageContentDTO.TextDTO(text)));
  }

  private static HarnessTurnSubmissionDTO appendDto(Long controlId, String text) {
    return new HarnessTurnSubmissionDTO(
        null,
        null,
        null,
        controlId.toString(),
        List.of(new HarnessUserMessageContentDTO.TextDTO(text)));
  }

  private long commandCount(Long threadId) {
    return jdbc.sql("select count(*) from harness_thread_command where thread_id = :thread")
        .param("thread", threadId)
        .query(Long.class)
        .single();
  }

  private long publicThreadCount(Long sessionId) {
    return jdbc.sql(
            "select count(*) from harness_thread where session_id = :session and parent_thread_id is null")
        .param("session", sessionId)
        .query(Long.class)
        .single();
  }

  private boolean placementExists(Long sessionId) {
    return jdbc.sql("select 1 from space_session where session_id = :session")
        .param("session", sessionId)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  private TurnPreparation preparation() {
    TurnPreparation preparation = mock(TurnPreparation.class);
    when(preparation.select(any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              TurnPreparation.Selection selection = mock(TurnPreparation.Selection.class);
              when(selection.purpose()).thenReturn(inv.getArgument(0));
              when(selection.actorId()).thenReturn(inv.getArgument(1));
              when(selection.target()).thenReturn(inv.getArgument(2));
              when(selection.spaceId()).thenReturn(inv.getArgument(3));
              when(selection.placement()).thenReturn(inv.getArgument(4));
              when(selection.agent()).thenReturn(inv.getArgument(5));
              return selection;
            });
    when(preparation.prepare(any(TurnPreparation.Selection.class)))
        .thenAnswer(
            inv -> {
              TurnPreparation.Prepared prepared = mock(TurnPreparation.Prepared.class);
              when(prepared.selection()).thenReturn(inv.getArgument(0));
              return prepared;
            });
    when(preparation.freeze(any(), any())).thenReturn("{\"prepared\":true}");
    return preparation;
  }

  private AgentRuntime runtimeAgent(Long agentId) {
    Long owner =
        jdbc.sql("select owner_user_id from agent where id = :id")
            .param("id", agentId)
            .query(Long.class)
            .single();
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

  private Long user(String prefix) {
    Long id = nextId();
    jdbc.sql(
            "insert into user_account(id,username,password_hash,role) values (:id,:username,'x','USER')")
        .param("id", id)
        .param("username", prefix.substring(0, Math.min(prefix.length(), 15)) + "-" + id)
        .update();
    return id;
  }

  private Long environment(Long owner) {
    Long id = nextId();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config) values (:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", owner)
        .param("name", "env-" + id)
        .update();
    return id;
  }

  private Long agent(Long owner) {
    Long providerId = nextId();
    jdbc.sql(
            "insert into provider (id, owner_user_id, name, kind) values (:id, :owner, 'provider', 'openai')")
        .param("id", providerId)
        .param("owner", owner)
        .update();
    Long modelId = nextId();
    jdbc.sql(
            "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config) values (:id, :owner, :name, 'MODEL', :provider, 'wire', :config::jsonb)")
        .param("id", modelId)
        .param("owner", owner)
        .param("name", "model-" + modelId)
        .param("provider", providerId)
        .param("config", MODEL_CONFIG)
        .update();
    Long id = nextId();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,default_model_id) values (:id,:owner,:name,'builtin',:model)")
        .param("id", id)
        .param("owner", owner)
        .param("model", modelId)
        .param("name", "agent-" + id)
        .update();
    return id;
  }

  private Long appendTurnEnd(Fixture f) {
    Long startId = nextId();
    Long userId = nextId();
    Long assistantId = nextId();
    Long endId = nextId();
    var settings = new BranchSettings(f.agentId(), BuiltinExecution.of(nextId(), null));
    harnessStore.transaction(
        storeTx -> {
          var source = storeTx.threads().lock(f.threadId()).orElseThrow();
          Instant now = storeTx.now();
          storeTx
              .entries()
              .insert(
                  new Entry(
                      startId,
                      f.sessionId(),
                      f.headId(),
                      new TurnStartPayload(TurnStartReason.INPUT, settings, f.threadId()),
                      now));
          storeTx
              .entries()
              .insert(
                  new Entry(
                      userId,
                      f.sessionId(),
                      startId,
                      new MessagePayload(AgentMessage.user("Question"), null, null),
                      now));
          storeTx
              .entries()
              .insert(
                  new Entry(
                      assistantId,
                      f.sessionId(),
                      userId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new TextMessageContent("Answer"))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L)),
                          null),
                      now));
          storeTx
              .entries()
              .insert(
                  new Entry(
                      endId,
                      f.sessionId(),
                      assistantId,
                      new TurnEndPayload(startId, TurnEndOutcome.COMPLETED, false, null),
                      now));
          storeTx.threads().update(source.advanceHead(endId, now));
          return null;
        });
    return endId;
  }

  private void seedHarnessRoot(Long sessionId, Long headId, Long threadId, Long agentId) {
    seedHarnessRoot(
        sessionId,
        headId,
        threadId,
        new BranchSettings(agentId, BuiltinExecution.of(nextId(), null)));
  }

  private void seedHarnessRoot(
      Long sessionId, Long headId, Long threadId, BranchSettings settings) {
    harnessStore.transaction(
        storeTx -> {
          Instant now = storeTx.now();
          storeTx.sessions().insert(new Session(sessionId, "guard", now));
          storeTx
              .entries()
              .insert(new Entry(headId, sessionId, null, new RootPayload(settings), now));
          storeTx
              .threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      null,
                      headId,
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

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting for concurrency barrier");
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(ex);
    }
  }

  private interface FailureCall {
    void run();
  }

  private static Throwable captureFailure(FailureCall call) {
    try {
      call.run();
      return null;
    } catch (Throwable failure) {
      return failure;
    }
  }

  private static final class RecordingGuard implements ThreadOperationGuard {
    private final Set<Long> occupied = ConcurrentHashMap.newKeySet();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile Consumer<Long> onCheck = ignored -> {};

    @Override
    public void requireFree(Long threadId) {
      calls.incrementAndGet();
      onCheck.accept(threadId);
      if (occupied.contains(threadId)) {
        throw DomainException.conflict(OCCUPANCY_REASON, "Thread is occupied by another operation");
      }
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement(proxyTargetClass = true)
  @ComponentScan(
      basePackages = "fun.fengwk.kkstudio.studio",
      useDefaultFilters = true,
      excludeFilters =
          @ComponentScan.Filter(
              type = FilterType.ASSIGNABLE_TYPE,
              classes = TestConfiguration.class))
  static class TestConfiguration {}
}
