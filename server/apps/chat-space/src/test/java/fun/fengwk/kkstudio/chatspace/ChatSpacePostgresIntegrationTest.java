package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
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

import fun.fengwk.kkstudio.canvas.infra.function.CanvasAccessRevocationListener;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobReleaser;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasCommandDedupJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasDocumentJdbcStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasDocuments;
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
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AgentDelegationRemoved;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.events.PlatformAccountEnabledEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;
import fun.fengwk.kkstudio.platform.harness.store.HarnessAccountEligibility;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccessRevocationListener;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;
import fun.fengwk.kkstudio.platform.orchestration.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SpaceAccess.Source;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Focused integration coverage of ChatSpace authorization, locking, revocation, and directory
 * state.
 */
@Testcontainers
class ChatSpacePostgresIntegrationTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static DriverManagerDataSource dataSource;
  private AnnotationConfigApplicationContext context;
  private JdbcClient jdbc;
  private ChatSpaceService spaces;
  private ChatSpaceShares shares;
  private ChatSpaceDirectory directory;
  private SpaceAccess access;
  private ChatSpaceRevocations revocations;
  private ChatSpaceSessionCreation sessionCreation;
  private HarnessCommandAcceptanceOrchestrator acceptance;
  private EnvironmentHostQueries cwdQueries;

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
        BuiltinActiveRoots.class,
        LocalActiveRoots.class,
        HarnessAccountEligibility.class,
        HarnessRevocationQuery.class,
        HarnessAccessRevocationListener.class,
        HarnessTurnAuthorization.class,
        SessionDeletionOrchestrator.class,
        CanvasDocuments.class,
        CanvasAccessRevocationListener.class,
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
    JdbcTransactionManager transactionManager = new JdbcTransactionManager(dataSource);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
    context.registerBean(JdbcTransactionManager.class, () -> transactionManager);
    context.registerBean(
        TransactionTemplate.class, () -> new TransactionTemplate(transactionManager));
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.registerBean(SessionBlobRefManager.class, () -> mock(SessionBlobRefManager.class));
    cwdQueries = mock(EnvironmentHostQueries.class);
    context.registerBean(EnvironmentHostQueries.class, () -> cwdQueries);
    context.registerBean(SessionDirectoryProbe.class, () -> mock(SessionDirectoryProbe.class));
    context.registerBean(SessionInitialSettings.class, () -> mock(SessionInitialSettings.class));
    context.registerBean(TurnPreparation.class, () -> mock(TurnPreparation.class));
    acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    context.registerBean(HarnessCommandAcceptanceOrchestrator.class, () -> acceptance);
    context.registerBean(
        ModelImageCountLimitResolver.class, () -> mock(ModelImageCountLimitResolver.class));
    HarnessStore harnessStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactionManager, UUID::randomUUID, mock(NotificationBus.class));
    HarnessRuntime harnessRuntime =
        new HarnessRuntime(
            harnessStore,
            new DriverRegistry(
                new BuiltinAgentDriver((threadId, sessionId, path, preparation) -> null)),
            () -> new CompactionConfig(20_000));
    context.registerBean(HarnessRuntime.class, () -> harnessRuntime);
    context.registerBean(HarnessStore.class, () -> harnessStore);
    context.registerBean(
        CanvasFunctionRunTransactions.class, () -> mock(CanvasFunctionRunTransactions.class));
    context.registerBean(AgentService.class, () -> mock(AgentService.class));
    context.registerBean(EnvironmentService.class, () -> mock(EnvironmentService.class));
    context.registerBean(
        CanvasFunctionRunStateCodec.class, () -> mock(CanvasFunctionRunStateCodec.class));
    context.registerBean(DurableWorkStore.class, () -> mock(DurableWorkStore.class));
    context.registerBean(
        CanvasBlobReleaser.class, () -> new CanvasBlobReleaser(mock(StorageBlobManager.class)));
    context.refresh();
    jdbc = context.getBean(JdbcClient.class);
    spaces = context.getBean(ChatSpaceService.class);
    shares = context.getBean(ChatSpaceShares.class);
    directory = context.getBean(ChatSpaceDirectory.class);
    access = context.getBean(SpaceAccess.class);
    revocations = context.getBean(ChatSpaceRevocations.class);
    sessionCreation = context.getBean(ChatSpaceSessionCreation.class);
  }

  @AfterEach
  void closeContext() {
    context.close();
  }

  /** Required session fields and the branch-cut XOR reject malformed public requests. */
  @Test
  void sessionCreationRejectsInvalidTitlesRequiredFieldsAndBranchCuts() {
    UUID environment = UUID.randomUUID();
    UUID agent = UUID.randomUUID();
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "title",
        () ->
            sessionCreation.create(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(" ", null, environment, "/work", agent, null)));

    assertSessionRequired(
        new ChatSpaceSessionCreateDTO("Session", null, null, "/work", agent, null));
    assertSessionRequired(
        new ChatSpaceSessionCreateDTO("Session", null, environment, "/work", null, null));
    assertSessionRequired(
        new ChatSpaceSessionCreateDTO("Session", null, environment, null, agent, null));
    assertSessionRequired(
        new ChatSpaceSessionCreateDTO("Session", null, environment, " ", agent, null));

    assertBranchInvalid(
        new ChatSpaceBranchCreateDTO("Branch", UUID.randomUUID(), null, null, List.of()));
    assertBranchInvalid(new ChatSpaceBranchCreateDTO("Branch", null, null, agent, List.of()));
    assertBranchInvalid(
        new ChatSpaceBranchCreateDTO(
            "Branch", UUID.randomUUID(), UUID.randomUUID(), agent, List.of()));
  }

  /** Membership does not authorize use of unshared Environment or Agent assets. */
  @Test
  void sessionCreationRejectsEnvironmentAndAgentThatAreNotAvailableToMember() {
    UUID actor = user("session-assets-actor", false);
    UUID outsider = user("session-assets-outsider", false);
    UUID space = spaces.create(actor, "Session assets").id();
    UUID outsiderEnvironment = environment(outsider, "session-assets-env");
    UUID outsiderAgent = agent(outsider, "session-assets-agent");
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "session-assets",
        () ->
            sessionCreation.create(
                actor,
                space,
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Session", null, outsiderEnvironment, "/work", outsiderAgent, null)));

    UUID usableEnvironment = environment(actor, "session-assets-owned-env");
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "session-assets",
        () ->
            sessionCreation.create(
                actor,
                space,
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Session", null, usableEnvironment, "/work", outsiderAgent, null)));
  }

  /**
   * A no-opening public create commits once, replays without a probe, and rejects foreign groups.
   */
  @Test
  void sessionCreationCreatesInGroupReplaysAndRejectsForeignGroup() {
    UUID actor = user("session-create-owner", false);
    UUID foreignOwner = user("session-create-foreign", false);
    UUID space = spaces.create(actor, "Session creation").id();
    UUID foreignSpace = spaces.create(foreignOwner, "Foreign space").id();
    UUID environment = environment(actor, "session-create-env");
    UUID agent = agent(actor, "session-create-agent");
    var group =
        directory.createGroup(actor, space, new ChatSpaceDirectory.CreateGroup(null, "Local", 0));
    var foreignGroup =
        directory.createGroup(
            foreignOwner, foreignSpace, new ChatSpaceDirectory.CreateGroup(null, "Foreign", 0));

    var initialSettings = context.getBean(SessionInitialSettings.class);
    var branchSettings =
        new BranchSettings(
            "session-create-agent",
            new ExecutionSelection("builtin", "{\"modelName\":\"test-model\",\"variant\":null}"));
    when(initialSettings.resolve(any(), any(), isNull()))
        .thenAnswer(
            invocation ->
                new TurnIdentity.AgentSnapshot(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    "v1",
                    "builtin",
                    branchSettings,
                    "{}"));
    when(acceptance.createSession(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            invocation ->
                harness()
                    .createSession(
                        invocation.getArgument(0),
                        invocation.getArgument(1),
                        invocation.getArgument(2),
                        invocation.getArgument(3),
                        invocation.getArgument(4),
                        invocation.getArgument(5),
                        AcceptancePreflight.IDENTITY));

    long treeVersion = spaces.requireMember(actor, space).treeVersion();
    UUID key = UUID.randomUUID();
    var request =
        new ChatSpaceSessionCreateDTO(
            "Session", group.group().id(), environment, "/work", agent, null);
    mockCwdResponse(true, true);
    var created = sessionCreation.create(actor, space, key, request);
    assertEquals(treeVersion + 1, Long.parseLong(created.treeVersion()));
    assertTrue(hasSession(created.sessionId()));
    assertNull(created.initialCommandId());
    verify(cwdQueries).directory(any(), any(), eq(DirectoryUse.SESSION_CREATE));

    reset(cwdQueries);
    assertEquals(created, sessionCreation.create(actor, space, key, request));
    verifyNoInteractions(cwdQueries);
    assertEquals(
        "IDEMPOTENCY_KEY_REUSED",
        assertDomainFailure(
                DomainErrorCode.CONFLICT,
                null,
                () ->
                    sessionCreation.create(
                        actor,
                        space,
                        key,
                        new ChatSpaceSessionCreateDTO(
                            "Different", group.group().id(), environment, "/work", agent, null)))
            .reason());
    assertEquals(treeVersion + 1, spaces.requireMember(actor, space).treeVersion());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_item "
                    + "where chat_space_id=:space and harness_session_id is not null")
            .param("space", space)
            .query(Long.class)
            .single());
    assertEquals(
        group.group().id(),
        jdbc.sql("select group_id from chat_space_item where harness_session_id=:session")
            .param("session", created.sessionId())
            .query(UUID.class)
            .single());

    reset(cwdQueries);
    mockCwdResponse(true, true);
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "chat-space-group",
        () ->
            sessionCreation.create(
                actor,
                space,
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Foreign group",
                    foreignGroup.group().id(),
                    environment,
                    "/work",
                    agent,
                    null)));
    assertEquals(treeVersion + 1, spaces.requireMember(actor, space).treeVersion());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_item "
                    + "where chat_space_id=:space and harness_session_id is not null")
            .param("space", space)
            .query(Long.class)
            .single());
    verify(acceptance).createSession(any(), any(), any(), any(), any(), any(), any(), any());
  }

  /**
   * Host authorization, directory rejection, and sanitized probe failure remain domain behavior.
   */
  @Test
  void sessionCreationPreservesCwdProbeOutcomes() {
    mockCwdResponse(true, true);
    sessionCreation.requireCwd(UUID.randomUUID(), "/work");

    reset(cwdQueries);
    mockCwdResponse(false, false);
    assertEquals(
        "ENVIRONMENT_OFFLINE",
        assertDomainFailure(
                DomainErrorCode.CONFLICT,
                null,
                () -> sessionCreation.requireCwd(UUID.randomUUID(), "/work"))
            .reason());

    reset(cwdQueries);
    mockCwdResponse(true, false);
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "cwd",
        () -> sessionCreation.requireCwd(UUID.randomUUID(), "/missing"));

    reset(cwdQueries);
    mockCwdResponse(true, true);
    doThrow(DomainException.unavailable("HOST_CWD_PROBE_FAILED", "private host diagnostic"))
        .when(cwdQueries)
        .directory(any(), any(), eq(DirectoryUse.SESSION_CREATE));
    assertEquals(
        "CWD_PROBE_FAILED",
        assertDomainFailure(
                DomainErrorCode.CONFLICT,
                null,
                () -> sessionCreation.requireCwd(UUID.randomUUID(), "/work"))
            .reason());
  }

  private void assertSessionRequired(ChatSpaceSessionCreateDTO request) {
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "session",
        () ->
            sessionCreation.create(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), request));
  }

  private void assertBranchInvalid(ChatSpaceBranchCreateDTO request) {
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "branch",
        () ->
            sessionCreation.branch(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                request));
  }

  private void mockCwdResponse(boolean online, boolean directory) {
    when(cwdQueries.ready(any(EnvironmentId.class)))
        .thenAnswer(
            invocation -> {
              EnvironmentId environmentId = invocation.getArgument(0);
              if (!online) {
                return Optional.empty();
              }
              return Optional.of(
                  new HostStamp(
                      environmentId, UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")));
            });
    when(cwdQueries.directory(any(), any(), eq(DirectoryUse.SESSION_CREATE))).thenReturn(directory);
  }

  /** Competing workbench entries must both observe the same committed space and owner. */
  @Test
  void defaultWorkbenchCreationIsSingleAndHasOneOwnerUnderConcurrency() throws Exception {
    UUID actor = user("default-race", false);
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<List<ChatSpaceService.Space>> first =
          pool.submit(
              () -> {
                barrier.await();
                return spaces.openWorkbench(actor, "Default A");
              });
      Future<List<ChatSpaceService.Space>> second =
          pool.submit(
              () -> {
                barrier.await();
                return spaces.openWorkbench(actor, "Default B");
              });
      var a = first.get(20, TimeUnit.SECONDS);
      var b = second.get(20, TimeUnit.SECONDS);
      assertEquals(1, a.size());
      assertEquals(a.getFirst().id(), b.getFirst().id());
      assertEquals(actor, a.getFirst().defaultForUserId());
      assertEquals(
          "DEFAULT_SPACE",
          assertThrows(
                  DomainException.class,
                  () -> spaces.setArchived(actor, a.getFirst().id(), 0, true))
              .reason());
      assertEquals(
          "OWNER",
          jdbc.sql(
                  "select role from chat_space_member where chat_space_id=:space and user_id=:user")
              .param("space", a.getFirst().id())
              .param("user", actor)
              .query(String.class)
              .single());
    }
  }

  /** Each departure checks ownership after acquiring the same exclusive space lock. */
  @Test
  void simultaneousOwnerDeparturesCannotRemoveBothOwners() throws Exception {
    UUID firstOwner = user("owner-race-a", false);
    UUID secondOwner = user("owner-race-b", false);
    UUID space = spaces.create(firstOwner, "Owners").id();
    spaces.putMember(firstOwner, space, secondOwner, Role.OWNER);
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Boolean> first = pool.submit(() -> departAfter(barrier, firstOwner, space));
      Future<Boolean> second = pool.submit(() -> departAfter(barrier, secondOwner, space));
      assertTrue(first.get(20, TimeUnit.SECONDS) ^ second.get(20, TimeUnit.SECONDS));
    }
    assertEquals(
        1,
        jdbc.sql(
                "select count(*) from chat_space_member where chat_space_id=:space and role='OWNER'")
            .param("space", space)
            .query(Long.class)
            .single());
  }

  /** Studio role does not grant entry or owner powers in a ChatSpace. */
  @Test
  void studioAdminHasNoSpacePrivilegeAndDisabledActorIsDenied() {
    UUID owner = user("role-owner", false);
    UUID admin = user("role-admin", false, "ADMIN");
    UUID disabled = user("role-disabled", true);
    UUID space = spaces.create(owner, "Private").id();
    DomainException adminDenied =
        assertThrows(DomainException.class, () -> spaces.requireMember(admin, space));
    assertEquals("RESOURCE_NOT_FOUND", adminDenied.reason());
    spaces.putMember(owner, space, admin, Role.MEMBER);
    assertEquals(
        "CHAT_SPACE_OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> spaces.rename(admin, space, 0, "Not allowed"))
            .reason());
    assertEquals(
        "LAST_OWNER",
        assertThrows(
                DomainException.class, () -> spaces.putMember(owner, space, owner, Role.MEMBER))
            .reason());
    var archived = spaces.setArchived(owner, space, 0, true);
    assertNotNull(archived.archivedAt());
    var restored = spaces.setArchived(owner, space, archived.version(), false);
    assertNull(restored.archivedAt());
    assertEquals(2L, restored.version());
    DomainException disabledDenied =
        assertThrows(DomainException.class, () -> spaces.openWorkbench(disabled, "Denied"));
    assertEquals("RESOURCE_NOT_FOUND", disabledDenied.reason());
    assertEquals(
        0L,
        jdbc.sql("select count(*) from chat_space where default_for_user_id=:user")
            .param("user", disabled)
            .query(Long.class)
            .single());
  }

  /** Membership alone does not confer personal or shared-asset access. */
  @Test
  void assetsAreUsableOnlyByOwnerOrMemberThroughActiveShare() {
    UUID owner = user("asset-owner", false);
    UUID member = user("asset-member", false);
    UUID space = spaces.create(owner, "Assets").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    UUID env = environment(owner, "active");
    assertTrue(access.canUseEnv(owner, env, null));
    assertFalse(access.canUseEnv(member, env, space));
    shares.share(owner, space, AssetKind.ENVIRONMENT, env);
    assertTrue(access.canUseEnv(member, env, space));
    assertFalse(access.canUseEnv(member, env, null));
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(
                DomainException.class,
                () -> shares.share(member, space, AssetKind.ENVIRONMENT, env))
            .reason());
    jdbc.sql("update environment set deleted_at=current_timestamp where id=:id")
        .param("id", env)
        .update();
    assertFalse(access.canUseEnv(member, env, space));
    jdbc.sql("update environment set deleted_at=null where id=:id").param("id", env).update();
    jdbc.sql("update studio_user set disabled_at=current_timestamp where id=:id")
        .param("id", owner)
        .update();
    assertFalse(access.canUseEnv(member, env, space));
    assertFalse(access.canUseEnv(owner, env, space));
  }

  /** An unshare transaction must wait for in-flight use before it can revoke that use. */
  @Test
  void accessShareLockBlocksUnshareUntilAuthorizedUseTransactionEnds() throws Exception {
    UUID owner = user("lock-owner", false);
    UUID member = user("lock-member", false);
    UUID space = spaces.create(owner, "Locking").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    UUID env = environment(owner, "lock-env");
    shares.share(owner, space, AssetKind.ENVIRONMENT, env);
    var acquired = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var manager = context.getBean(PlatformTransactionManager.class);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<?> accessTx =
          pool.submit(
              () ->
                  new TransactionTemplate(manager)
                      .execute(
                          status -> {
                            var locked =
                                access.lockUse(
                                    member,
                                    space,
                                    List.of(new SpaceAccess.Asset(AssetKind.ENVIRONMENT, env)),
                                    false);
                            assertEquals(1, locked.size());
                            assertEquals(Source.SHARED, locked.getFirst().source());
                            acquired.countDown();
                            await(release);
                            return null;
                          }));
      assertTrue(acquired.await(10, TimeUnit.SECONDS));
      Future<?> revoke =
          pool.submit(() -> shares.unshare(owner, space, AssetKind.ENVIRONMENT, env));
      try (Connection observer =
          DriverManager.getConnection(
              POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
        assertTrue(
            awaitBlockedSpaceLock(observer),
            "unshare never waited on the active access transaction");
      } finally {
        release.countDown();
      }
      accessTx.get(10, TimeUnit.SECONDS);
      revoke.get(10, TimeUnit.SECONDS);
      assertFalse(
          jdbc.sql(
                  "select exists(select 1 from chat_space_environment where chat_space_id=:space and environment_id=:env)")
              .param("space", space)
              .param("env", env)
              .query(Boolean.class)
              .single());
    }
  }

  /**
   * A remaining member must lose an enabled schedule when its authorization came from the departing
   * member.
   */
  @Test
  void memberRemovalCascadesSharesAndSuspendsScheduleWorkButKeepsRunHistory() {
    UUID owner = user("revoke-owner", false);
    UUID departing = user("revoke-member", false);
    UUID space = spaces.create(owner, "Revocation").id();
    spaces.putMember(owner, space, departing, Role.MEMBER);
    UUID env = environment(departing, "revoke-env");
    UUID agent = agent(departing, "revoke-agent");
    shares.share(departing, space, AssetKind.ENVIRONMENT, env);
    shares.share(departing, space, AssetKind.AGENT, agent);
    UUID schedule = UUID.randomUUID();
    jdbc.sql(
            """
        insert into chat_space_schedule (id,chat_space_id,title,message,enabled,trigger,time_zone,owner_user_id,
          create_request_hash,target_type,agent_id,environment_id,cwd)
        values (:id,:space,'schedule','message',true,'{}'::jsonb,'UTC',:owner,:hash,'NEW_SESSION',:agent,:env,'/work')
        """)
        .param("id", schedule)
        .param("space", space)
        .param("owner", owner)
        .param("hash", "0".repeat(64))
        .param("agent", agent)
        .param("env", env)
        .update();
    UUID run = UUID.randomUUID();
    jdbc.sql(
            """
        insert into chat_space_schedule_run (id,schedule_id,actor_user_id,occurrence_key,scheduled_at,time_zone,result)
        values (:id,:schedule,:actor,'fixture',current_timestamp,'UTC','SKIPPED')
        """)
        .param("id", run)
        .param("schedule", schedule)
        .param("actor", owner)
        .update();
    jdbc.sql(
            "insert into durable_work(target_type,target_id,available_at,wake_version) values ('SCHEDULE',:id,current_timestamp,1)")
        .param("id", schedule)
        .update();

    spaces.removeMember(owner, space, departing);

    assertEquals(
        0L,
        jdbc.sql(
                "select count(*) from chat_space_environment where chat_space_id=:space and shared_by_user_id=:user")
            .param("space", space)
            .param("user", departing)
            .query(Long.class)
            .single());
    assertEquals(
        0L,
        jdbc.sql(
                "select count(*) from chat_space_agent where chat_space_id=:space and shared_by_user_id=:user")
            .param("space", space)
            .param("user", departing)
            .query(Long.class)
            .single());
    assertFalse(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", schedule)
            .query(Boolean.class)
            .single());
    assertEquals(
        0L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", schedule)
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_schedule_run where id=:id")
            .param("id", run)
            .query(Long.class)
            .single());
  }

  // Async post-commit revocations preserve schedule and sharing invariants after each event.
  @Test
  void archiveAndAccountDisableRevokeDependenciesInOneTransactionAndPreserveAccountShares()
      throws Exception {
    UUID assetOwner = user("revoke-owner", false);
    UUID actor = user("revoke-actor", false);
    UUID space = spaces.create(assetOwner, "Transactional revocation").id();
    spaces.putMember(assetOwner, space, actor, Role.MEMBER);
    UUID env = environment(assetOwner, "transactional-revoke-env");
    UUID actorEnvironment = environment(actor, "transactional-actor-env");
    UUID agent = agent(assetOwner, "transactional-revoke-agent");
    shares.share(assetOwner, space, AssetKind.ENVIRONMENT, env);
    shares.share(assetOwner, space, AssetKind.AGENT, agent);

    UUID archivedSchedule = UUID.randomUUID();
    UUID disabledSchedule = UUID.randomUUID();
    for (UUID schedule : List.of(archivedSchedule, disabledSchedule)) {
      jdbc.sql(
              """
          insert into chat_space_schedule (id,chat_space_id,title,message,enabled,trigger,time_zone,owner_user_id,
            create_request_hash,target_type,agent_id,environment_id,cwd)
          values (:id,:space,'schedule','message',true,'{"type":"REPEAT","frequency":"DAILY","localDate":null,"time":"09:00","weekday":null,"minute":null,"cron":null,"catchUpMinutes":10}'::jsonb,'UTC',:actor,:hash,'NEW_SESSION',:agent,:env,'/work')
          """)
          .param("id", schedule)
          .param("space", space)
          .param("actor", actor)
          .param("hash", UUID.randomUUID().toString().replace("-", "").repeat(2))
          .param("agent", agent)
          .param("env", schedule.equals(archivedSchedule) ? env : actorEnvironment)
          .update();
      jdbc.sql(
              "insert into durable_work(target_type,target_id,available_at,wake_version) values ('SCHEDULE',:id,current_timestamp,1)")
          .param("id", schedule)
          .update();
    }
    UUID run = UUID.randomUUID();
    jdbc.sql(
            "insert into chat_space_schedule_run (id,schedule_id,actor_user_id,occurrence_key,scheduled_at,time_zone,result)"
                + " values (:id,:schedule,:actor,'preserved',current_timestamp,'UTC','SKIPPED')")
        .param("id", run)
        .param("schedule", archivedSchedule)
        .param("actor", actor)
        .update();

    var transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    transactions.executeWithoutResult(
        status -> {
          jdbc.sql("update environment set deleted_at=current_timestamp where id=:id")
              .param("id", env)
              .update();
          context.publishEvent(
              new PlatformAccessRevokedEvent.AssetUnavailable(
                  AssetType.ENVIRONMENT, env, assetOwner));
        });
    awaitPostCommit();

    assertEquals(
        0L,
        jdbc.sql("select count(*) from chat_space_environment where environment_id=:id")
            .param("id", env)
            .query(Long.class)
            .single());
    assertFalse(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", archivedSchedule)
            .query(Boolean.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from durable_work where target_type='SCHEDULE' and target_id in (:ids)")
            .param("ids", List.of(archivedSchedule, disabledSchedule))
            .query(Long.class)
            .single());
    assertTrue(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", disabledSchedule)
            .query(Boolean.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_schedule_run where id=:id")
            .param("id", run)
            .query(Long.class)
            .single());

    // Account events refresh access without changing the alarm or shared Agent edge.
    transactions.executeWithoutResult(
        status -> {
          jdbc.sql("update studio_user set disabled_at=current_timestamp where id=:id")
              .param("id", assetOwner)
              .update();
          context.publishEvent(new PlatformAccessRevokedEvent.UserDisabled(assetOwner));
        });
    awaitPostCommit();
    assertTrue(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", disabledSchedule)
            .query(Boolean.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", disabledSchedule)
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql(
                "select count(*) from chat_space_agent where chat_space_id=:space and agent_id=:agent")
            .param("space", space)
            .param("agent", agent)
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_schedule_run where id=:id")
            .param("id", run)
            .query(Long.class)
            .single());

    transactions.executeWithoutResult(
        status -> {
          jdbc.sql(
                  "update studio_user set disabled_at=null, reenabled_at=statement_timestamp() where id=:id")
              .param("id", assetOwner)
              .update();
          context.publishEvent(new PlatformAccountEnabledEvent(assetOwner));
        });
    awaitPostCommit();
    assertTrue(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", disabledSchedule)
            .query(Boolean.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", disabledSchedule)
            .query(Long.class)
            .single());
    // Archived/deleted environment's schedule stays permanently disabled and un-armed.
    assertFalse(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", archivedSchedule)
            .query(Boolean.class)
            .single());
    assertEquals(
        0L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", archivedSchedule)
            .query(Long.class)
            .single());

    NotificationBus notifications = context.getBean(NotificationBus.class);
    reset(notifications);
    transactions.executeWithoutResult(
        status ->
            context.publishEvent(
                new AgentDelegationRemoved(assetOwner, agent, List.of(UUID.randomUUID()))));
    awaitPostCommit();
    verify(notifications).publish("chat_space_access", "agent-delegation:" + agent);
    verify(notifications).publish(ChatSpaceService.CHANGED_TOPIC, space.toString());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_agent where agent_id=:id")
            .param("id", agent)
            .query(Long.class)
            .single());

    transactions.executeWithoutResult(
        status -> {
          jdbc.sql("update agent set deleted_at=current_timestamp where id=:id")
              .param("id", agent)
              .update();
          context.publishEvent(
              new PlatformAccessRevokedEvent.AssetUnavailable(AssetType.AGENT, agent, assetOwner));
        });
    awaitPostCommit();
    assertEquals(
        0L,
        jdbc.sql("select count(*) from chat_space_agent where agent_id=:id")
            .param("id", agent)
            .query(Long.class)
            .single());
    assertFalse(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", disabledSchedule)
            .query(Boolean.class)
            .single());
  }

  // Account disable and re-enable events refresh ChatSpace state asynchronously after commit.
  @Test
  void archivedSpaceIsReadOnlyAndAccountEventsPreserveAlarm() throws Exception {
    UUID owner = user("archive-ro-owner", false);
    UUID space = spaces.create(owner, "Archive RO").id();
    UUID env = environment(owner, "archive-ro-env");
    UUID agent = agent(owner, "archive-ro-agent");
    UUID scheduleId = UUID.randomUUID();
    jdbc.sql(
            """
        insert into chat_space_schedule (id,chat_space_id,title,message,enabled,trigger,time_zone,owner_user_id,
          create_request_hash,target_type,agent_id,environment_id,cwd)
        values (:id,:space,'daily','ping',true,'{"type":"REPEAT","frequency":"DAILY","localDate":null,"time":"09:00","weekday":null,"minute":null,"cron":null,"catchUpMinutes":10}'::jsonb,'UTC',:owner,:hash,'NEW_SESSION',:agent,:env,'/work')
        """)
        .param("id", scheduleId)
        .param("space", space)
        .param("owner", owner)
        .param("hash", UUID.randomUUID().toString().replace("-", "").repeat(2))
        .param("agent", agent)
        .param("env", env)
        .update();
    jdbc.sql(
            "insert into durable_work(target_type,target_id,available_at,wake_version) values ('SCHEDULE',:id,current_timestamp,1)")
        .param("id", scheduleId)
        .update();

    var archived = spaces.setArchived(owner, space, 0, true);
    assertEquals(
        "SPACE_ARCHIVED",
        assertThrows(
                DomainException.class,
                () -> spaces.rename(owner, space, archived.version(), "Nope"))
            .reason());
    assertEquals(
        "SPACE_ARCHIVED",
        assertThrows(
                DomainException.class,
                () ->
                    directory.createGroup(
                        owner, space, new ChatSpaceDirectory.CreateGroup(null, "Folder", 0)))
            .reason());
    assertTrue(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", scheduleId)
            .query(Boolean.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", scheduleId)
            .query(Long.class)
            .single());

    // Disable and re-enable owner while space is still archived: the alarm remains unchanged.
    var transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    transactions.executeWithoutResult(
        status -> {
          jdbc.sql("update studio_user set disabled_at=current_timestamp where id=:id")
              .param("id", owner)
              .update();
          context.publishEvent(new PlatformAccessRevokedEvent.UserDisabled(owner));
        });
    awaitPostCommit();
    transactions.executeWithoutResult(
        status -> {
          jdbc.sql(
                  "update studio_user set disabled_at=null, reenabled_at=statement_timestamp() where id=:id")
              .param("id", owner)
              .update();
          context.publishEvent(new PlatformAccountEnabledEvent(owner));
        });
    awaitPostCommit();
    assertEquals(
        1L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", scheduleId)
            .query(Long.class)
            .single());

    // Unarchiving only restores writes.
    var restored = spaces.setArchived(owner, space, archived.version(), false);
    assertEquals(
        "Restored title",
        spaces.rename(owner, space, restored.version(), "Restored title").title());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", scheduleId)
            .query(Long.class)
            .single());
  }

  @Test
  void canvasPlacementsReplayAcrossTreeAdvanceAndDeleteAtomicallyWithCompactedOrder() {
    UUID owner = user("canvas-placement-owner", false);
    UUID space = spaces.create(owner, "Canvas placements").id();
    ChatSpaceCanvases canvases = context.getBean(ChatSpaceCanvases.class);
    UUID firstKey = UUID.randomUUID();
    var firstRequest = new ChatSpaceCanvases.CreateRequest(null, "First canvas", 0);

    var first = canvases.create(owner, space, firstKey, firstRequest);
    var second =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(null, "Second canvas", first.treeVersion()));

    assertEquals(first, canvases.create(owner, space, firstKey, firstRequest));
    DomainException reusedKey =
        assertThrows(
            DomainException.class,
            () ->
                canvases.create(
                    owner,
                    space,
                    firstKey,
                    new ChatSpaceCanvases.CreateRequest(null, "Different title", 0)));
    assertEquals("IDEMPOTENCY_KEY_REUSED", reusedKey.reason());

    var third =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(null, "Third canvas", second.treeVersion()));
    assertEquals(3, third.treeVersion());
    assertEquals(
        "First canvas",
        jdbc.sql("select title from canvas_document where id=:canvas")
            .param("canvas", first.canvasId())
            .query(String.class)
            .single());

    DomainException staleRevision =
        assertThrows(
            DomainException.class,
            () -> canvases.delete(owner, space, second.canvasId(), third.treeVersion(), 1));
    assertEquals("version_conflict", staleRevision.code().code());
    assertEquals(3, spaces.requireMember(owner, space).treeVersion());
    assertEquals(
        1,
        jdbc.sql(
                "select position from chat_space_item where chat_space_id=:space and canvas_id=:canvas")
            .param("space", space)
            .param("canvas", second.canvasId())
            .query(Integer.class)
            .single());
    assertEquals(
        1,
        jdbc.sql("select count(*) from canvas_document where id=:canvas")
            .param("canvas", second.canvasId())
            .query(Long.class)
            .single());

    assertEquals(4, canvases.delete(owner, space, second.canvasId(), third.treeVersion(), 0));
    assertEquals(
        List.of(first.canvasId(), third.canvasId()),
        jdbc.sql(
                "select canvas_id from chat_space_item where chat_space_id=:space order by position")
            .param("space", space)
            .query(UUID.class)
            .list());
    assertEquals(
        List.of(0, 1),
        jdbc.sql(
                "select position from chat_space_item where chat_space_id=:space order by position")
            .param("space", space)
            .query(Integer.class)
            .list());
    assertEquals(
        0,
        jdbc.sql("select count(*) from canvas_document where id=:canvas")
            .param("canvas", second.canvasId())
            .query(Long.class)
            .single());
  }

  /** Session metadata CAS and rejected deep deletion must leave the placement intact. */
  @Test
  void sessionMutationsUseTreeCasAndRejectUnsettledExecution() {
    UUID actor = user("session-owner", false);
    UUID space = spaces.create(actor, "Sessions").id();
    UUID environment = environment(actor, "session-environment");
    UUID agent = agent(actor, "session-agent");
    UUID session = UUID.randomUUID();
    UUID head = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    var settings =
        new BranchSettings(
            "session-agent",
            new ExecutionSelection("builtin", "{\"modelName\":\"test-model\",\"variant\":null}"));
    seedHarnessRoot(session, head, thread, settings);
    jdbc.sql(
            """
        insert into chat_space_item (chat_space_id, position, harness_session_id, environment_id, cwd, created_by_user_id)
        values (:space, 0, :session, :environment, '/pinned', :actor)
        """)
        .param("space", space)
        .param("session", session)
        .param("environment", environment)
        .param("actor", actor)
        .update();
    var sessions = context.getBean(ChatSpaceSessions.class);
    assertEquals(1, sessions.rename(actor, space, session, "Renamed", 0));
    assertEquals("Renamed", harness().getSession(session).name());
    assertThrows(DomainException.class, () -> sessions.delete(actor, space, session, 0));

    var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    tx.executeWithoutResult(
        status -> {
          var grant =
              context.getBean(HarnessTurnAuthorization.class).lockStart(actor, thread, agent);
          harness()
              .submitTurn(
                  new TurnCommand.Start(
                      thread,
                      actor,
                      UUID.randomUUID(),
                      head,
                      agent,
                      null,
                      message("queued"),
                      new TurnIdentity.AgentSnapshot(agent, actor, "v1", "builtin", settings, "{}"),
                      grant.placement(),
                      grant.authorizationSource()),
                  AcceptancePreflight.IDENTITY);
        });
    var busy = assertThrows(DomainException.class, () -> sessions.delete(actor, space, session, 1));
    assertEquals("EXECUTION_NOT_SETTLED", busy.reason());
    assertEquals(1, directory.list(actor, space).treeVersion());
    assertEquals("/pinned", directory.list(actor, space).items().getFirst().cwd());
  }

  /** Deep Session deletion removes placements for its closure, including an unplaced child. */
  @Test
  void sessionDeletionRemovesPlacedAndUnplacedDescendantSessions() {
    UUID actor = user("session-closure-owner", false);
    UUID space = spaces.create(actor, "Session closure").id();
    UUID environment = environment(actor, "session-closure-environment");
    var settings =
        new BranchSettings(
            "session-closure-agent",
            new ExecutionSelection("builtin", "{\"modelName\":\"test-model\",\"variant\":null}"));
    UUID rootSession = UUID.randomUUID();
    UUID rootEntry = UUID.randomUUID();
    UUID rootThread = UUID.randomUUID();
    seedHarnessRoot(rootSession, rootEntry, rootThread, settings);
    UUID placedChildSession = UUID.randomUUID();
    seedHarnessSubagent(placedChildSession, rootThread, settings);
    UUID unplacedChildSession = UUID.randomUUID();
    seedHarnessSubagent(unplacedChildSession, rootThread, settings);
    UUID siblingSession = UUID.randomUUID();
    seedHarnessRoot(siblingSession, UUID.randomUUID(), UUID.randomUUID(), settings);

    insertSessionPlacement(space, actor, environment, rootSession, 0);
    insertSessionPlacement(space, actor, environment, placedChildSession, 1);
    insertSessionPlacement(space, actor, environment, siblingSession, 2);

    assertEquals(1, context.getBean(ChatSpaceSessions.class).delete(actor, space, rootSession, 0));

    assertFalse(hasSession(rootSession));
    assertFalse(hasSession(placedChildSession));
    assertFalse(hasSession(unplacedChildSession));
    assertTrue(hasSession(siblingSession));
    assertEquals(
        List.of(siblingSession),
        jdbc.sql(
                "select harness_session_id from chat_space_item where chat_space_id=:space order by position")
            .param("space", space)
            .query(UUID.class)
            .list());
    assertEquals(
        0,
        jdbc.sql(
                "select position from chat_space_item where chat_space_id=:space and harness_session_id=:session")
            .param("space", space)
            .param("session", siblingSession)
            .query(Integer.class)
            .single());
  }

  /** Revocation waits for admission, then stops the queued turn of a surviving borrower. */
  @Test
  void memberRemovalStopsQueuedTurnAuthorizedByRemovedMembersSharedAgent() throws Exception {
    UUID spaceOwner = user("revocation-space-owner", false);
    UUID removedMember = user("revocation-asset-owner", false);
    UUID survivingMember = user("revocation-turn-actor", false);
    UUID space = spaces.create(spaceOwner, "Revocation").id();
    spaces.putMember(spaceOwner, space, removedMember, Role.MEMBER);
    spaces.putMember(spaceOwner, space, survivingMember, Role.MEMBER);

    UUID agent = agent(removedMember, "revoked-agent");
    UUID environment = environment(removedMember, "revoked-environment");
    shares.share(removedMember, space, AssetKind.AGENT, agent);
    shares.share(removedMember, space, AssetKind.ENVIRONMENT, environment);

    BranchSettings settings =
        new BranchSettings(
            "revoked-agent",
            new ExecutionSelection("builtin", "{\"modelName\":\"test-model\",\"variant\":null}"));
    UUID sessionId = UUID.randomUUID();
    UUID rootEntryId = UUID.randomUUID();
    UUID rootThreadId = UUID.randomUUID();
    seedHarnessRoot(sessionId, rootEntryId, rootThreadId, settings);
    jdbc.sql(
            """
            insert into chat_space_item
              (chat_space_id, group_id, position, harness_session_id, environment_id, cwd, created_by_user_id)
            values (:space, null, 0, :session, :environment, '/immutable-placement', :creator)
            """)
        .param("space", space)
        .param("session", sessionId)
        .param("environment", environment)
        .param("creator", survivingMember)
        .update();

    UUID explicitTurnKey = UUID.randomUUID();
    var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    var accepted = new CountDownLatch(1);
    var commitAdmission = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2);
        var monitor = dataSource.getConnection()) {
      var turn =
          pool.submit(
              () ->
                  tx.execute(
                      status -> {
                        var grant =
                            context
                                .getBean(HarnessTurnAuthorization.class)
                                .lockStart(survivingMember, rootThreadId, agent);
                        assertEquals(
                            new TurnIdentity.Placement(environment, "/immutable-placement"),
                            grant.placement());
                        var snapshot =
                            new TurnIdentity.AgentSnapshot(
                                agent, removedMember, "v1", "builtin", settings, "{}");
                        var receipt =
                            harness()
                                .submitTurn(
                                    new TurnCommand.Start(
                                        rootThreadId,
                                        survivingMember,
                                        explicitTurnKey,
                                        rootEntryId,
                                        agent,
                                        null,
                                        message("queued explicit turn"),
                                        snapshot,
                                        grant.placement(),
                                        grant.authorizationSource()),
                                    AcceptancePreflight.IDENTITY);
                        assertNotNull(receipt);
                        accepted.countDown();
                        await(commitAdmission);
                        return receipt;
                      }));
      try {
        if (!accepted.await(5, TimeUnit.SECONDS)) {
          turn.get(1, TimeUnit.SECONDS);
          throw new AssertionError("turn admission did not reach commit barrier");
        }
        var removal = pool.submit(() -> spaces.removeMember(spaceOwner, space, removedMember));
        assertTrue(awaitBlockedSpaceLock(monitor));
        commitAdmission.countDown();
        assertNotNull(turn.get(10, TimeUnit.SECONDS));
        removal.get(10, TimeUnit.SECONDS);
        awaitPostCommit();
      } finally {
        commitAdmission.countDown();
      }
    }

    var stopped =
        harnessStore()
            .transaction(
                storeTx -> {
                  ThreadState thread = storeTx.threads().find(rootThreadId).orElseThrow();
                  var receipt = storeTx.stops().loadByThread(rootThreadId).getLast();
                  var history = storeTx.entries().loadPath(thread.headEntryId());
                  assertEquals(
                      TurnEndReason.ACCESS_REVOKED,
                      ((TurnEndPayload) history.head().payload()).reason());
                  assertEquals(
                      "Access revoked",
                      ((AssistantErrorPayload)
                              history.entries().get(history.entries().size() - 2).payload())
                          .error()
                          .message());
                  assertTrue(thread.executionControl().isStopped());
                  assertTrue(storeTx.commands().listQueued(rootThreadId).isEmpty());
                  assertTrue(receipt.cancelledCommandCount() > 0);
                  assertTrue(
                      receipt.cancelledInputs().stream()
                          .anyMatch(input -> input.idempotencyKey().equals(explicitTurnKey)));
                  assertTrue(
                      storeTx
                          .work()
                          .find(new WorkTarget(WorkTargetType.THREAD, rootThreadId))
                          .isEmpty());
                  return receipt;
                });
    assertEquals(rootThreadId, stopped.threadId());

    var denied =
        assertThrows(
            DomainException.class,
            () ->
                tx.execute(
                    status ->
                        context
                            .getBean(HarnessTurnAuthorization.class)
                            .lockStart(survivingMember, rootThreadId, agent)));
    assertEquals(DomainErrorCode.NOT_FOUND, denied.code());
    spaces.putMember(spaceOwner, space, removedMember, Role.MEMBER);
    shares.share(removedMember, space, AssetKind.AGENT, agent);
    shares.share(removedMember, space, AssetKind.ENVIRONMENT, environment);
    assertTrue(harness().findActiveTurn(rootThreadId).isEmpty());
  }

  @Test
  void directoryOrdersSiblingsRejectsCyclesAndStaleVersionsAndPreservesItemBindings() {
    UUID owner = user("directory-owner", false);
    UUID member = user("directory-member", false);
    UUID space = spaces.create(owner, "Directory").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    var first =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "First", 0));
    var second =
        directory.createGroup(
            owner, space, new ChatSpaceDirectory.CreateGroup(null, "Second", first.treeVersion()));
    var child =
        directory.createGroup(
            owner,
            space,
            new ChatSpaceDirectory.CreateGroup(first.group().id(), "Child", second.treeVersion()));
    assertEquals(
        List.of(first.group().id(), second.group().id()),
        directory.list(member, space).groups().stream()
            .filter(group -> group.parentId() == null)
            .map(ChatSpaceDirectory.Group::id)
            .toList());
    DomainException cycle =
        assertThrows(
            DomainException.class,
            () ->
                directory.moveGroup(
                    owner, space, first.group().id(), child.group().id(), 0, child.treeVersion()));
    assertEquals("GROUP_CYCLE", cycle.reason());
    assertEquals(child.treeVersion(), directory.list(owner, space).treeVersion());
    assertEquals(first.group().id(), directory.list(owner, space).groups().getFirst().id());
    DomainException stale =
        assertThrows(
            DomainException.class,
            () ->
                directory.createGroup(
                    owner, space, new ChatSpaceDirectory.CreateGroup(null, "Stale", 0)));
    assertEquals("version_conflict", stale.code().code());
    assertEquals(child.treeVersion(), directory.list(owner, space).treeVersion());

    long reordered =
        directory.moveGroup(owner, space, second.group().id(), null, 0, child.treeVersion());
    assertEquals(
        List.of(
            new ChatSpaceDirectory.Group(second.group().id(), null, "Second", 0),
            new ChatSpaceDirectory.Group(first.group().id(), null, "First", 1)),
        directory.list(member, space).groups().stream()
            .filter(group -> group.parentId() == null)
            .toList());

    UUID session = UUID.randomUUID();
    UUID env = environment(owner, "directory-env");
    jdbc.sql(
            "insert into harness_session(id,name,created_at) values (:id,'Session',current_timestamp)")
        .param("id", session)
        .update();
    jdbc.sql(
            """
        insert into chat_space_item(chat_space_id,group_id,position,harness_session_id,environment_id,cwd,created_by_user_id)
        values (:space,:group,0,:session,:env,'/preserved',:owner)
        """)
        .param("space", space)
        .param("group", first.group().id())
        .param("session", session)
        .param("env", env)
        .param("owner", owner)
        .update();
    var original = access.visiblePlacement(member, ItemKind.SESSION, session).orElseThrow();
    assertEquals(env, original.environmentId());
    assertEquals("/preserved", original.cwd());
    assertFalse(access.canUseEnv(member, env, space));
    long moved = directory.moveItem(owner, space, session, second.group().id(), 0, reordered);
    assertEquals(second.group().id(), directory.list(member, space).items().getFirst().groupId());
    assertEquals(
        original, access.visiblePlacement(member, ItemKind.SESSION, session).orElseThrow());
    assertEquals(moved, directory.list(member, space).treeVersion());

    directory.moveGroup(owner, space, second.group().id(), first.group().id(), 1, moved);
    assertEquals(
        List.of(
            new ChatSpaceDirectory.Group(first.group().id(), null, "First", 0),
            new ChatSpaceDirectory.Group(child.group().id(), first.group().id(), "Child", 0),
            new ChatSpaceDirectory.Group(second.group().id(), first.group().id(), "Second", 1)),
        directory.list(member, space).groups());
  }

  /** Dragging to either end or across groups rewrites complete, zero-based sibling sequences. */
  @Test
  void directoryMovesItemsToEitherEndAndCompactsBothGroups() {
    UUID owner = user("item-order-owner", false);
    UUID space = spaces.create(owner, "Item order").id();
    var group =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Group", 0));
    UUID groupId = group.group().id();
    var canvases = context.getBean(ChatSpaceCanvases.class);
    var first =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(null, "First", group.treeVersion()));
    var second =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(null, "Second", first.treeVersion()));
    var third =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(null, "Third", second.treeVersion()));
    var destination =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(groupId, "Destination", third.treeVersion()));
    UUID a = first.canvasId();
    UUID b = second.canvasId();
    UUID c = third.canvasId();
    UUID d = destination.canvasId();

    long head = directory.moveItem(owner, space, c, null, 0, destination.treeVersion());
    assertEquals(
        List.of(Map.entry(c, 0), Map.entry(a, 1), Map.entry(b, 2)),
        itemPositions(directory.list(owner, space), null));
    long tail = directory.moveItem(owner, space, c, null, 2, head);
    assertEquals(
        List.of(Map.entry(a, 0), Map.entry(b, 1), Map.entry(c, 2)),
        itemPositions(directory.list(owner, space), null));

    long moved = directory.moveItem(owner, space, a, groupId, 1, tail);
    var tree = directory.list(owner, space);
    assertEquals(tail + 1, moved);
    assertEquals(moved, tree.treeVersion());
    assertEquals(List.of(Map.entry(b, 0), Map.entry(c, 1)), itemPositions(tree, null));
    assertEquals(List.of(Map.entry(d, 0), Map.entry(a, 1)), itemPositions(tree, groupId));

    var stale =
        assertThrows(
            DomainException.class, () -> directory.moveItem(owner, space, a, null, 0, tail));
    assertEquals(DomainErrorCode.VERSION_CONFLICT, stale.code());
    assertEquals(tree, directory.list(owner, space));
  }

  private static List<Map.Entry<UUID, Integer>> itemPositions(
      ChatSpaceDirectory.Directory tree, @Nullable UUID groupId) {
    return tree.items().stream()
        .filter(item -> Objects.equals(item.groupId(), groupId))
        .map(item -> Map.entry(item.id(), item.position()))
        .toList();
  }

  /** Rejected directory writes must preserve versions, paths, and existing Canvas placement. */
  @Test
  void directoryRejectsInvalidNamesAndCrossSpaceTargetsWithoutMutation() {
    UUID owner = user("directory-scope-owner", false);
    UUID member = user("directory-scope-member", false);
    UUID stranger = user("directory-stranger", false);
    UUID space = spaces.create(owner, "Directory scope").id();
    UUID foreignSpace = spaces.create(owner, "Foreign directory").id();
    spaces.putMember(owner, space, member, Role.MEMBER);

    var root =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Root", 0));
    long unchangedVersion =
        directory.renameGroup(owner, space, root.group().id(), "Root", root.treeVersion());
    assertEquals(root.treeVersion(), unchangedVersion);
    long rootVersion =
        directory.renameGroup(owner, space, root.group().id(), "Renamed root", unchangedVersion);
    var child =
        directory.createGroup(
            member,
            space,
            new ChatSpaceDirectory.CreateGroup(root.group().id(), "Child", rootVersion));
    var foreign =
        directory.createGroup(
            owner, foreignSpace, new ChatSpaceDirectory.CreateGroup(null, "Foreign", 0));
    long treeVersion = child.treeVersion();

    for (String invalidName : List.of(" ", "bad\nname", "x".repeat(257))) {
      assertDomainFailure(
          DomainErrorCode.VALIDATION,
          "name",
          () ->
              directory.createGroup(
                  owner,
                  space,
                  new ChatSpaceDirectory.CreateGroup(null, invalidName, treeVersion)));
    }
    assertDomainFailure(
        DomainErrorCode.DUPLICATE,
        "chat-space-group",
        () ->
            directory.createGroup(
                owner,
                space,
                new ChatSpaceDirectory.CreateGroup(root.group().id(), "Child", treeVersion)));
    for (Executable foreignPath :
        List.<Executable>of(
            () ->
                directory.createGroup(
                    owner,
                    space,
                    new ChatSpaceDirectory.CreateGroup(
                        foreign.group().id(), "Invalid", treeVersion)),
            () ->
                directory.moveGroup(
                    owner, space, child.group().id(), foreign.group().id(), 0, treeVersion))) {
      assertDomainFailure(DomainErrorCode.NOT_FOUND, "chat-space-group", foreignPath);
    }

    DomainException stale =
        assertDomainFailure(
            DomainErrorCode.VERSION_CONFLICT,
            "chat-space-tree",
            () -> directory.renameGroup(owner, space, root.group().id(), "Stale", 0));
    assertEquals(0L, stale.expectedVersion());
    assertEquals(treeVersion, stale.actualVersion());
    DomainException strangerDenied =
        assertDomainFailure(
            DomainErrorCode.NOT_FOUND,
            null,
            () ->
                directory.createGroup(
                    stranger,
                    space,
                    new ChatSpaceDirectory.CreateGroup(null, "Denied", treeVersion)));
    assertEquals("RESOURCE_NOT_FOUND", strangerDenied.reason());
    assertEquals(treeVersion, spaces.requireMember(owner, space).treeVersion());
    assertEquals(2, directory.list(owner, space).groups().size());

    DomainException parentNotEmpty =
        assertDomainFailure(
            DomainErrorCode.CONFLICT,
            null,
            () -> directory.deleteGroup(owner, space, root.group().id(), treeVersion));
    assertEquals("GROUP_NOT_EMPTY", parentNotEmpty.reason());
    assertEquals(treeVersion, spaces.requireMember(owner, space).treeVersion());

    ChatSpaceCanvases canvases = context.getBean(ChatSpaceCanvases.class);
    var canvas =
        canvases.create(
            member,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(child.group().id(), "Placed", treeVersion));
    DomainException childNotEmpty =
        assertDomainFailure(
            DomainErrorCode.CONFLICT,
            null,
            () -> directory.deleteGroup(owner, space, child.group().id(), canvas.treeVersion()));
    assertEquals("GROUP_NOT_EMPTY", childNotEmpty.reason());
    assertEquals(canvas.treeVersion(), spaces.requireMember(owner, space).treeVersion());
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "chat-space-group",
        () ->
            directory.moveItem(
                owner, space, canvas.canvasId(), foreign.group().id(), 0, canvas.treeVersion()));
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "position",
        () ->
            directory.moveItem(
                owner, space, canvas.canvasId(), root.group().id(), 2, canvas.treeVersion()));
    assertEquals(canvas.treeVersion(), spaces.requireMember(owner, space).treeVersion());
    assertEquals(child.group().id(), directory.list(owner, space).items().getFirst().groupId());

    long moved =
        directory.moveItem(
            owner, space, canvas.canvasId(), root.group().id(), 0, canvas.treeVersion());
    assertEquals(moved + 1, directory.deleteGroup(owner, space, child.group().id(), moved));
    assertEquals(root.group().id(), directory.list(member, space).groups().getFirst().id());
  }

  /** Canvas validation and scope failures leave both the directory CAS and document untouched. */
  @Test
  void canvasRejectsInvalidScopeAndVersionsWithoutMutation() {
    UUID owner = user("canvas-scope-owner", false);
    UUID space = spaces.create(owner, "Canvas scope").id();
    UUID foreignSpace = spaces.create(owner, "Foreign canvas scope").id();
    var group =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Group", 0));
    var foreignGroup =
        directory.createGroup(
            owner, foreignSpace, new ChatSpaceDirectory.CreateGroup(null, "Foreign", 0));
    ChatSpaceCanvases canvases = context.getBean(ChatSpaceCanvases.class);

    for (Executable invalidRequest :
        List.<Executable>of(
            () ->
                canvases.create(
                    owner,
                    space,
                    null,
                    new ChatSpaceCanvases.CreateRequest(null, "Canvas", group.treeVersion())),
            () -> canvases.create(owner, space, UUID.randomUUID(), null))) {
      assertEquals(
          "INVALID_ARGUMENT",
          assertDomainFailure(DomainErrorCode.VALIDATION, null, invalidRequest).reason());
    }
    for (String invalidTitle : new String[] {null, " ", "bad\tTitle", "x".repeat(257)}) {
      assertDomainFailure(
          DomainErrorCode.VALIDATION,
          "title",
          () ->
              canvases.create(
                  owner,
                  space,
                  UUID.randomUUID(),
                  new ChatSpaceCanvases.CreateRequest(null, invalidTitle, group.treeVersion())));
    }
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "chat-space-group",
        () ->
            canvases.create(
                owner,
                space,
                UUID.randomUUID(),
                new ChatSpaceCanvases.CreateRequest(
                    foreignGroup.group().id(), "Wrong space", group.treeVersion())));
    DomainException staleCreate =
        assertDomainFailure(
            DomainErrorCode.VERSION_CONFLICT,
            "chat-space-tree",
            () ->
                canvases.create(
                    owner,
                    space,
                    UUID.randomUUID(),
                    new ChatSpaceCanvases.CreateRequest(null, "Stale", 0)));
    assertEquals(0L, staleCreate.expectedVersion());
    assertEquals(group.treeVersion(), staleCreate.actualVersion());
    assertEquals(group.treeVersion(), spaces.requireMember(owner, space).treeVersion());
    assertEquals(
        0L,
        jdbc.sql(
                "select count(*) from chat_space_item "
                    + "where chat_space_id=:space and canvas_id is not null")
            .param("space", space)
            .query(Long.class)
            .single());

    var created =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(
                group.group().id(), "Original", group.treeVersion()));
    long version = created.treeVersion();
    assertDomainFailure(
        DomainErrorCode.VERSION_CONFLICT,
        "chat-space-tree",
        () -> canvases.rename(owner, space, created.canvasId(), "Stale", group.treeVersion(), 0));
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertDomainFailure(
                DomainErrorCode.NOT_FOUND,
                "chat-space-item",
                () ->
                    canvases.rename(
                        owner,
                        foreignSpace,
                        created.canvasId(),
                        "Wrong space",
                        foreignGroup.treeVersion(),
                        0))
            .reason());
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "title",
        () -> canvases.rename(owner, space, created.canvasId(), " ", version, 0));
    DomainException staleRevision =
        assertDomainFailure(
            DomainErrorCode.VERSION_CONFLICT,
            "canvas",
            () -> canvases.rename(owner, space, created.canvasId(), "Changed", version, 1));
    assertEquals(1L, staleRevision.expectedVersion());
    assertEquals(0L, staleRevision.actualVersion());
    assertEquals(version, spaces.requireMember(owner, space).treeVersion());
    assertEquals(
        "Original:0",
        jdbc.sql("select title || ':' || revision from canvas_document where id=:canvas")
            .param("canvas", created.canvasId())
            .query(String.class)
            .single());

    assertEquals(
        version + 1, canvases.rename(owner, space, created.canvasId(), "Renamed", version, 0));
    assertEquals(
        "Renamed:1",
        jdbc.sql("select title || ':' || revision from canvas_document where id=:canvas")
            .param("canvas", created.canvasId())
            .query(String.class)
            .single());
  }

  private static DomainException assertDomainFailure(
      DomainErrorCode code, @Nullable String resource, Executable operation) {
    DomainException failure = assertThrows(DomainException.class, operation);
    assertEquals(code, failure.code());
    assertEquals(resource, failure.resource());
    return failure;
  }

  private void seedHarnessSubagent(UUID sessionId, UUID parentThreadId, BranchSettings settings) {
    harnessStore()
        .transaction(
            storeTx -> {
              Instant now = storeTx.now();
              UUID rootEntryId = UUID.randomUUID();
              UUID threadId = UUID.randomUUID();
              storeTx.sessions().insert(new Session(sessionId, "child", now));
              storeTx
                  .entries()
                  .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(settings), now));
              storeTx
                  .threads()
                  .insert(
                      new ThreadState(
                          threadId,
                          sessionId,
                          parentThreadId,
                          rootEntryId,
                          "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                          "child",
                          parentThreadId,
                          null,
                          ThreadKind.SUBAGENT,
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

  private void insertSessionPlacement(
      UUID space, UUID actor, UUID environment, UUID session, int position) {
    jdbc.sql(
            """
        insert into chat_space_item
          (chat_space_id, position, harness_session_id, environment_id, cwd, created_by_user_id)
        values (:space, :position, :session, :environment, '/pinned', :actor)
        """)
        .param("space", space)
        .param("position", position)
        .param("session", session)
        .param("environment", environment)
        .param("actor", actor)
        .update();
  }

  private boolean hasSession(UUID sessionId) {
    return harnessStore().transaction(tx -> tx.sessions().find(sessionId).isPresent());
  }

  private HarnessRuntime harness() {
    return context.getBean(HarnessRuntime.class);
  }

  private static AgentMessage message(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private void seedHarnessRoot(
      UUID sessionId, UUID rootEntryId, UUID rootThreadId, BranchSettings settings) {
    harnessStore()
        .transaction(
            storeTx -> {
              Instant now = storeTx.now();
              storeTx.sessions().insert(new Session(sessionId, "revocation", now));
              storeTx
                  .entries()
                  .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(settings), now));
              storeTx
                  .threads()
                  .insert(
                      new ThreadState(
                          rootThreadId,
                          sessionId,
                          null,
                          rootEntryId,
                          "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                          "main",
                          rootThreadId,
                          null,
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

  private HarnessStore harnessStore() {
    return context.getBean(HarnessStore.class);
  }

  @Test
  void inspectPagesDirectoryAndStopsDisclosingItWhenMembershipIsRevoked() {
    UUID owner = user("inspect-owner", false);
    UUID member = user("inspect-member", false);
    UUID space = spaces.create(owner, "Inspect").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    UUID environment = environment(owner, "inspect-env");
    UUID session = UUID.randomUUID();
    UUID head = UUID.randomUUID();
    UUID root = UUID.randomUUID();
    UUID group = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
    UUID privateThread = UUID.randomUUID();
    // Seed a second root page with the group that contains the Session.
    jdbc.sql(
            """
        insert into chat_space_group(id, chat_space_id, name, position)
        select gen_random_uuid(), :space, 'Group ' || n, n from generate_series(0, 99) n
        union all select :group, :space, 'Placed here', 100
        """)
        .param("space", space)
        .param("group", group)
        .update();
    seedHarnessRoot(
        session,
        head,
        root,
        new BranchSettings(
            "inspect",
            new ExecutionSelection("builtin", "{\"modelName\":\"test-model\",\"variant\":null}")));
    jdbc.sql("update harness_session set name = 'Session' where id = :session")
        .param("session", session)
        .update();
    jdbc.sql(
            """
        insert into chat_space_item(chat_space_id,group_id,position,harness_session_id,environment_id,cwd,created_by_user_id)
        values (:space,:group,0,:session,:environment,'/workspace/project',:owner)
        """)
        .param("space", space)
        .param("group", group)
        .param("session", session)
        .param("environment", environment)
        .param("owner", owner)
        .update();
    ChatSpaceCanvases canvases = context.getBean(ChatSpaceCanvases.class);
    var createdCanvas =
        canvases.create(
            owner,
            space,
            UUID.randomUUID(),
            new ChatSpaceCanvases.CreateRequest(group, "Canvas Note", 0));
    jdbc.sql(
            """
        insert into harness_thread(id, session_id, head_entry_id, creation_request_hash, name,
          root_thread_id, kind, constraints, execution_control, next_command_sequence, version, created_at, updated_at)
        values (:private,:session,:head,repeat('1',64),'Private',:private,'PLUGIN_TASK',
          '{"maxOutputTokens":null,"allowAutoCompaction":true}','RUNNABLE',1,0,current_timestamp,current_timestamp)
        """)
        .param("private", privateThread)
        .param("session", session)
        .param("head", head)
        .update();
    var inspect =
        context.getBeansOfType(Operation.class).values().stream()
            .filter(operation -> operation.name().equals("space.inspect"))
            .findFirst()
            .orElseThrow();
    var execution =
        new Execution(
            UUID.randomUUID(), member, session, root, space, environment, "/workspace/project");
    var json = new ObjectMapper();
    var first = json.readTree(inspect.execute(execution, List.of()).getResultJson());
    assertEquals(space.toString(), first.path("space").path("id").asText());
    assertEquals(environment.toString(), first.path("environmentId").asText());
    assertEquals("/workspace/project", first.path("cwd").asText());
    assertEquals(100, first.path("entries").size());
    String cursor = first.path("nextCursor").asText();
    assertFalse(cursor.isEmpty());
    var next =
        json.readTree(inspect.execute(execution, List.of("--cursor", cursor)).getResultJson());
    assertEquals(1, next.path("entries").size());
    var groupEntry = next.path("entries").get(0);
    assertEquals(group.toString(), groupEntry.path("id").asText());
    assertTrue(next.path("nextCursor").isNull());

    var groupPage =
        json.readTree(
            inspect
                .execute(execution, List.of("--cursor", groupEntry.path("childrenCursor").asText()))
                .getResultJson());
    assertEquals(group.toString(), groupPage.path("parentId").asText());
    assertEquals(2, groupPage.path("entries").size());
    var sessionEntry = groupPage.path("entries").get(0);
    assertEquals("SESSION", sessionEntry.path("kind").asText());
    assertEquals(session.toString(), sessionEntry.path("id").asText());
    assertEquals("Session", sessionEntry.path("title").asText());
    var canvasEntry = groupPage.path("entries").get(1);
    assertEquals("CANVAS", canvasEntry.path("kind").asText());
    assertEquals(createdCanvas.canvasId().toString(), canvasEntry.path("id").asText());
    assertEquals("Canvas Note", canvasEntry.path("title").asText());
    assertTrue(canvasEntry.path("childrenCursor").isNull());
    var expandBranches = List.of("--cursor", sessionEntry.path("childrenCursor").asText());
    var branches = json.readTree(inspect.execute(execution, expandBranches).getResultJson());
    assertEquals(session.toString(), branches.path("parentId").asText());
    assertEquals(1, branches.path("entries").size());
    assertEquals(root.toString(), branches.path("entries").get(0).path("id").asText());

    spaces.removeMember(owner, space, member);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        inspect.execute(execution, expandBranches).getErrorCode());
  }

  private boolean departAfter(CyclicBarrier barrier, UUID actor, UUID space) throws Exception {
    barrier.await();
    try {
      spaces.removeMember(actor, space, actor);
      return true;
    } catch (DomainException ex) {
      assertEquals("LAST_OWNER", ex.reason());
      return false;
    }
  }

  private UUID user(String prefix, boolean disabled) {
    return user(prefix, disabled, "USER");
  }

  private UUID user(String prefix, boolean disabled, String role) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role,disabled_at) values (:id,:username,'x',:role,case when :disabled then current_timestamp else null end)")
        .param("id", id)
        .param("username", prefix + "-" + id.toString().substring(0, 8))
        .param("role", role)
        .param("disabled", disabled)
        .update();
    return id;
  }

  private UUID environment(UUID owner, String name) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,daemon_config) values (:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", owner)
        .param("name", name + "-" + id.toString().substring(0, 8))
        .update();
    return id;
  }

  private UUID agent(UUID owner, String name) {
    UUID id = UUID.randomUUID();
    String config = "{\"tools\":[],\"skills\":[],\"subagents\":[]}";
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,config) values (:id,:owner,:name,'local',:environment,cast(:config as jsonb))")
        .param("id", id)
        .param("owner", owner)
        .param("name", name + "-" + id.toString().substring(0, 8))
        .param("environment", environment(owner, "agent-env-" + id))
        .param("config", config)
        .update();
    return id;
  }

  private static boolean awaitBlockedSpaceLock(Connection connection) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      try (var statement = connection.createStatement();
          var result =
              statement.executeQuery(
                  "select exists(select 1 from pg_stat_activity where wait_event_type='Lock' and query ilike '%chat_space where id%')")) {
        result.next();
        if (result.getBoolean(1)) {
          return true;
        }
      }
      Thread.onSpinWait();
    }
    return false;
  }

  private void awaitPostCommit() throws Exception {
    var barrier = new FutureTask<Void>(() -> null);
    context.getBean(PostCommitDispatcher.class).submit("test-barrier", barrier);
    barrier.get(10, TimeUnit.SECONDS);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting for lock test release");
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(ex);
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement(proxyTargetClass = true)
  @ComponentScan(
      basePackages = "fun.fengwk.kkstudio.chatspace",
      useDefaultFilters = true,
      excludeFilters =
          @ComponentScan.Filter(
              type = FilterType.ASSIGNABLE_TYPE,
              classes = TestConfiguration.class))
  static class TestConfiguration {}
}
