package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.ChatSpaceTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Checkout;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Status;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.ResourceDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlWorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeNotifier;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsRepository;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.storage.StorageMaintenanceWakeup;
import fun.fengwk.kkstudio.platform.storage.persistence.SessionBlobRefRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageFileGrantRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3PresignService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageObjectCleanupService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;
import fun.fengwk.kkstudio.studio.ChatSpaceCreations.CheckoutIntent;
import fun.fengwk.kkstudio.studio.ChatSpaceCreations.Kind;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTriggerType;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Runs real admission, history and resource references across the reservation and write
 * transactions.
 */
@Testcontainers
class ChatSpaceCreationReplayPostgresTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static final String CWD = "/repo";
  private static final String COMMIT = "a".repeat(40);
  private static DriverManagerDataSource dataSource;

  private final Long actor = nextId();
  private final Long agent = nextId();
  private final Long environment = nextId();
  private final HostStamp host = new HostStamp(EnvironmentId.of(environment), UUID.randomUUID());
  private final HostWorkspace workspace = mock(HostWorkspace.class);
  private final EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);

  private AnnotationConfigApplicationContext context;
  private JdbcClient jdbc;
  private TransactionTemplate tx;
  private HarnessRuntime harness;
  private ChatSpaceSessionCreation sessions;
  private ChatSpaceForks forks;
  private Long space;
  private Long model;

  @BeforeAll
  static void migrate() {
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    Flyway.configure().dataSource(dataSource).load().migrate();
  }

  @BeforeEach
  void setup() {
    jdbc = JdbcClient.create(dataSource);
    model = seedAccountAndAssets();
    context = newNode();
    jdbc = context.getBean(JdbcClient.class);
    tx = new TransactionTemplate(context.getBean(JdbcTransactionManager.class));
    harness = context.getBean(HarnessRuntime.class);
    space = context.getBean(ChatSpaceService.class).create(actor, "Source").id();
    sessions = context.getBean(ChatSpaceSessionCreation.class);
    forks = context.getBean(ChatSpaceForks.class);
    when(queries.ready(host.environmentId())).thenReturn(Optional.of(host));
    when(queries.directory(host, CWD, DirectoryUse.SESSION_CREATE)).thenReturn(true);
    when(queries.directory(host, CWD, DirectoryUse.FORK)).thenReturn(true);
    when(queries.agentContext(any(), any(), any(), anyBoolean()))
        .thenReturn(HostAgentContext.EMPTY);
    when(workspace.available(host)).thenReturn(true);
    when(workspace.prepare(any()))
        .thenAnswer(
            call -> {
              assertOutsideTransaction();
              return checkout(call.getArgument(0), COMMIT);
            });
  }

  private AnnotationConfigApplicationContext newNode() {
    var ds =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    var manager = new JdbcTransactionManager(ds);
    var notifications = mock(NotificationBus.class);
    var store =
        new PostgresqlBuiltinHarnessStore(ds, manager, ChatSpaceTestIds::nextId, notifications);
    var harness =
        new HarnessRuntime(
            store,
            new DriverRegistry(
                new BuiltinAgentDriver(
                    (thread, session, entries, preparation) -> {
                      throw new AssertionError("No execution worker is started");
                    },
                    mock(ModelProcessor.class))),
            () -> new CompactionConfig(20_000));
    var context = new AnnotationConfigApplicationContext();
    context.register(
        Transactions.class,
        StudioUserLock.class,
        PostCommitDispatcher.class,
        AgentAccessQuery.class,
        AgentShareRepository.class,
        AgentShareService.class,
        EnvironmentShareRepository.class,
        EnvironmentShareService.class,
        AgentRepository.class,
        ModelRepository.class,
        ProviderRepository.class,
        ModelImageCountLimitResolver.class,
        EnvironmentAccessQuery.class,
        EnvironmentRepository.class,
        EnvironmentChangeNotifier.class,
        SpaceDirectoryInputs.class,
        SpaceAccess.class,
        ChatSpaceJdbcRelations.class,
        ChatSpaceService.class,
        ChatSpaceRevocations.class,
        ChatSpaceDirectory.class,
        ChatSpaceSessions.class,
        ChatSpaceThreadWorkspaces.class,
        ChatSpaceThreadOperations.class,
        ChatSpaceCreations.class,
        ChatSpaceSessionCreation.class,
        ChatSpaceForks.class,
        ChatSpaceSchedules.class,
        ChatSpaceScheduleRepository.class,
        ChatSpaceScheduleTargets.class,
        ChatSpaceScheduleDispatcher.class,
        ChatSpaceDelegationService.class,
        ChatSpaceDelegationLedger.class,
        HarnessTurnAuthorization.class,
        HarnessPlacementQuery.class,
        ThreadOperationAdmission.class,
        PostgresqlWorkspaceVersions.class,
        TurnPreparation.class,
        SessionCwdProbe.class,
        SessionDirectoryProbe.class,
        HarnessCommandAcceptanceOrchestrator.class,
        StorageBlobRepository.class,
        StorageFileGrantRepository.class,
        StorageFileGrants.class,
        SessionBlobRefRepository.class,
        SessionBlobRefManager.class,
        SystemSettingsSnapshot.class,
        SystemSettingsRepository.class,
        SystemSettingsCodec.class,
        SystemSettingsChangeNotifier.class);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(ds));
    context.registerBean(JdbcTransactionManager.class, () -> manager);
    context.registerBean(IdGenerator.class, () -> ChatSpaceTestIds::nextId);
    context.registerBean(NotificationBus.class, () -> notifications);
    context.registerBean(HarnessStore.class, () -> store);
    context.registerBean(HarnessRuntime.class, () -> harness);
    context.registerBean(HostWorkspace.class, () -> workspace);
    context.registerBean(EnvironmentHostQueries.class, () -> queries);
    context.registerBean(EnvironmentRegistry.class, () -> mock(EnvironmentRegistry.class));
    context.registerBean(EnvironmentSkillSync.class, () -> mock(EnvironmentSkillSync.class));
    context.registerBean(LocalTurnPreparation.class, () -> mock(LocalTurnPreparation.class));
    context.registerBean(StorageUploadService.class, () -> mock(StorageUploadService.class));
    context.registerBean(
        TempUploadReceiptService.class, () -> mock(TempUploadReceiptService.class));
    var agents = mock(AgentRuntimeReader.class);
    context.registerBean(AgentRuntimeReader.class, () -> agents);
    context.registerBean(
        StorageBlobManager.class,
        () ->
            new StorageBlobManager(
                context.getBean(StorageBlobRepository.class),
                mock(S3StorageService.class),
                mock(S3PresignService.class),
                context.getBeanProvider(StorageMaintenanceWakeup.class),
                mock(StorageObjectCleanupService.class),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                manager));
    context.refresh();
    when(agents.resolve(agent, null))
        .thenAnswer(
            call ->
                new AgentRuntime(
                    context.getBean(AgentRepository.class).getById(actor, agent),
                    context.getBean(ModelRepository.class).getById(actor, model),
                    "default",
                    List.of(),
                    null));
    return context;
  }

  @AfterEach
  void close() {
    context.close();
  }

  @Test
  void concurrentEmptyCreateAndLostClientReplyUseOneReservationAndNoCommand() throws Exception {
    var key = UUID.randomUUID();
    var request = empty(WorkspaceMode.MANAGED, "Empty");
    assertThrows(
        IllegalTransactionStateException.class,
        () -> tx.execute(status -> sessions.create(actor, space, key, request)));
    var preparing = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    doAnswer(
            call -> {
              try {
                assertOutsideTransaction();
                var reserved = target(key, "PREPARING");
                assertEquals(reserved, call.getArgument(0));
                assertNoPlacement(reserved);
              } finally {
                preparing.countDown();
              }
              assertTrue(finish.await(10, TimeUnit.SECONDS));
              return checkout(call.getArgument(0), COMMIT);
            })
        .when(workspace)
        .prepare(any());
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> sessions.create(actor, space, key, request));
      try {
        assertTrue(preparing.await(10, TimeUnit.SECONDS));
        pool.submit(
                () ->
                    assertReason(
                        "CREATION_IN_PROGRESS", () -> sessions.create(actor, space, key, request)))
            .get(10, TimeUnit.SECONDS);
      } finally {
        finish.countDown();
      }
      var created = first.get(10, TimeUnit.SECONDS);
      var replay = sessions.create(actor, space, key, request);
      assertEquals(created, replay);
      var reserved = target(key, "ACCEPTED");
      assertEquals(
          new ChatSpaceSessionCreatedDTO(reserved.sessionId(), reserved.threadId()), created);
      var history = harness.getThreadHistory(created.threadId());
      assertEquals(created.sessionId(), history.thread().sessionId());
      assertEquals("main", history.thread().name());
      assertEquals(1, history.path().entries().size());
      assertInstanceOf(RootPayload.class, history.path().entries().getFirst().payload());
      assertEquals(1L, history.thread().nextCommandSequence());
      assertIdle(created.threadId());
      assertReason(
          "IDEMPOTENCY_KEY_REUSED",
          () -> sessions.create(actor, space, key, empty(WorkspaceMode.MANAGED, "Different")));
      jdbc.sql("update user_account set disabled_at=clock_timestamp() where id=?")
          .param(actor)
          .update();
      assertNotFound(() -> sessions.create(actor, space, key, request));
      verify(workspace).prepare(reserved);
    }
  }

  @Test
  void acceptedSessionReplayRequiresBothCurrentDirectShares() {
    Long borrower = nextId();
    jdbc.sql(
            "insert into user_account (id, username, password_hash, role) values (?, ?, 'test-fixture', 'USER')")
        .params(borrower, "borrower-" + borrower)
        .update();
    Long targetSpace = context.getBean(ChatSpaceService.class).create(borrower, "Borrowed").id();
    var agents = context.getBean(AgentShareService.class);
    var environments = context.getBean(EnvironmentShareService.class);
    agents.share(actor, agent, borrower);
    environments.share(actor, environment, borrower);
    var key = UUID.randomUUID();
    var request = empty(WorkspaceMode.MANAGED, "Shared");
    var original = sessions.create(borrower, targetSpace, key, request);

    agents.unshare(actor, agent, borrower);
    assertNotFound(() -> sessions.create(borrower, targetSpace, key, request));
    agents.share(actor, agent, borrower);
    environments.unshare(actor, environment, borrower);
    assertNotFound(() -> sessions.create(borrower, targetSpace, key, request));
    environments.share(actor, environment, borrower);
    assertEquals(original, sessions.create(borrower, targetSpace, key, request));
    verify(workspace).prepare(any());
  }

  @Test
  void unknownAfterHostCallDoesNotExposeTargetOrRestartEvenAfterLeaseExpires() {
    var key = UUID.randomUUID();
    var request = empty(WorkspaceMode.MANAGED, "Unknown");
    doThrow(EnvironmentHostQueries.unavailable("Lost host reply")).when(workspace).prepare(any());
    when(workspace.inspect(any()))
        .thenAnswer(
            call -> {
              assertOutsideTransaction();
              Target target = call.getArgument(0);
              return new Status(directory(target), null, "NOT_PREPARED");
            });
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> sessions.create(actor, space, key, request));
    var reserved = target(key, "PREPARING");
    expire(key);
    try (var peer = newNode()) {
      var recovery = peer.getBean(ChatSpaceSessionCreation.class);
      assertReason("CREATION_IN_PROGRESS", () -> recovery.create(actor, space, key, request));
    }
    assertEquals(reserved, target(key, "PREPARING"));
    assertNoPlacement(reserved);
    verify(workspace).prepare(reserved);
    verify(workspace, times(2)).inspect(reserved);
  }

  @Test
  void expiredOriginalOwnerCannotPublishWhilePeerVerifiesAndReplaysSameTarget() throws Exception {
    var key = UUID.randomUUID();
    var request = empty(WorkspaceMode.MANAGED, "Expired owner");
    var preparing = new CountDownLatch(1);
    var finishPrepare = new CountDownLatch(1);
    var inspecting = new CountDownLatch(1);
    var finishInspect = new CountDownLatch(1);
    doAnswer(
            call -> {
              assertOutsideTransaction();
              preparing.countDown();
              assertTrue(finishPrepare.await(10, TimeUnit.SECONDS));
              return checkout(call.getArgument(0), COMMIT);
            })
        .when(workspace)
        .prepare(any());
    when(workspace.inspect(any()))
        .thenAnswer(
            call -> {
              assertOutsideTransaction();
              inspecting.countDown();
              assertTrue(finishInspect.await(10, TimeUnit.SECONDS));
              return healthy(call.getArgument(0), COMMIT);
            });
    try (var peer = newNode();
        var pool = Executors.newFixedThreadPool(2)) {
      var recovery = peer.getBean(ChatSpaceSessionCreation.class);
      var original =
          pool.submit(
              () ->
                  assertReason(
                      "CREATION_LEASE_LOST", () -> sessions.create(actor, space, key, request)));
      try {
        assertTrue(preparing.await(10, TimeUnit.SECONDS));
        var reserved = target(key, "PREPARING");
        assertNoPlacement(reserved);
        expire(key);
        var winner = pool.submit(() -> recovery.create(actor, space, key, request));
        assertTrue(inspecting.await(10, TimeUnit.SECONDS));
        assertReason("CREATION_IN_PROGRESS", () -> sessions.create(actor, space, key, request));
        assertReason(
            "IDEMPOTENCY_KEY_REUSED",
            () -> sessions.create(actor, space, key, empty(WorkspaceMode.MANAGED, "Different")));
        finishPrepare.countDown();
        original.get(10, TimeUnit.SECONDS);
        assertNoPlacement(reserved);
        finishInspect.countDown();
        var created = winner.get(10, TimeUnit.SECONDS);
        assertEquals(
            new ChatSpaceSessionCreatedDTO(reserved.sessionId(), reserved.threadId()), created);
        assertEquals(created, sessions.create(actor, space, key, request));
        assertIdle(created.threadId());
        verify(workspace).prepare(reserved);
        verify(workspace).inspect(reserved);
        verify(workspace, never()).fork(any(), any());
        verify(workspace, never()).snapshot(any(), any());
      } finally {
        finishPrepare.countDown();
        finishInspect.countDown();
      }
    }
  }

  @Test
  void crashedBeforeSendingCheckoutIsStillOnlyInspectable() {
    var key = UUID.randomUUID();
    var request = empty(WorkspaceMode.MANAGED, "Maybe sent");
    var creations = context.getBean(ChatSpaceCreations.class);
    var hash =
        ChatSpaceSessionCreation.sha256(StrictJson.standard().write(request, "session creation"));
    var owner =
        tx.execute(
            status ->
                creations.reserve(space, actor, Kind.SESSION, space, key, hash, null, environment));
    var intent = new CheckoutIntent(host, null, null, false);
    creations.recordCheckout(owner, intent);
    expire(key);
    try (var peer = newNode()) {
      assertReason(
          "CREATION_IN_PROGRESS",
          () -> peer.getBean(ChatSpaceSessionCreation.class).create(actor, space, key, request));
    }
    var reserved = target(key, "PREPARING");
    assertNoPlacement(reserved);
    assertReason("CREATION_LEASE_LOST", () -> creations.recordCheckout(owner, intent));
    assertReason(
        "CREATION_LEASE_LOST", () -> tx.executeWithoutResult(s -> creations.markAborted(owner)));
    verify(workspace).inspect(reserved);
    verify(workspace, never()).prepare(any());
    verify(workspace, never()).fork(any(), any());
    verify(workspace, never()).snapshot(any(), any());
  }

  @Test
  void replacementDaemonCannotSupplyEvidenceForOriginalCheckout() {
    var key = UUID.randomUUID();
    var request = empty(WorkspaceMode.MANAGED, "Host replaced");
    doThrow(EnvironmentHostQueries.unavailable("Lost reply")).when(workspace).prepare(any());
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> sessions.create(actor, space, key, request));
    var reserved = target(key, "PREPARING");
    expire(key);
    var replacement = new HostStamp(host.environmentId(), UUID.randomUUID());
    when(queries.ready(host.environmentId())).thenReturn(Optional.of(replacement));

    try (var peer = newNode()) {
      assertReason(
          EnvironmentHostQueries.HOST_PREPARATION_STALE,
          () -> peer.getBean(ChatSpaceSessionCreation.class).create(actor, space, key, request));
    }
    assertNoPlacement(target(key, "PREPARING"));
    verify(workspace).prepare(reserved);
    verify(workspace).inspect(any());
    verify(workspace).inspect(reserved);
    verify(workspace, never()).available(replacement);
  }

  @Test
  void forkRecoversLostHostReplyRetainsFormalFileAndHonorsTombstone() {
    var source = sourceWithFile(WorkspaceMode.EXISTING);
    Long destination = context.getBean(ChatSpaceService.class).create(actor, "Destination").id();
    var key = UUID.randomUUID();
    var request = fork(source, WorkspaceMode.MANAGED);
    var completed = new AtomicReference<Target>();
    doAnswer(
            call -> {
              assertOutsideTransaction();
              completed.set(call.getArgument(0));
              throw EnvironmentHostQueries.unavailable("Lost host reply after preparation");
            })
        .when(workspace)
        .prepare(any());
    when(workspace.inspect(any()))
        .thenAnswer(
            call -> {
              assertOutsideTransaction();
              assertEquals(completed.get(), call.getArgument(0));
              return healthy(completed.get(), COMMIT);
            });
    var created = forks.create(actor, destination, key, request);
    var reserved = target(key, "ACCEPTED");
    assertEquals(new ChatSpaceForks.Created(reserved.sessionId(), reserved.threadId()), created);
    assertNotEquals(source.created().sessionId(), created.sessionId());
    assertNotEquals(
        source.cut(), harness.getThreadHistory(created.threadId()).thread().headEntryId());
    assertEquals(source.contents(), messageInHistory(created.threadId()).contents());
    assertEquals(
        List.of(source.created().sessionId(), created.sessionId()), fileHolders(source.blob()));
    assertEquals(2, blobCount(source.blob()));
    assertIdle(created.threadId());
    assertEquals(reserved, target(key, "ACCEPTED"));
    assertEquals(created, forks.create(actor, destination, key, request));
    assertEquals(2, blobCount(source.blob()));
    tx.executeWithoutResult(
        status -> context.getBean(ChatSpaceCreations.class).markDeleted(created.threadId()));
    assertEquals(reserved, target(key, "DELETED"));
    assertNotFound(() -> forks.create(actor, destination, key, request));
    assertEquals(
        Optional.of(source.blob()),
        context.getBean(StorageFileGrants.class).resolve(source.token()));
    verify(workspace).prepare(reserved);
    verify(workspace).inspect(reserved);
  }

  @Test
  void executionSessionCannotReplayWhenHandleExpiresAfterPreflight() {
    var execution = activeExecution();
    var service = context.getBean(ChatSpaceDelegationService.class);
    var key = UUID.randomUUID();
    var request =
        new ChatSpaceDelegationService.SessionCreate(
            key, agent, environment, "Created", null, WorkspaceMode.MANAGED, null, null);
    var created = service.sessionCreate(execution, request, () -> true);
    var stillActive = new AtomicBoolean(true);
    assertReason(
        "SOURCE_EXECUTION_ENDED",
        () -> service.sessionCreate(execution, request, () -> stillActive.getAndSet(false)));
    assertEquals(created, service.sessionCreate(execution, request, () -> true));
    verify(workspace).prepare(target(key, "ACCEPTED"));
  }

  @Test
  void executionForkRechecksHandleForCommitAndReplayAndNeverReusesLostLease() {
    var source = sourceWithFile(WorkspaceMode.EXISTING);
    var execution = activeExecution();
    var service = context.getBean(ChatSpaceDelegationService.class);
    UUID accepted = UUID.randomUUID();
    var first = service.sessionFork(execution, executionFork(source, accepted), () -> true);
    assertEquals(
        first, service.sessionFork(execution, executionFork(source, accepted), () -> true));
    assertReason(
        "SOURCE_EXECUTION_ENDED",
        () -> service.sessionFork(execution, executionFork(source, accepted), () -> false));

    UUID expired = UUID.randomUUID();
    doAnswer(
            call -> {
              assertOutsideTransaction();
              expire(expired);
              throw EnvironmentHostQueries.unavailable("Lost reply after the lease expired");
            })
        .when(workspace)
        .prepare(any());
    assertReason(
        "CREATION_LEASE_LOST",
        () -> service.sessionFork(execution, executionFork(source, expired), () -> true));
    assertNoPlacement(target(expired, "PREPARING"));
    assertReason(
        "CREATION_IN_PROGRESS",
        () -> service.sessionFork(execution, executionFork(source, expired), () -> true));

    BooleanSupplier authorized =
        () ->
            jdbc.sql("select 'COLLABORATE'=any(cli_permissions) from agent where id=:agent")
                .param("agent", agent)
                .query(Boolean.class)
                .single();
    UUID revoked = UUID.randomUUID();
    doAnswer(
            call -> {
              assertOutsideTransaction();
              jdbc.sql("update agent set cli_permissions = '{READ}' where id = :agent")
                  .param("agent", agent)
                  .update();
              return checkout(call.getArgument(0), COMMIT);
            })
        .when(workspace)
        .prepare(any());
    assertReason(
        "SOURCE_EXECUTION_ENDED",
        () -> service.sessionFork(execution, executionFork(source, revoked), authorized));
    assertNoPlacement(target(revoked, "PREPARING"));
    assertReason(
        "SOURCE_EXECUTION_ENDED",
        () -> service.sessionFork(execution, executionFork(source, accepted), authorized));
    verify(workspace).prepare(target(accepted, "ACCEPTED"));
    verify(workspace).prepare(target(expired, "PREPARING"));
    verify(workspace).prepare(target(revoked, "PREPARING"));
    verify(workspace).inspect(target(expired, "PREPARING"));
    verify(workspace).inspect(any());
  }

  private Execution activeExecution() {
    jdbc.sql("update agent set cli_permissions = '{READ,COLLABORATE}' where id = :agent")
        .param("agent", agent)
        .update();
    var created =
        sessions.create(actor, space, UUID.randomUUID(), empty(WorkspaceMode.EXISTING, "Executor"));
    Long control =
        harnessStore()
            .transaction(
                t -> {
                  var thread = t.threads().lock(created.threadId()).orElseThrow();
                  var identity =
                      new TurnIdentity(
                          t.nextId(),
                          actor,
                          space,
                          new TurnIdentity.AgentRef(agent, actor, "builtin"),
                          new TurnIdentity.Placement(environment, actor, CWD),
                          List.of());
                  var entry =
                      new Entry(
                          t.nextId(),
                          created.sessionId(),
                          thread.headEntryId(),
                          TurnStartPayload.execution(
                              TurnStartReason.INPUT,
                              new BranchSettings(agent, null),
                              thread.id(),
                              identity),
                          t.now());
                  t.entries().insert(entry);
                  t.threads().update(thread.advanceHead(entry.id(), t.now()));
                  return identity.controlId();
                });
    return new Execution(
        control,
        actor,
        created.sessionId(),
        created.sessionId(),
        created.threadId(),
        space,
        environment,
        CWD,
        agent);
  }

  private ChatSpaceDelegationService.SessionFork executionFork(Source source, UUID key) {
    return new ChatSpaceDelegationService.SessionFork(
        key,
        source.created().threadId(),
        source.cut(),
        environment,
        "Forked",
        null,
        WorkspaceMode.MANAGED,
        null);
  }

  @Test
  void existingForkRejectedAtAdmissionBecomesAbortedWithoutAnotherProbe() {
    var source = sourceWithFile(WorkspaceMode.EXISTING);
    var key = UUID.randomUUID();
    var request = fork(source, WorkspaceMode.EXISTING);
    doThrow(EnvironmentHostQueries.stale("Host replaced after the directory probe"))
        .when(queries)
        .requireCurrent(host);
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_STALE,
        () -> forks.create(actor, space, key, request));
    assertNoPlacement(target(key, "ABORTED"));
    assertReason("CREATION_ABORTED", () -> forks.create(actor, space, key, request));
    verify(queries).directory(host, CWD, DirectoryUse.FORK);
    verifyNoInteractions(workspace);
  }

  @Test
  void branchReconcilesOnlyTheSelectedCommitAndReplaysOriginalCommandAndFile() {
    var source = sourceWithFile(WorkspaceMode.MANAGED);
    jdbc.sql(
            "insert into workspace_checkpoint (session_id, thread_id, turn_end_entry_id, commit_id) values (?, ?, ?, ?)")
        .params(source.created().sessionId(), source.created().threadId(), source.cut(), COMMIT)
        .update();
    var contents =
        List.<HarnessUserMessageContentDTO>of(
            new ResourceDTO(source.token().toString(), "file.txt", null, null));
    var request =
        new ChatSpaceBranchCreateDTO("Branch", null, source.cut(), agent, contents, false);
    var wrongKey = UUID.randomUUID();
    var key = UUID.randomUUID();
    var completed = new AtomicReference<Target>();
    when(workspace.fork(any(), any()))
        .thenAnswer(
            call -> {
              assertOutsideTransaction();
              assertEquals(COMMIT, call.getArgument(1));
              completed.set(call.getArgument(0));
              throw EnvironmentHostQueries.unavailable("Lost host reply after fork");
            });
    when(workspace.inspect(any()))
        .thenAnswer(
            call -> {
              assertOutsideTransaction();
              var expected = completed.get();
              assertEquals(expected, call.getArgument(0));
              String commit =
                  expected.equals(target(wrongKey, "PREPARING")) ? "b".repeat(40) : COMMIT;
              return healthy(expected, commit);
            });
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> sessions.branch(actor, space, source.created().threadId(), wrongKey, request));
    var unresolved = target(wrongKey, "PREPARING");
    expire(wrongKey);
    try (var peer = newNode()) {
      assertReason(
          "CREATION_IN_PROGRESS",
          () ->
              peer.getBean(ChatSpaceSessionCreation.class)
                  .branch(actor, space, source.created().threadId(), wrongKey, request));
    }
    verify(workspace, times(2)).inspect(unresolved);
    assertTrue(harness.findThreadState(unresolved.threadId()).isEmpty());
    var receipt = sessions.branch(actor, space, source.created().threadId(), key, request);
    var reserved = target(key, "ACCEPTED");
    assertEquals(source.created().sessionId(), receipt.sessionId());
    assertEquals(reserved.threadId(), receipt.threadId());
    assertEquals(receipt, sessions.branch(actor, space, source.created().threadId(), key, request));
    var queued = harness.getThreadSnapshot(receipt.threadId()).queuedCommands();
    assertEquals(1, queued.size());
    var command = assertInstanceOf(UserMessageCommandPayload.class, queued.getFirst().payload());
    assertEquals(
        List.of(ResourceMessageContent.media(source.token(), "file.txt")),
        command.message().contents());
    assertEquals(source.contents(), messageInHistory(receipt.threadId()).contents());
    assertEquals(List.of(source.created().sessionId()), fileHolders(source.blob()));
    assertEquals(1, blobCount(source.blob()));
    harness.stopRoot(receipt.threadId());
    assertEquals(receipt, sessions.branch(actor, space, source.created().threadId(), key, request));
    assertTrue(harness.getThreadSnapshot(receipt.threadId()).queuedCommands().isEmpty());
    verify(workspace).fork(unresolved, COMMIT);
    verify(workspace).fork(reserved, COMMIT);
    verify(workspace, never()).snapshot(any(), any());
  }

  @Test
  void forkRecoveryRechecksRevocationAfterInspectAndCanReconcileAfterRestoration() {
    var source = sourceWithFile(WorkspaceMode.EXISTING);
    Long destination = context.getBean(ChatSpaceService.class).create(actor, "Destination").id();
    var key = UUID.randomUUID();
    var request = fork(source, WorkspaceMode.MANAGED);
    doThrow(EnvironmentHostQueries.unavailable("Lost reply")).when(workspace).prepare(any());
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> forks.create(actor, destination, key, request));
    var reserved = target(key, "PREPARING");
    expire(key);
    doAnswer(
            call -> {
              assertOutsideTransaction();
              jdbc.sql("update user_account set disabled_at=clock_timestamp() where id=?")
                  .param(actor)
                  .update();
              return healthy(reserved, COMMIT);
            })
        .when(workspace)
        .inspect(reserved);
    try (var peer = newNode()) {
      var recovery = peer.getBean(ChatSpaceForks.class);
      assertNotFound(() -> recovery.create(actor, destination, key, request));
      assertNoPlacement(target(key, "PREPARING"));
      jdbc.sql("update user_account set disabled_at=null where id=?").param(actor).update();
      expire(key);
      doReturn(healthy(reserved, COMMIT)).when(workspace).inspect(reserved);
      var created = recovery.create(actor, destination, key, request);
      assertEquals(new ChatSpaceForks.Created(reserved.sessionId(), reserved.threadId()), created);
      assertEquals(created, forks.create(actor, destination, key, request));
      assertEquals(
          List.of(source.created().sessionId(), created.sessionId()), fileHolders(source.blob()));
    }
    verify(workspace).prepare(reserved);
    verify(workspace, times(3)).inspect(reserved);
  }

  @Test
  void lostSnapshotReplyWithoutCheckoutIntentCannotBeTakenOver() {
    var source = sourceWithFile(WorkspaceMode.MANAGED);
    var key = UUID.randomUUID();
    var request =
        new ChatSpaceBranchCreateDTO(
            "Current files",
            null,
            source.cut(),
            agent,
            List.of(new ResourceDTO(source.token().toString(), "file.txt", null, null)),
            true);
    doThrow(EnvironmentHostQueries.unavailable("Lost snapshot reply"))
        .when(workspace)
        .snapshot(any(), any());
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> sessions.branch(actor, space, source.created().threadId(), key, request));
    var reserved = target(key, "PREPARING");
    assertTrue(
        jdbc.sql("select checkout_environment_id is null from space_creation where thread_id=?")
            .param(reserved.threadId())
            .query(Boolean.class)
            .single());
    expire(key);
    assertReason(
        "CREATION_IN_PROGRESS",
        () -> sessions.branch(actor, space, source.created().threadId(), key, request));
    assertEquals(reserved, target(key, "PREPARING"));
    assertTrue(harness.findThreadState(reserved.threadId()).isEmpty());
    verify(workspace).snapshot(any(), any());
    verify(workspace, never()).fork(any(), any());
    verify(workspace, never()).inspect(reserved);
  }

  @Test
  void currentFilesFallbackRecoveryDoesNotRevisitVersionSelectionOrSnapshot() {
    var source = sourceWithFile(WorkspaceMode.MANAGED);
    var key = UUID.randomUUID();
    var request =
        new ChatSpaceBranchCreateDTO(
            "Current files",
            null,
            source.cut(),
            agent,
            List.of(new ResourceDTO(source.token().toString(), "file.txt", null, null)),
            true);
    var sourceTarget = new Target(host, source.created().sessionId(), source.created().threadId());
    when(workspace.snapshot(any(), any())).thenReturn(COMMIT);
    doThrow(EnvironmentHostQueries.unavailable("Lost reply")).when(workspace).fork(any(), any());
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> sessions.branch(actor, space, source.created().threadId(), key, request));
    var reserved = target(key, "PREPARING");
    assertTrue(harness.findThreadState(reserved.threadId()).isEmpty());
    // A historical checkpoint becomes available later; recovery still uses the chosen snapshot.
    jdbc.sql(
            """
        insert into workspace_checkpoint (session_id, thread_id, turn_end_entry_id, commit_id)
        values (?, ?, ?, ?)
        """)
        .params(
            source.created().sessionId(), source.created().threadId(), source.cut(), "b".repeat(40))
        .update();
    expire(key);
    when(workspace.inspect(reserved)).thenReturn(healthy(reserved, COMMIT));
    try (var peer = newNode()) {
      var recovery = peer.getBean(ChatSpaceSessionCreation.class);
      var receipt = recovery.branch(actor, space, source.created().threadId(), key, request);
      assertEquals(reserved.threadId(), receipt.threadId());
      assertEquals(
          receipt, sessions.branch(actor, space, source.created().threadId(), key, request));
      assertEquals(1, harness.getThreadSnapshot(receipt.threadId()).queuedCommands().size());
    }
    verify(workspace).snapshot(eq(sourceTarget), any());
    verify(workspace).fork(reserved, COMMIT);
    verify(workspace, times(2)).inspect(reserved);
  }

  @Test
  void historicalBranchCannotPublishIfSourceHeadMovesDuringInspect() {
    var source = sourceWithFile(WorkspaceMode.MANAGED);
    Long thread = source.created().threadId();
    Long session = source.created().sessionId();
    jdbc.sql(
            """
        insert into workspace_checkpoint (session_id, thread_id, turn_end_entry_id, commit_id)
        values (?, ?, ?, ?)
        """)
        .params(session, thread, source.cut(), COMMIT)
        .update();
    var key = UUID.randomUUID();
    var request =
        new ChatSpaceBranchCreateDTO(
            "Historical",
            null,
            source.cut(),
            agent,
            List.of(new ResourceDTO(source.token().toString(), "file.txt", null, null)),
            false);
    doThrow(EnvironmentHostQueries.unavailable("Lost reply")).when(workspace).fork(any(), any());
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> sessions.branch(actor, space, thread, key, request));
    var reserved = target(key, "PREPARING");
    expire(key);
    doAnswer(
            call -> {
              assertOutsideTransaction();
              harnessStore()
                  .transaction(
                      t -> {
                        var locked = t.threads().lock(thread).orElseThrow();
                        Long head = t.nextId();
                        t.entries()
                            .insert(
                                new Entry(
                                    head,
                                    session,
                                    source.cut(),
                                    new TurnStartPayload(
                                        TurnStartReason.INPUT,
                                        new BranchSettings(agent, null),
                                        thread),
                                    t.now()));
                        t.threads().update(locked.advanceHead(head, t.now()));
                        return null;
                      });
              return healthy(reserved, COMMIT);
            })
        .when(workspace)
        .inspect(reserved);
    try (var peer = newNode()) {
      assertReason(
          "TURN_HEAD_CHANGED",
          () ->
              peer.getBean(ChatSpaceSessionCreation.class)
                  .branch(actor, space, thread, key, request));
    }
    assertTrue(harness.findThreadState(target(key, "PREPARING").threadId()).isEmpty());
    verify(workspace).fork(reserved, COMMIT);
    verify(workspace, times(2)).inspect(reserved);
    verify(workspace, never()).snapshot(any(), any());
  }

  @Test
  void revisedScheduleCannotReuseTheOriginalManagedOccurrence() {
    var target =
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            space,
            null,
            null,
            environment,
            null,
            WorkspaceMode.MANAGED);
    var draft =
        new ChatSpaceScheduleDraftDTO(
            "Managed",
            "input",
            true,
            new ScheduleTriggerDTO(
                ScheduleTriggerType.ONCE, null, "2099-01-01", "12:00", null, null, null, null),
            "UTC",
            agent,
            target);
    var schedules = context.getBean(ChatSpaceSchedules.class);
    var schedule = schedules.create(actor, UUID.randomUUID(), draft);
    UUID request = UUID.randomUUID();
    UUID key =
        UUID.nameUUIDFromBytes(
            (schedule.id() + ":manual:" + actor + ":" + request).getBytes(StandardCharsets.UTF_8));
    var dispatcher = context.getBean(ChatSpaceScheduleDispatcher.class);
    doThrow(EnvironmentHostQueries.unavailable("Lost reply")).when(workspace).prepare(any());
    assertReason(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        () -> dispatcher.run(actor, schedule.id(), request));
    var reserved = target(key, "PREPARING");
    expire(key);
    jdbc.sql("update schedule set updated_at=current_timestamp,version=version+1 where id=?")
        .param(schedule.id())
        .update();
    try (var peer = newNode()) {
      assertReason(
          "IDEMPOTENCY_KEY_REUSED",
          () -> peer.getBean(ChatSpaceScheduleDispatcher.class).run(actor, schedule.id(), request));
    }
    assertNoPlacement(target(key, "PREPARING"));
    assertTrue(schedules.runs(actor, schedule.id(), null).items().isEmpty());
    verify(workspace).prepare(reserved);
    verify(workspace).inspect(reserved);
  }

  @Test
  void scheduledBranchPeerRecoversOnlyTheClaimedOccurrenceWithoutAnotherSnapshot() {
    var source = sourceWithFile(WorkspaceMode.MANAGED);
    var scheduledAt =
        jdbc.sql("select clock_timestamp()")
            .query(OffsetDateTime.class)
            .single()
            .toInstant()
            .truncatedTo(ChronoUnit.MINUTES)
            .minusSeconds(60);
    var draft =
        new ChatSpaceScheduleDraftDTO(
            "Scheduled branch",
            "input",
            true,
            new ScheduleTriggerDTO(
                ScheduleTriggerType.REPEAT,
                ScheduleTriggerFrequency.DAILY,
                null,
                scheduledAt.atOffset(ZoneOffset.UTC).toLocalTime().toString(),
                null,
                null,
                null,
                null),
            "UTC",
            agent,
            new ChatSpaceScheduleTargetDTO(
                ScheduleTargetType.BRANCH,
                null,
                source.created().threadId(),
                null,
                null,
                null,
                null));
    var schedules = context.getBean(ChatSpaceSchedules.class);
    var schedule = schedules.create(actor, UUID.randomUUID(), draft);
    String occurrence = "auto:" + scheduledAt;
    UUID key =
        UUID.nameUUIDFromBytes((schedule.id() + ":" + occurrence).getBytes(StandardCharsets.UTF_8));
    jdbc.sql("update durable_work set available_at=? where target_id=?")
        .params(scheduledAt.atOffset(ZoneOffset.UTC), schedule.id())
        .update();
    var dispatcher = context.getBean(ChatSpaceScheduleDispatcher.class);
    when(workspace.snapshot(any(), any())).thenReturn(COMMIT);
    doThrow(EnvironmentHostQueries.unavailable("Lost reply")).when(workspace).fork(any(), any());
    var original = dispatcher.claim().orElseThrow();
    dispatcher.dispatch(original);
    var reserved = target(key, "PREPARING");
    assertTrue(schedules.runs(actor, schedule.id(), null).items().isEmpty());
    assertTrue(harness.findThreadState(reserved.threadId()).isEmpty());
    expire(key);
    jdbc.sql(
            "update durable_work set lease_until=clock_timestamp()-interval '1 second' where target_id=?")
        .param(schedule.id())
        .update();
    when(workspace.inspect(reserved)).thenReturn(healthy(reserved, COMMIT));
    try (var peer = newNode()) {
      var recovery = peer.getBean(ChatSpaceScheduleDispatcher.class);
      recovery.dispatch(recovery.claim().orElseThrow());
      dispatcher.dispatch(original);
    }
    var runs = schedules.runs(actor, schedule.id(), null).items();
    assertEquals(1, runs.size());
    assertEquals(ScheduleRunOutcome.SUBMITTED, runs.getFirst().result());
    assertEquals(reserved.threadId(), runs.getFirst().outputThreadId());
    assertEquals(1, harness.getThreadSnapshot(reserved.threadId()).queuedCommands().size());
    verify(workspace).snapshot(any(), any());
    verify(workspace).fork(reserved, COMMIT);
    verify(workspace, times(2)).inspect(reserved);
  }

  private record Source(
      ChatSpaceSessionCreatedDTO created,
      Long cut,
      Long blob,
      UUID token,
      List<AgentMessageContent> contents) {}

  private Source sourceWithFile(WorkspaceMode mode) {
    var created = sessions.create(actor, space, UUID.randomUUID(), empty(mode, "Source"));
    Long blob = nextId();
    var grants = context.getBean(StorageFileGrants.class);
    UUID token =
        tx.execute(
            status -> {
              jdbc.sql(
                      "insert into storage_blob (id, sha256, size_bytes, media_type, ref_count) values (?, ?, 4, 'text/plain', 1)")
                  .params(blob, "%064x".formatted(blob))
                  .update();
              context
                  .getBean(SessionBlobRefRepository.class)
                  .insertIfAbsent(created.sessionId(), blob);
              return grants.issue(blob);
            });
    var contents =
        List.<AgentMessageContent>of(
            ResourceMessageContent.media(token, "file.txt"),
            new TextMessageContent("Read " + ResourceRef.sessionResourceUri(token)));
    Long cut =
        harnessStore()
            .transaction(
                t -> {
                  var thread = t.threads().lock(created.threadId()).orElseThrow();
                  Long start = t.nextId();
                  Long message = t.nextId();
                  Long end = t.nextId();
                  var now = t.now();
                  var settings = new BranchSettings(agent, null);
                  t.entries()
                      .insert(
                          new Entry(
                              start,
                              created.sessionId(),
                              thread.headEntryId(),
                              new TurnStartPayload(
                                  TurnStartReason.INPUT, settings, created.threadId()),
                              now));
                  t.entries()
                      .insert(
                          new Entry(
                              message,
                              created.sessionId(),
                              start,
                              new MessagePayload(
                                  new AgentMessage(AgentMessageRole.USER, contents), null, null),
                              now));
                  t.entries()
                      .insert(
                          new Entry(
                              end,
                              created.sessionId(),
                              message,
                              new TurnEndPayload(
                                  start, TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED),
                              now));
                  t.threads().update(thread.advanceHead(end, now));
                  return end;
                });
    return new Source(created, cut, blob, token, contents);
  }

  private HarnessStore harnessStore() {
    return context.getBean(HarnessStore.class);
  }

  private Long seedAccountAndAssets() {
    jdbc.sql(
            "insert into user_account (id, username, password_hash, role) values (?, ?, 'test-fixture', 'USER')")
        .params(actor, "replay-" + actor)
        .update();
    jdbc.sql("insert into environment (id, owner_user_id, name, config) values (?, ?, 'dev', '{}')")
        .params(environment, actor)
        .update();
    Long provider = nextId();
    Long model = nextId();
    jdbc.sql(
            "insert into provider (id, owner_user_id, name, kind) values (?, ?, 'Fixture', 'openai')")
        .params(provider, actor)
        .update();
    jdbc.sql(
            """
        insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)
        values (?, ?, 'Fixture', 'MODEL', ?, 'fixture',
          '{"limit":{"context":128000,"output":8192},"abilities":{"tools":true},"defaultVariant":"default","variants":[{"id":"default"}]}')
        """)
        .params(model, actor, provider)
        .update();
    jdbc.sql(
            "insert into agent (id, owner_user_id, name, driver, default_model_id) values (?, ?, 'Agent', 'builtin', ?)")
        .params(agent, actor, model)
        .update();
    return model;
  }

  private ChatSpaceSessionCreateDTO empty(WorkspaceMode mode, String title) {
    return new ChatSpaceSessionCreateDTO(title, null, environment, cwd(mode), mode, agent, null);
  }

  private ChatSpaceForks.Request fork(Source source, WorkspaceMode mode) {
    return new ChatSpaceForks.Request(
        source.created().sessionId(),
        source.created().threadId(),
        source.cut(),
        "Forked",
        environment,
        cwd(mode),
        mode,
        null);
  }

  private static String cwd(WorkspaceMode mode) {
    return mode == WorkspaceMode.EXISTING ? CWD : null;
  }

  private Target target(UUID key, String expectedState) {
    return jdbc.sql(
            """
        select state, session_id, thread_id, owner_token is not null and lease_until is not null as owned,
          checkout_environment_id is not null as checkout_recorded
        from space_creation where actor_user_id=? and request_key=?
        """)
        .params(actor, key)
        .query(
            (rs, row) -> {
              assertEquals(expectedState, rs.getString("state"));
              assertEquals("PREPARING".equals(expectedState), rs.getBoolean("owned"));
              if (!"PREPARING".equals(expectedState)) {
                assertFalse(rs.getBoolean("checkout_recorded"));
              }
              return new Target(host, rs.getLong("session_id"), rs.getLong("thread_id"));
            })
        .single();
  }

  private void expire(UUID key) {
    assertEquals(
        1,
        jdbc.sql(
                "update space_creation set lease_until=clock_timestamp()-interval '1 second' where request_key=?")
            .param(key)
            .update());
  }

  private static String directory(Target target) {
    return "/managed/" + target.sessionId() + "/" + target.threadId();
  }

  private static Checkout checkout(Target target, String commit) {
    return new Checkout(directory(target), commit);
  }

  private static Status healthy(Target target, String commit) {
    return new Status(directory(target), commit, null);
  }

  private AgentMessage messageInHistory(Long thread) {
    return harness.getThreadHistory(thread).path().entries().stream()
        .map(Entry::payload)
        .filter(MessagePayload.class::isInstance)
        .map(MessagePayload.class::cast)
        .findFirst()
        .orElseThrow()
        .message();
  }

  private int countRows(String sql, Long id) {
    return jdbc.sql(sql).param(id).query(Integer.class).single();
  }

  private void assertNoPlacement(Target target) {
    assertTrue(harness.findThreadState(target.threadId()).isEmpty());
    assertEquals(
        0, countRows("select count(*) from harness_session where id=?", target.sessionId()));
    assertEquals(
        0, countRows("select count(*) from space_session where session_id=?", target.sessionId()));
    assertEquals(
        0,
        countRows(
            "select count(*) from space_thread_workspace where thread_id=?", target.threadId()));
  }

  private void assertIdle(Long threadId) {
    assertEquals(
        0, countRows("select count(*) from harness_thread_command where thread_id=?", threadId));
    assertEquals(
        0,
        countRows(
            "select count(*) from harness_control_authorization where thread_id=?", threadId));
    assertEquals(
        0,
        countRows(
            "select count(*) from durable_work where target_kind='THREAD' and target_id=?",
            threadId));
  }

  private int blobCount(Long blob) {
    return jdbc.sql("select ref_count from storage_blob where id=?")
        .param(blob)
        .query(Integer.class)
        .single();
  }

  private List<Long> fileHolders(Long blob) {
    return jdbc.sql("select session_id from session_blob_ref where blob_id=? order by session_id")
        .param(blob)
        .query(Long.class)
        .list();
  }

  private static void assertOutsideTransaction() {
    assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
  }

  private static void assertReason(String reason, Executable call) {
    assertEquals(reason, assertThrows(DomainException.class, call).reason());
  }

  private static void assertNotFound(Executable call) {
    assertEquals(DomainErrorCode.NOT_FOUND, assertThrows(DomainException.class, call).code());
  }

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement
  static class Transactions {}
}
