package fun.fengwk.kkstudio.chatspace;

import static fun.fengwk.kkstudio.chatspace.ChatSpaceTestIds.nextId;
import static fun.fengwk.kkstudio.chatspace.ExecutionTestRequests.admitted;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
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
import org.mockito.ArgumentCaptor;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AgentDelegationRemoved;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.events.PlatformAccountEnabledEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Source;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;
import fun.fengwk.kkstudio.platform.harness.store.HarnessExecutionEligibility;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.store.LiveJobThreads;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccessRevocationListener;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionSessionHistory;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionThreadHistoryOperation;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionThreadStatusOperation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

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
  private AgentRuntimeReader agentRuntimes;
  private ChatSpaceService spaces;
  private ChatSpaceShares shares;
  private ChatSpaceDirectory directory;
  private SpaceAccess access;
  private ChatSpaceSessionCreation sessionCreation;
  private HarnessCommandAcceptanceOrchestrator acceptance;
  private EnvironmentHostQueries cwdQueries;
  private HostWorkspace hostWorkspace;
  private WorkspaceVersions workspaceVersions;
  private TurnPreparation turnPreparation;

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
        ChatSpaceThreadWorkspaces.class,
        WorkspaceMergeRuntimeQuery.class,
        BuiltinActiveRoots.class,
        LocalActiveRoots.class,
        LiveJobThreads.class,
        HarnessExecutionEligibility.class,
        HarnessRevocationQuery.class,
        HarnessAccessRevocationListener.class,
        HarnessTurnAuthorization.class,
        ThreadOperationAdmission.class,
        SessionDeletionOrchestrator.class,
        ExecutionSessionHistory.class,
        ExecutionThreadStatusOperation.class,
        ExecutionThreadHistoryOperation.class,
        PublicThreadHistoryQuery.class);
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
    cwdQueries = mock(EnvironmentHostQueries.class);
    context.registerBean(EnvironmentHostQueries.class, () -> cwdQueries);
    hostWorkspace = mock(HostWorkspace.class);
    context.registerBean(HostWorkspace.class, () -> hostWorkspace);
    workspaceVersions = mock(WorkspaceVersions.class);
    context.registerBean(WorkspaceVersions.class, () -> workspaceVersions);
    context.registerBean(SessionDirectoryProbe.class, () -> mock(SessionDirectoryProbe.class));
    agentRuntimes = mock(AgentRuntimeReader.class);
    context.registerBean(AgentRuntimeReader.class, () -> agentRuntimes);
    turnPreparation = mock(TurnPreparation.class);
    context.registerBean(TurnPreparation.class, () -> turnPreparation);
    acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    context.registerBean(HarnessCommandAcceptanceOrchestrator.class, () -> acceptance);
    context.registerBean(
        ModelImageCountLimitResolver.class, () -> mock(ModelImageCountLimitResolver.class));
    HarnessStore harnessStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactionManager, ChatSpaceTestIds::nextId, mock(NotificationBus.class));
    HarnessRuntime harnessRuntime =
        new HarnessRuntime(
            harnessStore,
            new DriverRegistry(
                new BuiltinAgentDriver(
                    (threadId, sessionId, path, preparationJson) -> null,
                    mock(ModelProcessor.class))),
            () -> new CompactionConfig(20_000));
    context.registerBean(HarnessRuntime.class, () -> harnessRuntime);
    context.registerBean(HarnessStore.class, () -> harnessStore);
    context.registerBean(AgentService.class, () -> mock(AgentService.class));
    context.registerBean(EnvironmentService.class, () -> mock(EnvironmentService.class));
    context.registerBean(DurableWorkStore.class, () -> mock(DurableWorkStore.class));
    context.registerBean(WorkspaceMergeMaterials.class, () -> mock(WorkspaceMergeMaterials.class));
    context.registerBean(
        HarnessTurnSubmissionService.class, () -> mock(HarnessTurnSubmissionService.class));
    context.refresh();
    jdbc = context.getBean(JdbcClient.class);
    when(agentRuntimes.resolve(any(), isNull()))
        .thenAnswer(invocation -> runtimeAgent(invocation.getArgument(0)));
    spaces = context.getBean(ChatSpaceService.class);
    shares = context.getBean(ChatSpaceShares.class);
    directory = context.getBean(ChatSpaceDirectory.class);
    access = context.getBean(SpaceAccess.class);
    sessionCreation = context.getBean(ChatSpaceSessionCreation.class);
  }

  @AfterEach
  void closeContext() {
    context.close();
  }

  /** Required session fields and the branch-cut XOR reject malformed public requests. */
  @Test
  void sessionCreationRejectsInvalidTitlesRequiredFieldsAndBranchCuts() {
    Long environment = nextId();
    Long agent = nextId();
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "title",
        () ->
            sessionCreation.create(
                nextId(),
                nextId(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    " ", null, environment, "/work", WorkspaceMode.EXISTING, agent, null)));

    assertSessionRequired(
        new ChatSpaceSessionCreateDTO(
            "Session", null, null, "/work", WorkspaceMode.EXISTING, agent, null));
    assertSessionRequired(
        new ChatSpaceSessionCreateDTO(
            "Session", null, environment, "/work", WorkspaceMode.EXISTING, null, null));
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "cwd",
        () ->
            sessionCreation.create(
                nextId(),
                nextId(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Session", null, environment, null, WorkspaceMode.EXISTING, agent, null)));
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "cwd",
        () ->
            sessionCreation.create(
                nextId(),
                nextId(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Session", null, environment, " ", WorkspaceMode.EXISTING, agent, null)));

    assertBranchInvalid(
        new ChatSpaceBranchCreateDTO("Branch", nextId(), null, null, List.of(), false));
    assertBranchInvalid(
        new ChatSpaceBranchCreateDTO("Branch", null, null, agent, List.of(), false));
    assertBranchInvalid(
        new ChatSpaceBranchCreateDTO("Branch", nextId(), nextId(), agent, List.of(), false));
  }

  /** Membership does not authorize use of unshared Environment or Agent assets. */
  @Test
  void sessionCreationRejectsEnvironmentAndAgentThatAreNotAvailableToMember() {
    Long actor = user("session-assets-actor", false);
    Long outsider = user("session-assets-outsider", false);
    Long space = spaces.create(actor, "Session assets").id();
    Long outsiderEnvironment = environment(outsider, "session-assets-env");
    Long outsiderAgent = agent(outsider, "session-assets-agent");
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertDomainFailure(
                DomainErrorCode.NOT_FOUND,
                null,
                () ->
                    sessionCreation.create(
                        actor,
                        space,
                        UUID.randomUUID(),
                        new ChatSpaceSessionCreateDTO(
                            "Session",
                            null,
                            outsiderEnvironment,
                            "/work",
                            WorkspaceMode.EXISTING,
                            outsiderAgent,
                            null)))
            .reason());

    Long usableEnvironment = environment(actor, "session-assets-owned-env");
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertDomainFailure(
                DomainErrorCode.NOT_FOUND,
                null,
                () ->
                    sessionCreation.create(
                        actor,
                        space,
                        UUID.randomUUID(),
                        new ChatSpaceSessionCreateDTO(
                            "Session",
                            null,
                            usableEnvironment,
                            "/work",
                            WorkspaceMode.EXISTING,
                            outsiderAgent,
                            null)))
            .reason());
  }

  /**
   * A no-opening public create commits once, replays without a probe, and rejects foreign groups.
   */
  @Test
  void sessionCreationCreatesInGroupReplaysAndRejectsForeignGroup() {
    Long actor = user("session-create-owner", false);
    Long foreignOwner = user("session-create-foreign", false);
    Long space = spaces.create(actor, "Session creation").id();
    Long foreignSpace = spaces.create(foreignOwner, "Foreign space").id();
    Long environment = environment(actor, "session-create-env");
    Long agent = agent(actor, "session-create-agent");
    var group =
        directory.createGroup(actor, space, new ChatSpaceDirectory.CreateGroup(null, "Local"));
    var foreignGroup =
        directory.createGroup(
            foreignOwner, foreignSpace, new ChatSpaceDirectory.CreateGroup(null, "Foreign"));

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

    UUID key = UUID.randomUUID();
    var request =
        new ChatSpaceSessionCreateDTO(
            "Session", group.id(), environment, "/work", WorkspaceMode.EXISTING, agent, null);
    mockCwdResponse(true, true);
    var created = sessionCreation.create(actor, space, key, request);
    assertTrue(hasSession(created.sessionId()));
    assertEquals(
        0L,
        jdbc.sql("select count(*) from harness_thread_command where thread_id = :thread")
            .param("thread", created.threadId())
            .query(Long.class)
            .single());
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
                            "Different",
                            group.id(),
                            environment,
                            "/work",
                            WorkspaceMode.EXISTING,
                            agent,
                            null)))
            .reason());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_session where space_id=:space")
            .param("space", space)
            .query(Long.class)
            .single());
    assertEquals(
        group.id(),
        jdbc.sql("select group_id from chat_space_session where session_id=:session")
            .param("session", created.sessionId())
            .query(Long.class)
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
                    foreignGroup.id(),
                    environment,
                    "/work",
                    WorkspaceMode.EXISTING,
                    agent,
                    null)));
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_session where space_id=:space")
            .param("space", space)
            .query(Long.class)
            .single());
    var sessions = context.getBean(ChatSpaceSessions.class);
    sessions.remove(actor, space, new ChatSpaceSessions.Remove(created.sessionId(), group.id()));
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "session",
        () -> sessionCreation.create(actor, space, key, request));
    verify(acceptance).createSession(any(), any(), any(), any(), any(), any(), any(), any());
  }

  /**
   * Host authorization, directory rejection, and sanitized probe failure remain domain behavior.
   */
  @Test
  void sessionCreationPreservesCwdProbeOutcomes() {
    mockCwdResponse(true, true);
    sessionCreation.requireCwd(nextId(), "/work");

    reset(cwdQueries);
    mockCwdResponse(false, false);
    assertEquals(
        "ENVIRONMENT_OFFLINE",
        assertDomainFailure(
                DomainErrorCode.CONFLICT, null, () -> sessionCreation.requireCwd(nextId(), "/work"))
            .reason());

    reset(cwdQueries);
    mockCwdResponse(true, false);
    assertDomainFailure(
        DomainErrorCode.VALIDATION, "cwd", () -> sessionCreation.requireCwd(nextId(), "/missing"));

    reset(cwdQueries);
    mockCwdResponse(true, true);
    doThrow(DomainException.unavailable("HOST_CWD_PROBE_FAILED", "private host diagnostic"))
        .when(cwdQueries)
        .directory(any(), any(), eq(DirectoryUse.SESSION_CREATE));
    assertEquals(
        "CWD_PROBE_FAILED",
        assertDomainFailure(
                DomainErrorCode.CONFLICT, null, () -> sessionCreation.requireCwd(nextId(), "/work"))
            .reason());
  }

  @Test
  void workspaceModeValidationAndManagedDeepDeletionEnforcePlacementRules() {
    Long environment = nextId();
    Long agent = nextId();
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "session",
        () ->
            sessionCreation.create(
                nextId(),
                nextId(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Session", null, environment, "/work", null, agent, null)));
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "cwd",
        () ->
            sessionCreation.create(
                nextId(),
                nextId(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Session", null, environment, "/work", WorkspaceMode.MANAGED, agent, null)));

    Long actor = user("managed-delete-owner", false);
    Long space = spaces.create(actor, "Managed placement").id();
    Long managedEnvironment = environment(actor, "managed-delete-env");
    Long managedAgent = agent(actor, "managed-delete-agent");
    HostStamp stamp = new HostStamp(EnvironmentId.of(managedEnvironment), UUID.randomUUID());
    when(cwdQueries.ready(EnvironmentId.of(managedEnvironment))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.available(stamp)).thenReturn(true);
    when(hostWorkspace.prepare(any()))
        .thenAnswer(
            call -> {
              HostWorkspace.Target target = call.getArgument(0);
              return new HostWorkspace.Checkout(
                  "/managed/" + target.sessionId() + "/" + target.threadId(), "c".repeat(40));
            });
    stubSessionAcceptance();
    var request =
        new ChatSpaceSessionCreateDTO(
            "Managed", null, managedEnvironment, null, WorkspaceMode.MANAGED, managedAgent, null);
    UUID key = UUID.randomUUID();
    var created = sessionCreation.create(actor, space, key, request);

    assertNull(directory.list(actor, space).sessions().getFirst().cwd());
    assertEquals(
        WorkspaceMode.MANAGED, directory.list(actor, space).sessions().getFirst().workspaceMode());
    var directoryInfo =
        context.getBean(ThreadWorkspaces.class).find(created.threadId()).orElseThrow();
    assertEquals("/managed/" + created.sessionId() + "/" + created.threadId(), directoryInfo.cwd());
    String lockedCwd =
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
            .execute(
                status ->
                    context
                        .getBean(HarnessTurnAuthorization.class)
                        .lockStart(actor, created.threadId(), managedAgent)
                        .placement()
                        .cwd());
    assertEquals(directoryInfo.cwd(), lockedCwd);
    var sessions = context.getBean(ChatSpaceSessions.class);
    sessions.remove(actor, space, new ChatSpaceSessions.Remove(created.sessionId(), null));
    var preview = sessions.prepareDelete(actor, space, created.sessionId());
    sessions.deletePermanently(
        actor,
        space,
        new ChatSpaceSessions.ConfirmedDelete(created.sessionId(), preview.confirmation()));
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "session",
        () -> sessionCreation.create(actor, space, key, request));
    assertFalse(hasSession(created.sessionId()));
    verify(acceptance).createSession(any(), any(), any(), any(), any(), any(), any(), any());
    assertEquals(
        0L,
        jdbc.sql("select count(*) from chat_space_thread_workspace where session_id = :session")
            .param("session", created.sessionId())
            .query(Long.class)
            .single());
  }

  @Test
  void managedBranchesSelectFrozenVersionsAndExplicitCurrentFallback() {
    var fixture = managedFixture("managed-branch");
    String currentCommit = "a".repeat(40);
    String historyCommit = "b".repeat(40);
    when(hostWorkspace.snapshot(any(), any())).thenReturn(currentCommit);
    stubBranchAcceptance();

    Long cut = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    when(workspaceVersions.findCommit(fixture.sessionId(), cut)).thenReturn(Optional.empty());
    List<HarnessUserMessageContentDTO> contents = List.of(new TextDTO("branch files"));

    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "useCurrentFiles",
        () ->
            sessionCreation.branch(
                fixture.actor(),
                fixture.space(),
                fixture.threadId(),
                UUID.randomUUID(),
                new ChatSpaceBranchCreateDTO(
                    "Current fallback", cut, null, fixture.agent(), contents, true)));
    DomainException unavailable =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Missing", null, cut, fixture.agent(), contents, false)));
    assertEquals("WORKSPACE_COMMIT_UNAVAILABLE", unavailable.reason());
    verify(hostWorkspace, never()).fork(any(), any());

    UUID currentKey = UUID.randomUUID();
    var currentRequest =
        new ChatSpaceBranchCreateDTO("Current files", null, cut, fixture.agent(), contents, true);
    var currentBranch =
        sessionCreation.branch(
            fixture.actor(), fixture.space(), fixture.threadId(), currentKey, currentRequest);
    Long advancedHead = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    var currentReplay =
        sessionCreation.branch(
            fixture.actor(), fixture.space(), fixture.threadId(), currentKey, currentRequest);
    assertEquals(currentBranch, currentReplay);
    DomainException changedFlag =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    currentKey,
                    new ChatSpaceBranchCreateDTO(
                        "Current files", null, cut, fixture.agent(), contents, false)));
    assertEquals("IDEMPOTENCY_KEY_REUSED", changedFlag.reason());
    assertEquals(
        advancedHead, harness().findThreadState(fixture.threadId()).orElseThrow().headEntryId());

    when(workspaceVersions.findCommit(fixture.sessionId(), cut))
        .thenReturn(Optional.of(historyCommit));
    var historicalBranch =
        sessionCreation.branch(
            fixture.actor(),
            fixture.space(),
            fixture.threadId(),
            UUID.randomUUID(),
            new ChatSpaceBranchCreateDTO(
                "Historical", null, cut, fixture.agent(), contents, false));

    assertEquals(
        "/managed/" + fixture.sessionId() + "/" + currentBranch.threadId(),
        context.getBean(ThreadWorkspaces.class).find(currentBranch.threadId()).orElseThrow().cwd());
    assertEquals(
        historyCommit,
        jdbc.sql("select initial_commit from chat_space_thread_workspace where thread_id = :thread")
            .param("thread", historicalBranch.threadId())
            .query(String.class)
            .single());
    verify(hostWorkspace, times(1)).snapshot(any(), any());
    verify(hostWorkspace, times(1)).fork(any(), eq(currentCommit));
    verify(hostWorkspace, times(1)).fork(any(), eq(historyCommit));

    var tree =
        context.getBean(ChatSpaceTreeProjection.class).project(fixture.actor(), fixture.space());
    var treeSession =
        tree.sessions().stream()
            .filter(item -> item.id().equals(fixture.sessionId()))
            .findFirst()
            .orElseThrow();
    assertEquals(WorkspaceMode.MANAGED, treeSession.workspaceMode());
    assertNull(treeSession.cwd());
    assertEquals(
        "/managed/" + fixture.sessionId() + "/" + currentBranch.threadId(),
        treeSession.threads().stream()
            .filter(branch -> branch.id().equals(currentBranch.threadId()))
            .findFirst()
            .orElseThrow()
            .cwd());
  }

  @Test
  void hostMissingHistoricalCommitFallsBackOnlyForExplicitUseCurrentFiles() {
    var fixture = managedFixture("host-missing");
    String historicalCommit = "b".repeat(40);
    String currentCommit = "d".repeat(40);
    Long cut = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    when(workspaceVersions.findCommit(fixture.sessionId(), cut))
        .thenReturn(Optional.of(historicalCommit));
    when(hostWorkspace.snapshot(any(), any())).thenReturn(currentCommit);
    doAnswer(
            call -> {
              HostWorkspace.Target target = call.getArgument(0);
              String commit = call.getArgument(1);
              if (commit.equals(historicalCommit)) {
                throw DomainException.conflict(
                    ChatSpaceSessionCreation.WORKSPACE_COMMIT_UNAVAILABLE,
                    "Host does not have commit");
              }
              return new HostWorkspace.Checkout(
                  "/managed/" + target.sessionId() + "/" + target.threadId(), commit);
            })
        .when(hostWorkspace)
        .fork(any(), any());
    stubBranchAcceptance();
    List<HarnessUserMessageContentDTO> contents = List.of(new TextDTO("files"));

    DomainException strictFailure =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Strict", null, cut, fixture.agent(), contents, false)));
    assertEquals("WORKSPACE_COMMIT_UNAVAILABLE", strictFailure.reason());
    verify(hostWorkspace, never()).snapshot(any(), any());

    var fallback =
        sessionCreation.branch(
            fixture.actor(),
            fixture.space(),
            fixture.threadId(),
            UUID.randomUUID(),
            new ChatSpaceBranchCreateDTO("Fallback", null, cut, fixture.agent(), contents, true));
    assertEquals(
        currentCommit,
        jdbc.sql("select initial_commit from chat_space_thread_workspace where thread_id = :thread")
            .param("thread", fallback.threadId())
            .query(String.class)
            .single());
    verify(hostWorkspace, times(1)).snapshot(any(), any());
    verify(hostWorkspace, times(1)).fork(any(), eq(currentCommit));
  }

  @Test
  void branchCutAndAuthorizationAreCheckedBeforeHostForkAndFallbackRechecksHead() {
    var fixture = managedFixture("precond");
    String currentCommit = "e".repeat(40);
    when(hostWorkspace.snapshot(any(), any())).thenReturn(currentCommit);
    Long initialRootHead =
        harness().findThreadState(fixture.threadId()).orElseThrow().headEntryId();
    List<HarnessUserMessageContentDTO> contents = List.of(new TextDTO("files"));
    DomainException nonTurnEndHead =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "NonTurnEnd", initialRootHead, null, fixture.agent(), contents, false)));
    assertEquals("INVALID_TURN_END", nonTurnEndHead.reason());
    verify(hostWorkspace, never()).fork(any(), any());

    Long cut = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    when(workspaceVersions.findCommit(fixture.sessionId(), cut)).thenReturn(Optional.empty());
    Long outsider = user("branch-outsider", false);

    DomainException denied =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    outsider,
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Denied", null, cut, fixture.agent(), contents, false)));
    assertEquals(DomainErrorCode.NOT_FOUND, denied.code());
    DomainException stale =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Stale", nextId(), null, fixture.agent(), contents, false)));
    assertEquals("TURN_HEAD_CHANGED", stale.reason());
    DomainException invalidCut =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Invalid", null, nextId(), fixture.agent(), contents, false)));
    assertEquals("INVALID_TURN_END", invalidCut.reason());
    verify(hostWorkspace, never()).fork(any(), any());

    // Advance the source head while target fork preparation is running outside database locks.
    doAnswer(
            call -> {
              HostWorkspace.Target target = call.getArgument(0);
              appendClosedTurn(fixture.sessionId(), fixture.threadId());
              return new HostWorkspace.Checkout(
                  "/managed/" + target.sessionId() + "/" + target.threadId(), currentCommit);
            })
        .when(hostWorkspace)
        .fork(any(), any());
    UUID fallbackKey = UUID.randomUUID();
    DomainException raced =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    fallbackKey,
                    new ChatSpaceBranchCreateDTO(
                        "Raced", null, cut, fixture.agent(), contents, true)));
    assertEquals("TURN_HEAD_CHANGED", raced.reason());
    var target = ArgumentCaptor.forClass(HostWorkspace.Target.class);
    verify(hostWorkspace).fork(target.capture(), any());
    assertTrue(harness().findThreadState(target.getValue().threadId()).isEmpty());
  }

  @Test
  void branchKeyWithMissingOriginalCommandDoesNotBindCurrentSourceHead() {
    var fixture = managedFixture("incomplete");
    Long oldHead = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    UUID key = UUID.randomUUID();
    var request =
        new ChatSpaceBranchCreateDTO(
            "Incomplete", null, oldHead, fixture.agent(), List.of(new TextDTO("body")), false);
    var creations = context.getBean(ChatSpaceCreations.class);
    String hash =
        ChatSpaceSessionCreation.branchRequestHash(
            fixture.actor(), fixture.threadId(), "Incomplete", request);
    // Seed an accepted reservation with a Thread but no original command, not an in-flight lease.
    Long branchThread =
        harnessStore()
            .transaction(
                tx -> {
                  var reservation =
                      creations.reserve(
                          fixture.space(),
                          fixture.actor(),
                          ChatSpaceCreations.Kind.BRANCH,
                          fixture.threadId(),
                          key,
                          hash,
                          fixture.sessionId(),
                          null);
                  Long reservedThread = reservation.threadId();
                  var now = tx.now();
                  tx.threads()
                      .insert(
                          new ThreadState(
                              reservedThread,
                              fixture.sessionId(),
                              null,
                              oldHead,
                              hash,
                              "incomplete-branch",
                              reservedThread,
                              null,
                              ThreadKind.USER,
                              null,
                              ThreadExecutionControl.RUNNABLE,
                              0,
                              1,
                              0,
                              now,
                              now));
                  creations.markAccepted(reservation);
                  return reservedThread;
                });
    Long newHead = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    assertFalse(newHead.equals(oldHead));

    DomainException failure =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(), fixture.space(), fixture.threadId(), key, request));
    assertEquals("IDEMPOTENCY_KEY_REUSED", failure.reason());
    assertEquals("Branch thread has no accepted command for this key", failure.getMessage());
    var unchanged = harness().findThreadState(branchThread).orElseThrow();
    assertEquals(oldHead, unchanged.headEntryId());
    assertEquals(1L, unchanged.nextCommandSequence());
    assertTrue(harness().findTurnReceipt(branchThread, key).isEmpty());
  }

  @Test
  void forkFirstRequestValidatesPublicSourceCutAndGroupBeforeHostPreparation() {
    var fixture = managedFixture("fork-precheck");
    Long initialEntry = harness().findThreadState(fixture.threadId()).orElseThrow().headEntryId();
    Long cut = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    var secondSession =
        sessionCreation.create(
            fixture.actor(),
            fixture.space(),
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "Other source session",
                null,
                fixture.environment(),
                null,
                WorkspaceMode.MANAGED,
                fixture.agent(),
                null));
    Long childThread = nextId();
    harnessStore()
        .transaction(
            tx -> {
              var now = tx.now();
              tx.threads()
                  .insert(
                      new ThreadState(
                          childThread,
                          fixture.sessionId(),
                          fixture.threadId(),
                          cut,
                          null,
                          "internal-child",
                          fixture.threadId(),
                          null,
                          ThreadKind.SUBAGENT,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0,
                          1,
                          0,
                          now,
                          now));
              return null;
            });

    var base =
        new ChatSpaceForks.Request(
            fixture.sessionId(),
            fixture.threadId(),
            cut,
            "Prechecked fork",
            fixture.environment(),
            null,
            WorkspaceMode.MANAGED,
            null);
    var invalidRequests =
        List.of(
            new ChatSpaceForks.Request(
                secondSession.sessionId(),
                fixture.threadId(),
                cut,
                base.title(),
                base.environmentId(),
                null,
                WorkspaceMode.MANAGED,
                null),
            new ChatSpaceForks.Request(
                fixture.sessionId(),
                childThread,
                cut,
                base.title(),
                base.environmentId(),
                null,
                WorkspaceMode.MANAGED,
                null),
            new ChatSpaceForks.Request(
                fixture.sessionId(),
                fixture.threadId(),
                initialEntry,
                base.title(),
                base.environmentId(),
                null,
                WorkspaceMode.MANAGED,
                null),
            new ChatSpaceForks.Request(
                fixture.sessionId(),
                fixture.threadId(),
                cut,
                base.title(),
                base.environmentId(),
                null,
                WorkspaceMode.MANAGED,
                nextId()));

    clearInvocations(hostWorkspace);
    for (var invalid : invalidRequests) {
      assertThrows(
          DomainException.class,
          () ->
              context
                  .getBean(ChatSpaceForks.class)
                  .create(fixture.actor(), fixture.space(), UUID.randomUUID(), invalid));
    }
    verify(hostWorkspace, never()).prepare(any());

    var group =
        directory.createGroup(
            fixture.actor(), fixture.space(), new ChatSpaceDirectory.CreateGroup(null, "Forks"));
    var valid =
        new ChatSpaceForks.Request(
            fixture.sessionId(),
            fixture.threadId(),
            cut,
            base.title(),
            base.environmentId(),
            null,
            WorkspaceMode.MANAGED,
            group.id());
    when(acceptance.createForkedSession(any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                harness()
                    .createForkedSession(
                        call.getArgument(0),
                        call.getArgument(1),
                        call.getArgument(2),
                        call.getArgument(4),
                        call.getArgument(5),
                        call.getArgument(6),
                        (target, entries) -> {}));
    UUID key = UUID.randomUUID();
    var created =
        context.getBean(ChatSpaceForks.class).create(fixture.actor(), fixture.space(), key, valid);
    verify(hostWorkspace, times(1)).prepare(any());
    assertEquals(
        created,
        context.getBean(ChatSpaceForks.class).create(fixture.actor(), fixture.space(), key, valid));
    verify(hostWorkspace, times(1)).prepare(any());
  }

  @Test
  void mergeAdmissionRequiresSourceInRequestedSpaceBeforeComparingSessions() {
    var target = managedFixture("merge-target");
    Long otherSpace = spaces.create(target.actor(), "Other merge space").id();
    var request =
        new ChatSpaceSessionCreateDTO(
            "Another session",
            null,
            target.environment(),
            null,
            WorkspaceMode.MANAGED,
            target.agent(),
            null);
    var foreign = sessionCreation.create(target.actor(), otherSpace, UUID.randomUUID(), request);
    var sameSpace =
        sessionCreation.create(target.actor(), target.space(), UUID.randomUUID(), request);
    var merges = context.getBean(ChatSpaceMerges.class);
    Long targetHead = harness().findThreadState(target.threadId()).orElseThrow().headEntryId();
    Long foreignHead = harness().findThreadState(foreign.threadId()).orElseThrow().headEntryId();
    Long sameSpaceHead =
        harness().findThreadState(sameSpace.threadId()).orElseThrow().headEntryId();

    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "thread",
        () ->
            merges.start(
                target.actor(),
                target.space(),
                target.threadId(),
                UUID.randomUUID(),
                new ChatSpaceMergeCreateDTO(foreign.threadId(), foreignHead, targetHead, "Merge")));
    var differentSession =
        assertThrows(
            DomainException.class,
            () ->
                merges.start(
                    target.actor(),
                    target.space(),
                    target.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceMergeCreateDTO(
                        sameSpace.threadId(), sameSpaceHead, targetHead, "Merge")));
    assertEquals("WORKSPACE_MERGE_UNSUPPORTED", differentSession.reason());
  }

  private record ManagedFixture(
      Long actor, Long space, Long environment, Long agent, Long sessionId, Long threadId) {}

  private ManagedFixture managedFixture(String prefix) {
    Long actor = user(prefix + "-owner", false);
    Long space = spaces.create(actor, prefix + " space").id();
    Long environment = environment(actor, prefix + "-env");
    Long agent = agent(actor, prefix + "-agent");
    HostStamp stamp = new HostStamp(EnvironmentId.of(environment), UUID.randomUUID());
    when(cwdQueries.ready(EnvironmentId.of(environment))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.available(stamp)).thenReturn(true);
    when(hostWorkspace.prepare(any()))
        .thenAnswer(
            call -> {
              HostWorkspace.Target target = call.getArgument(0);
              return new HostWorkspace.Checkout(
                  "/managed/" + target.sessionId() + "/" + target.threadId(), "c".repeat(40));
            });
    stubSessionAcceptance();
    stubBranchPreparation();
    when(hostWorkspace.fork(any(), any()))
        .thenAnswer(
            call -> {
              HostWorkspace.Target target = call.getArgument(0);
              String commit = call.getArgument(1);
              return new HostWorkspace.Checkout(
                  "/managed/" + target.sessionId() + "/" + target.threadId(), commit);
            });
    var created =
        sessionCreation.create(
            actor,
            space,
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                prefix + " source", null, environment, null, WorkspaceMode.MANAGED, agent, null));
    return new ManagedFixture(
        actor, space, environment, agent, created.sessionId(), created.threadId());
  }

  private void stubBranchAcceptance() {
    doAnswer(
            call ->
                harness()
                    .createExecutionBranch(
                        call.getArgument(0),
                        call.getArgument(1),
                        call.getArgument(2),
                        call.getArgument(3),
                        call.getArgument(4),
                        call.getArgument(5),
                        AcceptancePreflight.IDENTITY,
                        call.getArgument(7)))
        .when(acceptance)
        .createExecutionBranch(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void crossSpaceManagedForkCreatesIndependentWorkspaceWithoutCopyingSourceFiles() {
    var fixture = managedFixture("managed-fork");
    Long targetSpace = spaces.create(fixture.actor(), "Fork target space").id();
    doAnswer(
            call -> {
              HostWorkspace.Target target = call.getArgument(0);
              return new HostWorkspace.Checkout(
                  "/managed/" + target.sessionId() + "/" + target.threadId(), "d".repeat(40));
            })
        .when(hostWorkspace)
        .prepare(any());
    when(acceptance.createForkedSession(any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                harness()
                    .createForkedSession(
                        call.getArgument(0),
                        call.getArgument(1),
                        call.getArgument(2),
                        call.getArgument(4),
                        call.getArgument(5),
                        call.getArgument(6),
                        (target, entries) -> {}));

    Long cut = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    var request =
        new ChatSpaceForks.Request(
            fixture.sessionId(),
            fixture.threadId(),
            cut,
            "Forked managed",
            fixture.environment(),
            null,
            WorkspaceMode.MANAGED,
            null);
    UUID key = UUID.randomUUID();
    var forked =
        context.getBean(ChatSpaceForks.class).create(fixture.actor(), targetSpace, key, request);

    assertEquals(
        fixture.sessionId(), harness().findThreadSessionId(fixture.threadId()).orElseThrow());
    assertEquals(
        forked.sessionId(), harness().findThreadSessionId(forked.threadId()).orElseThrow());
    var directoryInfo =
        context.getBean(ThreadWorkspaces.class).find(forked.threadId()).orElseThrow();
    assertEquals("/managed/" + forked.sessionId() + "/" + forked.threadId(), directoryInfo.cwd());
    assertEquals(
        "d".repeat(40),
        jdbc.sql("select initial_commit from chat_space_thread_workspace where thread_id = :thread")
            .param("thread", forked.threadId())
            .query(String.class)
            .single());
    assertEquals(
        forked,
        context.getBean(ChatSpaceForks.class).create(fixture.actor(), targetSpace, key, request));
    context
        .getBean(ChatSpaceSessions.class)
        .remove(
            fixture.actor(), targetSpace, new ChatSpaceSessions.Remove(forked.sessionId(), null));
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "session",
        () ->
            context
                .getBean(ChatSpaceForks.class)
                .create(fixture.actor(), targetSpace, key, request));
    verify(hostWorkspace, times(2)).prepare(any());
    verify(hostWorkspace, never()).fork(any(), any());
  }

  @Test
  void existingBranchRejectsUseCurrentFilesAndCurrentSnapshotRejectsPendingCheckpoint() {
    Long actor = user("existing-mode-owner", false);
    Long space = spaces.create(actor, "Existing mode").id();
    Long environment = environment(actor, "existing-mode-env");
    Long agent = agent(actor, "existing-mode-agent");
    mockCwdResponse(true, true);
    stubSessionAcceptance();
    var existing =
        sessionCreation.create(
            actor,
            space,
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "Existing source",
                null,
                environment,
                "/work",
                WorkspaceMode.EXISTING,
                agent,
                null));
    DomainException existingFlag =
        assertDomainFailure(
            DomainErrorCode.VALIDATION,
            "useCurrentFiles",
            () ->
                sessionCreation.branch(
                    actor,
                    space,
                    existing.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Existing flag", null, nextId(), agent, List.of(new TextDTO("x")), true)));
    verify(hostWorkspace, never()).fork(any(), any());

    var fixture = managedFixture("pending-guard");
    Long cut = appendClosedTurn(fixture.sessionId(), fixture.threadId());
    List<HarnessUserMessageContentDTO> contents = List.of(new TextDTO("pending"));
    when(workspaceVersions.isPending(fixture.threadId())).thenReturn(true);
    DomainException currentPending =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Current", cut, null, fixture.agent(), contents, false)));
    assertEquals("TURN_BUSY", currentPending.reason());
    verify(hostWorkspace, never()).snapshot(any(), any());

    DomainException fallbackPending =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    UUID.randomUUID(),
                    new ChatSpaceBranchCreateDTO(
                        "Fallback", null, cut, fixture.agent(), contents, true)));
    assertEquals("TURN_BUSY", fallbackPending.reason());
    verify(hostWorkspace, never()).snapshot(any(), any());

    when(workspaceVersions.isPending(fixture.threadId())).thenReturn(false);
    when(hostWorkspace.snapshot(any(), any())).thenReturn("e".repeat(40));
    doAnswer(
            call -> {
              when(workspaceVersions.isPending(fixture.threadId())).thenReturn(true);
              HostWorkspace.Target target = call.getArgument(0);
              return new HostWorkspace.Checkout(
                  "/managed/" + target.sessionId() + "/" + target.threadId(), "e".repeat(40));
            })
        .when(hostWorkspace)
        .fork(any(), any());
    UUID racedKey = UUID.randomUUID();
    DomainException racedPending =
        assertThrows(
            DomainException.class,
            () ->
                sessionCreation.branch(
                    fixture.actor(),
                    fixture.space(),
                    fixture.threadId(),
                    racedKey,
                    new ChatSpaceBranchCreateDTO(
                        "RacedPending", null, cut, fixture.agent(), contents, true)));
    assertEquals("TURN_BUSY", racedPending.reason());
    var target = ArgumentCaptor.forClass(HostWorkspace.Target.class);
    verify(hostWorkspace).fork(target.capture(), any());
    assertTrue(harness().findThreadState(target.getValue().threadId()).isEmpty());
  }

  private void stubSessionAcceptance() {
    doAnswer(
            invocation ->
                harness()
                    .createSession(
                        invocation.getArgument(0),
                        invocation.getArgument(1),
                        invocation.getArgument(2),
                        invocation.getArgument(3),
                        invocation.getArgument(4),
                        invocation.getArgument(5),
                        AcceptancePreflight.IDENTITY))
        .when(acceptance)
        .createSession(any(), any(), any(), any(), any(), any(), any(), any());
  }

  private void stubBranchPreparation() {
    var selection = mock(TurnPreparation.Selection.class);
    var prepared = mock(TurnPreparation.Prepared.class);
    when(turnPreparation.select(any(), any(), any(), any(), any(), any())).thenReturn(selection);
    when(turnPreparation.prepare(any(), any())).thenReturn(prepared);
    when(turnPreparation.freeze(any(), any())).thenReturn("{}");
  }

  private Long appendClosedTurn(Long sessionId, Long threadId) {
    Long cut = nextId();
    Long start = nextId();
    harnessStore()
        .transaction(
            tx -> {
              var thread = tx.threads().lock(threadId).orElseThrow();
              var now = tx.now();
              tx.entries()
                  .insert(
                      new Entry(
                          start,
                          sessionId,
                          thread.headEntryId(),
                          new TurnStartPayload(
                              TurnStartReason.INPUT, branchSettings(nextId()), threadId),
                          now));
              tx.entries()
                  .insert(
                      new Entry(
                          cut,
                          sessionId,
                          start,
                          new TurnEndPayload(
                              start, TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED),
                          now));
              tx.threads().update(thread.advanceHead(cut, now));
              return null;
            });
    return cut;
  }

  private void assertSessionRequired(ChatSpaceSessionCreateDTO request) {
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "session",
        () -> sessionCreation.create(nextId(), nextId(), UUID.randomUUID(), request));
  }

  private void assertBranchInvalid(ChatSpaceBranchCreateDTO request) {
    assertDomainFailure(
        DomainErrorCode.VALIDATION,
        "branch",
        () -> sessionCreation.branch(nextId(), nextId(), nextId(), UUID.randomUUID(), request));
  }

  private static BranchSettings branchSettings(Long agent) {
    return new BranchSettings(agent, BuiltinExecution.of(nextId(), null));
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
    Long actor = user("default-race", false);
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
          List.of("ROOT", "TRASH"),
          jdbc.sql("select kind from chat_space_group where space_id=:space order by kind")
              .param("space", a.getFirst().id())
              .query(String.class)
              .list());
      assertEquals(
          "DEFAULT_SPACE",
          assertThrows(
                  DomainException.class,
                  () -> spaces.setArchived(actor, a.getFirst().id(), 0, true))
              .reason());
      assertEquals(
          "OWNER",
          jdbc.sql("select role from chat_space_member where space_id=:space and user_id=:user")
              .param("space", a.getFirst().id())
              .param("user", actor)
              .query(String.class)
              .single());
    }
  }

  /** Each departure checks ownership after acquiring the same exclusive space lock. */
  @Test
  void simultaneousOwnerDeparturesCannotRemoveBothOwners() throws Exception {
    Long firstOwner = user("owner-race-a", false);
    Long secondOwner = user("owner-race-b", false);
    Long space = spaces.create(firstOwner, "Owners").id();
    spaces.putMember(firstOwner, space, secondOwner, Role.OWNER);
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Boolean> first = pool.submit(() -> departAfter(barrier, firstOwner, space));
      Future<Boolean> second = pool.submit(() -> departAfter(barrier, secondOwner, space));
      assertTrue(first.get(20, TimeUnit.SECONDS) ^ second.get(20, TimeUnit.SECONDS));
    }
    assertEquals(
        1,
        jdbc.sql("select count(*) from chat_space_member where space_id=:space and role='OWNER'")
            .param("space", space)
            .query(Long.class)
            .single());
  }

  /** Studio role does not grant entry or owner powers in a ChatSpace. */
  @Test
  void studioAdminHasNoSpacePrivilegeAndDisabledActorIsDenied() {
    Long owner = user("role-owner", false);
    Long admin = user("role-admin", false, "ADMIN");
    Long disabled = user("role-disabled", true);
    Long space = spaces.create(owner, "Private").id();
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

  @Test
  void tempUploadRequiresActiveSpaceAndUsableEnvironment() {
    Long owner = user("upload-owner", false);
    Long member = user("upload-member", false);
    Long space = spaces.create(owner, "Uploads").id();
    Long env = environment(owner, "upload");
    assertFalse(access.canUploadTemp(member, env, space));
    spaces.putMember(owner, space, member, Role.MEMBER);
    assertFalse(access.canUploadTemp(member, env, space));
    shares.share(owner, space, AssetKind.ENVIRONMENT, env);
    assertTrue(access.canUploadTemp(member, env, space));
    spaces.setArchived(owner, space, 0, true);
    assertTrue(access.canUseEnv(member, env, space));
    assertFalse(access.canUploadTemp(member, env, space));
    assertFalse(access.canUploadTemp(owner, env, space));
  }

  /** Membership alone does not confer personal or shared-asset access. */
  @Test
  void assetsAreUsableOnlyByOwnerOrMemberThroughActiveShare() {
    Long owner = user("asset-owner", false);
    Long member = user("asset-member", false);
    Long space = spaces.create(owner, "Assets").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    Long env = environment(owner, "active");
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
    Long owner = user("lock-owner", false);
    Long member = user("lock-member", false);
    Long space = spaces.create(owner, "Locking").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    Long env = environment(owner, "lock-env");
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
                  "select exists(select 1 from chat_space_environment where space_id=:space and environment_id=:env)")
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
    Long owner = user("revoke-owner", false);
    Long departing = user("revoke-member", false);
    Long space = spaces.create(owner, "Revocation").id();
    spaces.putMember(owner, space, departing, Role.MEMBER);
    Long env = environment(departing, "revoke-env");
    Long agent = agent(departing, "revoke-agent");
    shares.share(departing, space, AssetKind.ENVIRONMENT, env);
    shares.share(departing, space, AssetKind.AGENT, agent);
    Long schedule = nextId();
    jdbc.sql(
            """
        insert into chat_space_schedule (id,space_id,title,message,enabled,trigger,time_zone,owner_user_id,
          target_kind,agent_id,environment_id,workspace_mode,cwd)
        values (:id,:space,'schedule','message',true,'{}'::jsonb,'UTC',:owner,'NEW_SESSION',:agent,:env,'EXISTING','/work')
        """)
        .param("id", schedule)
        .param("space", space)
        .param("owner", owner)
        .param("agent", agent)
        .param("env", env)
        .update();
    Long run = nextId();
    jdbc.sql(
            """
        insert into chat_space_schedule_run (id,schedule_id,actor_user_id,occurrence_key,scheduled_at,outcome)
        values (:id,:schedule,:actor,'fixture',current_timestamp,'SKIPPED')
        """)
        .param("id", run)
        .param("schedule", schedule)
        .param("actor", owner)
        .update();
    jdbc.sql(
            "insert into durable_work(target_kind,target_id,available_at,wake_version) values ('SCHEDULE',:id,current_timestamp,1)")
        .param("id", schedule)
        .update();

    spaces.removeMember(owner, space, departing);

    assertEquals(
        0L,
        jdbc.sql(
                "select count(*) from chat_space_environment where space_id=:space and shared_by_user_id=:user")
            .param("space", space)
            .param("user", departing)
            .query(Long.class)
            .single());
    assertEquals(
        0L,
        jdbc.sql(
                "select count(*) from chat_space_agent where space_id=:space and shared_by_user_id=:user")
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
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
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
    checkAssetRevocations(true);
  }

  @Test
  void reconcilesDeletedAssetsAfterLostCallbacks() throws Exception {
    checkAssetRevocations(false);
  }

  private ChatSpaceAssetReconciliation reconciliation(SpaceDirectoryInputs assets) {
    return new ChatSpaceAssetReconciliation(
        jdbc,
        assets,
        context.getBean(ChatSpaceRevocations.class),
        mock(ScheduledExecutorService.class));
  }

  @Test
  void reconciliationCanPageByIdWithoutScanningDisabledSchedules() {
    assertTrue(
        jdbc.sql(
                """
                select exists (
                  select 1 from pg_index i
                  where i.indrelid = 'chat_space_schedule'::regclass
                    and i.indisvalid and pg_get_expr(i.indpred, i.indrelid) = 'enabled'
                    and pg_get_indexdef(i.indexrelid, 1, false) = 'id'
                )
                """)
            .query(Boolean.class)
            .single());
  }

  @Test
  void reconciliationTicksPagePastLiveSharesWrapAndStop() {
    Long owner = user("page-owner", false);
    Long space = spaces.create(owner, "Page rotation").id();
    var timer = mock(ScheduledExecutorService.class);
    var future = mock(ScheduledFuture.class);
    var tick = ArgumentCaptor.forClass(Runnable.class);
    doReturn(future)
        .when(timer)
        .scheduleWithFixedDelay(any(), eq(1L), eq(1L), eq(TimeUnit.MINUTES));
    var assets = spy(new SpaceDirectoryInputs(jdbc));
    var worker =
        new ChatSpaceAssetReconciliation(
            jdbc, assets, context.getBean(ChatSpaceRevocations.class), timer);
    worker.start();
    worker.start();
    verify(timer).scheduleWithFixedDelay(tick.capture(), eq(1L), eq(1L), eq(TimeUnit.MINUTES));
    // Keep the low-ID page local to this transaction in the shared test container.
    context
        .getBean(TransactionTemplate.class)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbc.sql(
                      """
          insert into environment(id,owner_user_id,name,config)
          select id,:owner,'page-' || id,'{}' from generate_series(10000,10128) id
          """)
                  .param("owner", owner)
                  .update();
              jdbc.sql(
                      """
          insert into chat_space_environment(space_id, environment_id, shared_by_user_id)
          select :space,id,:owner from generate_series(10000,10128) id
          """)
                  .param("owner", owner)
                  .param("space", space)
                  .update();
              var sharesLeft =
                  jdbc.sql("select count(*) from chat_space_environment where space_id=:space")
                      .param("space", space)
                      .query(Long.class);
              jdbc.sql("update environment set deleted_at=current_timestamp where id=10128")
                  .update();
              tick.getValue().run();
              assertEquals(129L, sharesLeft.single());
              jdbc.sql("update environment set deleted_at=current_timestamp where id=10000")
                  .update();
              tick.getValue().run();
              assertEquals(128L, sharesLeft.single());
              assertEquals(
                  10000L,
                  jdbc.sql(
                          "select min(environment_id) from chat_space_environment where space_id=:space")
                      .param("space", space)
                      .query(Long.class)
                      .single());
              tick.getValue().run();
              assertEquals(127L, sharesLeft.single());
              worker.stop();
              worker.stop();
              verify(future).cancel(false);
              clearInvocations(assets);
              jdbc.sql("update environment set deleted_at=current_timestamp where id=10001")
                  .update();
              tick.getValue().run();
              verifyNoInteractions(assets);
              assertEquals(127L, sharesLeft.single());
            });
  }

  @Test
  void reconcilesUnsharedSessionEnvironmentOnce() throws Exception {
    Long owner = user("session-owner", false);
    Long space = spaces.create(owner, "Session dependency").id();
    Long env = environment(owner, "session-env");
    Long agent = agent(owner, "session-agent");
    Long session = nextId();
    Long thread = nextId();
    seedHarnessRoot(session, nextId(), thread, branchSettings(agent));
    insertSessionPlacement(space, owner, env, session, 0);
    Long schedule = nextId();
    jdbc.sql(
            """
        insert into chat_space_schedule (id,space_id,title,message,enabled,trigger,time_zone,owner_user_id,
          target_kind,agent_id,session_id,thread_id)
        values (:id,:space,'schedule','message',true,'{}','UTC',:owner,'CONTINUE',:agent,:session,:thread)
        """)
        .param("id", schedule)
        .param("space", space)
        .param("owner", owner)
        .param("agent", agent)
        .param("session", session)
        .param("thread", thread)
        .update();
    jdbc.sql("update environment set deleted_at=current_timestamp where id=:id")
        .param("id", env)
        .update();
    // Both workers must have observed the same deletion before either transaction cleans it.
    var barrier = new CyclicBarrier(2);
    var assets = spy(new SpaceDirectoryInputs(jdbc));
    doAnswer(
            call -> {
              Object deleted = call.callRealMethod();
              assertTrue(
                  ((List<?>) deleted).contains(new SpaceDirectoryInputs.DeletedAsset(env, owner)));
              barrier.await(10, TimeUnit.SECONDS);
              return deleted;
            })
        .when(assets)
        .deletedAssets(eq(AssetType.ENVIRONMENT), any());
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = pool.submit(reconciliation(assets)::sweep);
      var second = pool.submit(reconciliation(assets)::sweep);
      first.get(20, TimeUnit.SECONDS);
      second.get(20, TimeUnit.SECONDS);
    }
    verify(assets, times(2)).deletedAssets(eq(AssetType.ENVIRONMENT), any());
    var reconciliation = reconciliation(context.getBean(SpaceDirectoryInputs.class));
    assertFalse(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", schedule)
            .query(Boolean.class)
            .single());
    reconciliation.sweep();
    // A stale page from another node must also be harmless.
    context
        .getBean(ChatSpaceRevocations.class)
        .reconcileAsset(
            new PlatformAccessRevokedEvent.AssetUnavailable(AssetType.ENVIRONMENT, env, owner));
    verify(context.getBean(NotificationBus.class))
        .publish("chat_space_access", "delete:environment:" + env);
    assertEquals(
        2L,
        jdbc.sql("select version from chat_space_schedule where id=:id")
            .param("id", schedule)
            .query(Long.class)
            .single());
  }

  private void checkAssetRevocations(boolean deliver) throws Exception {
    Long assetOwner = user("revoke-owner", false);
    Long actor = user("revoke-actor", false);
    Long space = spaces.create(assetOwner, "Transactional revocation").id();
    spaces.putMember(assetOwner, space, actor, Role.MEMBER);
    Long env = environment(assetOwner, "transactional-revoke-env");
    Long actorEnvironment = environment(actor, "transactional-actor-env");
    Long agent = agent(assetOwner, "transactional-revoke-agent");
    shares.share(assetOwner, space, AssetKind.ENVIRONMENT, env);
    shares.share(assetOwner, space, AssetKind.AGENT, agent);

    Long archivedSchedule = nextId();
    Long disabledSchedule = nextId();
    for (Long schedule : List.of(archivedSchedule, disabledSchedule)) {
      jdbc.sql(
              """
          insert into chat_space_schedule (id,space_id,title,message,enabled,trigger,time_zone,owner_user_id,
            target_kind,agent_id,environment_id,workspace_mode,cwd)
          values (:id,:space,'schedule','message',true,'{"type":"REPEAT","frequency":"DAILY","localDate":null,"time":"09:00","weekday":null,"minute":null,"cron":null,"catchUpMinutes":10}'::jsonb,'UTC',:actor,'NEW_SESSION',:agent,:env,'EXISTING','/work')
          """)
          .param("id", schedule)
          .param("space", space)
          .param("actor", actor)
          .param("agent", agent)
          .param("env", schedule.equals(archivedSchedule) ? env : actorEnvironment)
          .update();
      jdbc.sql(
              "insert into durable_work(target_kind,target_id,available_at,wake_version) values ('SCHEDULE',:id,current_timestamp,1)")
          .param("id", schedule)
          .update();
    }
    Long run = nextId();
    jdbc.sql(
            "insert into chat_space_schedule_run (id,schedule_id,actor_user_id,occurrence_key,scheduled_at,outcome)"
                + " values (:id,:schedule,:actor,'preserved',current_timestamp,'SKIPPED')")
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
          if (deliver) {
            context.publishEvent(
                new PlatformAccessRevokedEvent.AssetUnavailable(
                    AssetType.ENVIRONMENT, env, assetOwner));
          }
        });
    awaitPostCommit();
    assertTrue(context.getBeansOfType(ChatSpaceAssetReconciliation.class).isEmpty());
    var reconciliation = reconciliation(context.getBean(SpaceDirectoryInputs.class));
    if (!deliver) {
      reconciliation.sweep();
    }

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
                "select count(*) from durable_work where target_kind='SCHEDULE' and target_id in (:ids)")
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
    reconciliation.sweep();
    assertTrue(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", disabledSchedule)
            .query(Boolean.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
            .param("id", disabledSchedule)
            .query(Long.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from chat_space_agent where space_id=:space and agent_id=:agent")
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
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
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
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
            .param("id", archivedSchedule)
            .query(Long.class)
            .single());

    NotificationBus notifications = context.getBean(NotificationBus.class);
    reset(notifications);
    transactions.executeWithoutResult(
        status ->
            context.publishEvent(new AgentDelegationRemoved(assetOwner, agent, List.of(nextId()))));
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
          if (deliver) {
            context.publishEvent(
                new PlatformAccessRevokedEvent.AssetUnavailable(
                    AssetType.AGENT, agent, assetOwner));
          }
        });
    awaitPostCommit();
    if (!deliver) {
      reconciliation.sweep();
    }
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
    Long owner = user("archive-ro-owner", false);
    Long space = spaces.create(owner, "Archive RO").id();
    Long env = environment(owner, "archive-ro-env");
    Long agent = agent(owner, "archive-ro-agent");
    Long scheduleId = nextId();
    jdbc.sql(
            """
        insert into chat_space_schedule (id,space_id,title,message,enabled,trigger,time_zone,owner_user_id,
          target_kind,agent_id,environment_id,workspace_mode,cwd)
        values (:id,:space,'daily','ping',true,'{"type":"REPEAT","frequency":"DAILY","localDate":null,"time":"09:00","weekday":null,"minute":null,"cron":null,"catchUpMinutes":10}'::jsonb,'UTC',:owner,'NEW_SESSION',:agent,:env,'EXISTING','/work')
        """)
        .param("id", scheduleId)
        .param("space", space)
        .param("owner", owner)
        .param("agent", agent)
        .param("env", env)
        .update();
    jdbc.sql(
            "insert into durable_work(target_kind,target_id,available_at,wake_version) values ('SCHEDULE',:id,current_timestamp,1)")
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
                        owner, space, new ChatSpaceDirectory.CreateGroup(null, "Folder")))
            .reason());
    assertTrue(
        jdbc.sql("select enabled from chat_space_schedule where id=:id")
            .param("id", scheduleId)
            .query(Boolean.class)
            .single());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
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
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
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
        jdbc.sql("select count(*) from durable_work where target_kind='SCHEDULE' and target_id=:id")
            .param("id", scheduleId)
            .query(Long.class)
            .single());
  }

  /** Session metadata CAS and rejected deep deletion must leave the placement intact. */
  @Test
  void sessionMutationsUseTreeCasAndRejectUnsettledExecution() {
    Long actor = user("session-owner", false);
    Long space = spaces.create(actor, "Sessions").id();
    Long environment = environment(actor, "session-environment");
    Long agent = agent(actor, "session-agent");
    Long session = nextId();
    Long head = nextId();
    Long thread = nextId();
    var settings = branchSettings(agent);
    seedHarnessRoot(session, head, thread, settings);
    insertSessionPlacement(space, actor, environment, session, 0);
    jdbc.sql("update harness_session set title = 'Test' where id = :id")
        .param("id", session)
        .update();
    var sessions = context.getBean(ChatSpaceSessions.class);
    sessions.rename(actor, space, new ChatSpaceDirectory.Rename(session, "Renamed", "Test"));
    assertEquals(
        "Renamed",
        harnessStore().transaction(tx -> tx.sessions().find(session).orElseThrow().name()));
    assertThrows(
        DomainException.class,
        () ->
            sessions.rename(actor, space, new ChatSpaceDirectory.Rename(session, "Stale", "Test")));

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
                      null,
                      message("queued"),
                      new TurnIdentity.AgentRef(agent, actor, "builtin"),
                      grant.placement(),
                      grant.spaceId()),
                  AcceptancePreflight.IDENTITY);
        });
    var busy =
        assertThrows(
            DomainException.class,
            () -> sessions.remove(actor, space, new ChatSpaceSessions.Remove(session, null)));
    assertEquals("EXECUTION_NOT_SETTLED", busy.reason());
    assertEquals("/pinned", directory.list(actor, space).sessions().getFirst().cwd());
  }

  /** Deep Session deletion removes placements for its closure, including an unplaced child. */
  @Test
  void sessionDeletionRemovesPlacedAndUnplacedDescendantSessions() {
    Long actor = user("session-closure-owner", false);
    Long space = spaces.create(actor, "Session closure").id();
    Long environment = environment(actor, "session-closure-environment");
    var settings = branchSettings(nextId());
    Long rootSession = nextId();
    Long rootEntry = nextId();
    Long rootThread = nextId();
    seedHarnessRoot(rootSession, rootEntry, rootThread, settings);
    Long placedChildSession = nextId();
    seedHarnessSubagent(placedChildSession, rootThread, settings);
    Long unplacedChildSession = nextId();
    seedHarnessSubagent(unplacedChildSession, rootThread, settings);
    Long siblingSession = nextId();
    seedHarnessRoot(siblingSession, nextId(), nextId(), settings);

    insertSessionPlacement(space, actor, environment, rootSession, 0);
    insertSessionPlacement(space, actor, environment, placedChildSession, 1);
    insertSessionPlacement(space, actor, environment, siblingSession, 2);

    var sessions = context.getBean(ChatSpaceSessions.class);
    var remove = new ChatSpaceSessions.Remove(rootSession, null);
    assertEquals(
        "SESSION_DELETION_SCOPE",
        assertThrows(DomainException.class, () -> sessions.remove(actor, space, remove)).reason());
    Long trash = ChatSpaceGroups.trash(jdbc, space);
    jdbc.sql("update chat_space_session set group_id = :trash where session_id = :session")
        .param("trash", trash)
        .param("session", rootSession)
        .update();
    assertEquals(
        "SESSION_DELETION_SCOPE",
        assertThrows(DomainException.class, () -> sessions.prepareDelete(actor, space, rootSession))
            .reason());
    jdbc.sql("update chat_space_session set group_id = :trash where session_id = :session")
        .param("trash", trash)
        .param("session", placedChildSession)
        .update();
    jdbc.sql("update chat_space_session set position = 0 where session_id = :session")
        .param("session", siblingSession)
        .update();
    var preview = sessions.prepareDelete(actor, space, rootSession);
    assertEquals(
        Set.of(rootSession, placedChildSession, unplacedChildSession),
        preview.sessions().stream()
            .map(HarnessPlacementQuery.SessionTitle::id)
            .collect(Collectors.toSet()));
    sessions.deletePermanently(
        actor, space, new ChatSpaceSessions.ConfirmedDelete(rootSession, preview.confirmation()));

    assertFalse(hasSession(rootSession));
    assertFalse(hasSession(placedChildSession));
    assertFalse(hasSession(unplacedChildSession));
    assertTrue(hasSession(siblingSession));
    assertEquals(
        List.of(siblingSession),
        jdbc.sql(
                "select session_id from chat_space_session where space_id=:space order by position")
            .param("space", space)
            .query(Long.class)
            .list());
    assertEquals(
        0,
        jdbc.sql(
                "select position from chat_space_session where space_id=:space and session_id=:session")
            .param("space", space)
            .param("session", siblingSession)
            .query(Integer.class)
            .single());
  }

  /** Revocation waits for admission, then stops the queued turn of a surviving borrower. */
  @Test
  void memberRemovalStopsQueuedTurnAuthorizedByRemovedMembersSharedAgent() throws Exception {
    Long spaceOwner = user("revocation-space-owner", false);
    Long removedMember = user("revocation-asset-owner", false);
    Long survivingMember = user("revocation-turn-actor", false);
    Long space = spaces.create(spaceOwner, "Revocation").id();
    spaces.putMember(spaceOwner, space, removedMember, Role.MEMBER);
    spaces.putMember(spaceOwner, space, survivingMember, Role.MEMBER);

    Long agent = agent(removedMember, "revoked-agent");
    Long environment = environment(removedMember, "revoked-environment");
    shares.share(removedMember, space, AssetKind.AGENT, agent);
    shares.share(removedMember, space, AssetKind.ENVIRONMENT, environment);

    BranchSettings settings = branchSettings(agent);
    Long sessionId = nextId();
    Long rootEntryId = nextId();
    Long rootThreadId = nextId();
    seedHarnessRoot(sessionId, rootEntryId, rootThreadId, settings);
    jdbc.sql(
            """
            insert into chat_space_session
              (workspace_mode, space_id, group_id, position, session_id, environment_id, cwd, created_by_user_id)
            values ('EXISTING',:space, :root, 0, :session, :environment, '/immutable-placement', :creator)
            """)
        .param("space", space)
        .param("root", ChatSpaceGroups.root(jdbc, space))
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
                            new TurnIdentity.Placement(
                                environment, removedMember, "/immutable-placement"),
                            grant.placement());
                        var snapshot = new TurnIdentity.AgentRef(agent, removedMember, "builtin");
                        var receipt =
                            harness()
                                .submitTurn(
                                    new TurnCommand.Start(
                                        rootThreadId,
                                        survivingMember,
                                        explicitTurnKey,
                                        rootEntryId,
                                        null,
                                        message("queued explicit turn"),
                                        snapshot,
                                        grant.placement(),
                                        grant.spaceId()),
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
                      ((StopPayload) history.head().payload()).reason());
                  assertEquals(history.head().id(), receipt.stopBoundaryEntryId());
                  assertEquals(
                      0, storeTx.entries().loadPathMetrics(history.head().id()).turnCount());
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
  void directoryOrdersSiblingsRejectsCyclesAndStaleParentsAndPreservesSessionBindings() {
    Long owner = user("directory-owner", false);
    Long member = user("directory-member", false);
    Long space = spaces.create(owner, "Directory").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    var first =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "First"));
    var second =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Second"));
    var child =
        directory.createGroup(
            owner, space, new ChatSpaceDirectory.CreateGroup(first.id(), "Child"));
    assertEquals(
        List.of(first.id(), second.id()),
        directory.list(member, space).groups().stream()
            .filter(group -> group.parentId() == null)
            .map(ChatSpaceDirectory.Group::id)
            .toList());
    DomainException cycle =
        assertThrows(
            DomainException.class,
            () ->
                directory.moveGroup(
                    owner,
                    space,
                    new ChatSpaceDirectory.Move(first.id(), child.id(), null, null, null)));
    assertEquals("GROUP_CYCLE", cycle.reason());
    assertEquals(first.id(), directory.list(owner, space).groups().getFirst().id());
    directory.moveGroup(
        owner, space, new ChatSpaceDirectory.Move(second.id(), null, null, first.id(), null));
    assertEquals(
        List.of(
            new ChatSpaceDirectory.Group(second.id(), null, "Second", 0),
            new ChatSpaceDirectory.Group(first.id(), null, "First", 1)),
        directory.list(member, space).groups().stream()
            .filter(group -> group.parentId() == null)
            .toList());

    Long session = nextId();
    Long env = environment(owner, "directory-env");
    jdbc.sql(
            "insert into harness_session(id,title,created_at) values (:id,'Session',current_timestamp)")
        .param("id", session)
        .update();
    jdbc.sql(
            """
        insert into chat_space_session(workspace_mode, space_id,group_id,position,session_id,environment_id,cwd,created_by_user_id)
        values ('EXISTING',:space,:group,0,:session,:env,'/preserved',:owner)
        """)
        .param("space", space)
        .param("group", first.id())
        .param("session", session)
        .param("env", env)
        .param("owner", owner)
        .update();
    var original = access.visiblePlacement(member, session).orElseThrow();
    assertEquals(env, original.environmentId());
    assertEquals("/preserved", original.cwd());
    assertFalse(access.canUseEnv(member, env, space));
    directory.moveSession(
        owner, space, new ChatSpaceDirectory.Move(session, second.id(), first.id(), null, null));
    assertEquals(second.id(), directory.list(member, space).sessions().getFirst().groupId());
    assertEquals(original, access.visiblePlacement(member, session).orElseThrow());

    directory.moveGroup(
        owner, space, new ChatSpaceDirectory.Move(second.id(), first.id(), null, null, child.id()));
    assertEquals(
        List.of(
            new ChatSpaceDirectory.Group(first.id(), null, "First", 0),
            new ChatSpaceDirectory.Group(child.id(), first.id(), "Child", 0),
            new ChatSpaceDirectory.Group(second.id(), first.id(), "Second", 1)),
        directory.list(member, space).groups());
  }

  /** Dragging to either end or across groups rewrites complete, zero-based sibling sequences. */
  @Test
  void directoryMovesSessionsToEitherEndAndCompactsBothGroups() {
    Long owner = user("session-order-owner", false);
    Long space = spaces.create(owner, "Session order").id();
    var group =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Group"));
    Long groupId = group.id();
    Long env = environment(owner, "order-env");
    Long a = placeSession(space, owner, env, null, 0);
    Long b = placeSession(space, owner, env, null, 1);
    Long c = placeSession(space, owner, env, null, 2);
    Long d = placeSession(space, owner, env, groupId, 0);

    directory.moveSession(owner, space, new ChatSpaceDirectory.Move(c, null, null, a, null));
    assertEquals(
        List.of(Map.entry(c, 0), Map.entry(a, 1), Map.entry(b, 2)),
        sessionPositions(directory.list(owner, space), null));
    directory.moveSession(owner, space, new ChatSpaceDirectory.Move(c, null, null, null, b));
    assertEquals(
        List.of(Map.entry(a, 0), Map.entry(b, 1), Map.entry(c, 2)),
        sessionPositions(directory.list(owner, space), null));

    directory.moveSession(owner, space, new ChatSpaceDirectory.Move(a, groupId, null, null, d));
    var tree = directory.list(owner, space);
    assertEquals(List.of(Map.entry(b, 0), Map.entry(c, 1)), sessionPositions(tree, null));
    assertEquals(List.of(Map.entry(d, 0), Map.entry(a, 1)), sessionPositions(tree, groupId));

    var stale =
        assertThrows(
            DomainException.class,
            () ->
                directory.moveSession(
                    owner, space, new ChatSpaceDirectory.Move(a, null, null, null, null)));
    assertEquals("DIRECTORY_CHANGED", stale.reason());
    assertEquals(tree, directory.list(owner, space));
  }

  @Test
  void directoryRejectsConcurrentlyFormedCycleAcrossDisjointParents() throws Exception {
    Long owner = user("cycle-owner", false);
    Long member = user("cycle-member", false);
    Long space = spaces.create(owner, "Cycle").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    Long p =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "P")).id();
    Long q =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Q")).id();
    Long a = directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(p, "A")).id();
    Long b = directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(a, "B")).id();
    Long c = directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(q, "C")).id();
    Long d = directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(c, "D")).id();
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first =
          pool.submit(
              () ->
                  attemptDirectoryMove(
                      barrier, owner, space, new ChatSpaceDirectory.Move(a, d, p, null, null)));
      var second =
          pool.submit(
              () ->
                  attemptDirectoryMove(
                      barrier, member, space, new ChatSpaceDirectory.Move(c, b, q, null, null)));
      assertEquals(
          Set.of("moved", "GROUP_CYCLE"),
          Set.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)));
    }
  }

  private String attemptDirectoryMove(
      CyclicBarrier barrier, Long actor, Long space, ChatSpaceDirectory.Move command)
      throws Exception {
    barrier.await(5, TimeUnit.SECONDS);
    try {
      directory.moveGroup(actor, space, command);
      return "moved";
    } catch (DomainException rejected) {
      return rejected.reason();
    }
  }

  @Test
  void trashListIsOwnerOnlyAndRestoreKeepsTheOriginalPlacementIdentity() {
    Long owner = user("trash-owner", false);
    Long member = user("trash-member", false, "ADMIN");
    Long space = spaces.create(owner, "Trash").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    Long target =
        directory
            .createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Target"))
            .id();
    Long env = environment(owner, "trash-env");
    Long existing = placeSession(space, owner, env, target, 0);
    Long first = placeSession(space, owner, env, null, 0);
    Long second = placeSession(space, owner, env, null, 1);
    var sessions = context.getBean(ChatSpaceSessions.class);
    sessions.remove(member, space, new ChatSpaceSessions.Remove(first, null));
    sessions.remove(member, space, new ChatSpaceSessions.Remove(second, null));
    assertEquals(
        List.of(first, second),
        sessions.trash(owner, space, null, 20).stream()
            .map(ChatSpaceSessions.TrashItem::sessionId)
            .toList());
    assertEquals(second, sessions.trash(owner, space, first, 1).getFirst().sessionId());
    assertEquals(
        "CHAT_SPACE_OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> sessions.trash(member, space, null, 20))
            .reason());
    var restore = new ChatSpaceSessions.Restore(first, target);
    assertEquals(
        "CHAT_SPACE_OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> sessions.restore(member, space, restore))
            .reason());
    assertTrue(access.visiblePlacement(owner, first).isEmpty());
    assertEquals(
        List.of(Map.entry(existing, 0)), sessionPositions(directory.list(owner, space), target));
    var stale = sessions.prepareDelete(owner, space, first);
    sessions.restore(owner, space, restore);
    assertEquals(
        List.of(Map.entry(existing, 0), Map.entry(first, 1)),
        sessionPositions(directory.list(owner, space), target));
    assertEquals(second, sessions.trash(owner, space, null, 20).getFirst().sessionId());
    assertEquals(0, sessions.trash(owner, space, null, 20).getFirst().position());
    assertTrue(access.visiblePlacement(owner, first).isPresent());
    assertThrows(DomainException.class, () -> sessions.restore(owner, space, restore));
    sessions.remove(member, space, new ChatSpaceSessions.Remove(first, target));
    assertEquals(
        "TRASH_CONFIRMATION_REQUIRED",
        assertThrows(
                DomainException.class,
                () ->
                    sessions.deletePermanently(
                        owner,
                        space,
                        new ChatSpaceSessions.ConfirmedDelete(first, stale.confirmation())))
            .reason());
    assertTrue(hasSession(first));
  }

  @Test
  void trashConfirmationRejectsChangedTitleAndOwnerDemotion() {
    Long owner = user("confirmation-owner", false);
    Long other = user("confirmation-other", false);
    Long space = spaces.create(owner, "Confirmation").id();
    spaces.putMember(owner, space, other, Role.OWNER);
    Long session = placeSession(space, owner, environment(owner, "confirmation-env"), null, 0);
    var sessions = context.getBean(ChatSpaceSessions.class);
    sessions.remove(owner, space, new ChatSpaceSessions.Remove(session, null));
    var preview = sessions.prepareDelete(owner, space, session);
    var initial = new ChatSpaceSessions.ConfirmedDelete(session, preview.confirmation());
    assertEquals(
        "TRASH_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> sessions.deletePermanently(other, space, initial))
            .reason());
    jdbc.sql("update harness_session set title = 'Changed' where id = :id")
        .param("id", session)
        .update();
    assertEquals(
        "TRASH_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> sessions.deletePermanently(owner, space, initial))
            .reason());
    var next =
        new ChatSpaceSessions.ConfirmedDelete(
            session, sessions.prepareDelete(owner, space, session).confirmation());
    spaces.putMember(other, space, owner, Role.MEMBER);
    assertEquals(
        "CHAT_SPACE_OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> sessions.deletePermanently(owner, space, next))
            .reason());
    spaces.putMember(other, space, owner, Role.OWNER);
    assertEquals(
        "TRASH_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> sessions.deletePermanently(owner, space, next))
            .reason());
    assertTrue(hasSession(session));
  }

  private static List<Map.Entry<Long, Integer>> sessionPositions(
      ChatSpaceDirectory.Directory tree, @Nullable Long groupId) {
    return tree.sessions().stream()
        .filter(session -> Objects.equals(session.groupId(), groupId))
        .map(session -> Map.entry(session.id(), session.position()))
        .toList();
  }

  /** Rejected directory writes must preserve versions, paths, and existing session placement. */
  @Test
  void directoryRejectsInvalidNamesAndCrossSpaceTargetsWithoutMutation() {
    Long owner = user("directory-scope-owner", false);
    Long member = user("directory-scope-member", false);
    Long stranger = user("directory-stranger", false);
    Long space = spaces.create(owner, "Directory scope").id();
    Long foreignSpace = spaces.create(owner, "Foreign directory").id();
    spaces.putMember(owner, space, member, Role.MEMBER);

    var root =
        directory.createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Root"));
    directory.renameGroup(owner, space, new ChatSpaceDirectory.Rename(root.id(), "Root", "Root"));
    directory.renameGroup(
        owner, space, new ChatSpaceDirectory.Rename(root.id(), "Renamed root", "Root"));
    var child =
        directory.createGroup(
            member, space, new ChatSpaceDirectory.CreateGroup(root.id(), "Child"));
    var foreign =
        directory.createGroup(
            owner, foreignSpace, new ChatSpaceDirectory.CreateGroup(null, "Foreign"));

    for (String invalidName : List.of(" ", "bad\nname", "x".repeat(257))) {
      assertDomainFailure(
          DomainErrorCode.VALIDATION,
          "name",
          () ->
              directory.createGroup(
                  owner, space, new ChatSpaceDirectory.CreateGroup(null, invalidName)));
    }
    assertDomainFailure(
        DomainErrorCode.DUPLICATE,
        "chat-space-group",
        () ->
            directory.createGroup(
                owner, space, new ChatSpaceDirectory.CreateGroup(root.id(), "Child")));
    for (Executable foreignPath :
        List.<Executable>of(
            () ->
                directory.createGroup(
                    owner, space, new ChatSpaceDirectory.CreateGroup(foreign.id(), "Invalid")),
            () ->
                directory.moveGroup(
                    owner,
                    space,
                    new ChatSpaceDirectory.Move(
                        child.id(), foreign.id(), root.id(), null, null)))) {
      assertDomainFailure(DomainErrorCode.NOT_FOUND, "chat-space-group", foreignPath);
    }

    DomainException stale =
        assertDomainFailure(
            DomainErrorCode.CONFLICT,
            null,
            () ->
                directory.renameGroup(
                    owner, space, new ChatSpaceDirectory.Rename(root.id(), "Stale", "Root")));
    assertEquals("DIRECTORY_CHANGED", stale.reason());
    DomainException strangerDenied =
        assertDomainFailure(
            DomainErrorCode.NOT_FOUND,
            null,
            () ->
                directory.createGroup(
                    stranger, space, new ChatSpaceDirectory.CreateGroup(null, "Denied")));
    assertEquals("RESOURCE_NOT_FOUND", strangerDenied.reason());
    assertEquals(2, directory.list(owner, space).groups().size());

    DomainException parentNotEmpty =
        assertDomainFailure(
            DomainErrorCode.CONFLICT, null, () -> directory.deleteGroup(owner, space, root.id()));
    assertEquals("GROUP_NOT_EMPTY", parentNotEmpty.reason());

    Long placed = placeSession(space, owner, environment(owner, "scope-env"), child.id(), 0);
    DomainException childNotEmpty =
        assertDomainFailure(
            DomainErrorCode.CONFLICT, null, () -> directory.deleteGroup(owner, space, child.id()));
    assertEquals("GROUP_NOT_EMPTY", childNotEmpty.reason());
    assertDomainFailure(
        DomainErrorCode.NOT_FOUND,
        "chat-space-group",
        () ->
            directory.moveSession(
                owner,
                space,
                new ChatSpaceDirectory.Move(placed, foreign.id(), child.id(), null, null)));
    assertDomainFailure(
        DomainErrorCode.CONFLICT,
        null,
        () ->
            directory.moveSession(
                owner,
                space,
                new ChatSpaceDirectory.Move(placed, root.id(), child.id(), placed, null)));
    assertEquals(child.id(), directory.list(owner, space).sessions().getFirst().groupId());

    directory.moveSession(
        owner, space, new ChatSpaceDirectory.Move(placed, root.id(), child.id(), null, null));
    directory.deleteGroup(owner, space, child.id());
    assertEquals(root.id(), directory.list(member, space).groups().getFirst().id());
  }

  private static DomainException assertDomainFailure(
      DomainErrorCode code, @Nullable String resource, Executable operation) {
    DomainException failure = assertThrows(DomainException.class, operation);
    assertEquals(code, failure.code());
    assertEquals(resource, failure.resource());
    return failure;
  }

  private void seedHarnessSubagent(Long sessionId, Long parentThreadId, BranchSettings settings) {
    harnessStore()
        .transaction(
            storeTx -> {
              Instant now = storeTx.now();
              Long rootEntryId = nextId();
              Long threadId = nextId();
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
                          null,
                          "child",
                          parentThreadId,
                          null,
                          ThreadKind.SUBAGENT,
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

  private Long placeSession(
      Long space, Long owner, Long environment, @Nullable Long group, int position) {
    Long session = nextId();
    seedHarnessRoot(session, nextId(), nextId(), branchSettings(nextId()));
    insertSessionPlacement(space, owner, environment, session, position, group);
    return session;
  }

  private void insertSessionPlacement(
      Long space, Long actor, Long environment, Long session, int position) {
    insertSessionPlacement(space, actor, environment, session, position, null);
  }

  private void insertSessionPlacement(
      Long space, Long actor, Long environment, Long session, int position, @Nullable Long group) {
    jdbc.sql(
            """
        insert into chat_space_session
          (workspace_mode, space_id, position, session_id, environment_id, cwd, created_by_user_id, group_id)
        values ('EXISTING',:space, :position, :session, :environment, '/pinned', :actor, :group)
        """)
        .param("space", space)
        .param("group", ChatSpaceGroups.resolve(jdbc, space, group))
        .param("position", position)
        .param("session", session)
        .param("environment", environment)
        .param("actor", actor)
        .update();
  }

  private boolean hasSession(Long sessionId) {
    return harnessStore().transaction(tx -> tx.sessions().find(sessionId).isPresent());
  }

  private HarnessRuntime harness() {
    return context.getBean(HarnessRuntime.class);
  }

  private static AgentMessage message(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private void seedHarnessRoot(
      Long sessionId, Long rootEntryId, Long rootThreadId, BranchSettings settings) {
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

  private HarnessStore harnessStore() {
    return context.getBean(HarnessStore.class);
  }

  @Test
  void discoveryPagesDirectoryInPositionOrderAndShowsOnlyThePublicLocation() {
    Long owner = user("inspect-owner", false);
    Long member = user("inspect-member", false);
    Long space = spaces.create(owner, "Inspect").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    Long environment = environment(owner, "inspect-env");
    Long session = nextId();
    Long head = nextId();
    Long root = nextId();
    Long group = nextId();
    // Reverse fixture IDs relative to positions so listing by ID cannot pass as directory order.
    jdbc.sql(
            """
        insert into chat_space_group(id, space_id, parent_group_id, name, position)
        select 100 - n, :space, :parent, 'Group ' || n, n from generate_series(0, 99) n
        union all select :group, :space, :parent, 'Placed here', 100
        """)
        .param("space", space)
        .param("parent", ChatSpaceGroups.root(jdbc, space))
        .param("group", group)
        .update();
    seedHarnessRoot(session, head, root, branchSettings(nextId()));
    jdbc.sql("update harness_session set title = 'Session' where id = :session")
        .param("session", session)
        .update();
    jdbc.sql(
            """
        insert into chat_space_session(workspace_mode, space_id,group_id,position,session_id,environment_id,cwd,created_by_user_id)
        values ('EXISTING',:space,:group,0,:session,:environment,'/workspace/project',:owner)
        """)
        .param("space", space)
        .param("group", group)
        .param("session", session)
        .param("environment", environment)
        .param("owner", owner)
        .update();
    // Alternative shares the head Entry without an execution parent; Child has an execution parent.
    Long alternative = nextId();
    Long child = nextId();
    harnessStore()
        .transaction(
            storeTx -> {
              storeTx
                  .threads()
                  .insert(
                      new ThreadState(
                          alternative,
                          session,
                          null,
                          head,
                          "1".repeat(64),
                          "Alternative",
                          alternative,
                          null,
                          ThreadKind.USER,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0,
                          1,
                          0,
                          storeTx.now(),
                          storeTx.now()));
              return null;
            });
    harnessStore()
        .transaction(
            storeTx -> {
              storeTx
                  .threads()
                  .insert(
                      new ThreadState(
                          child,
                          session,
                          root,
                          head,
                          null,
                          "Child",
                          root,
                          null,
                          ThreadKind.SUBAGENT,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0,
                          1,
                          0,
                          storeTx.now(),
                          storeTx.now()));
              return null;
            });
    jdbc.sql(
            "update harness_thread set created_at = created_at + interval '1 second' where id = :id")
        .param("id", alternative)
        .update();
    var show = discoveryOperation("space.show");
    var list = discoveryOperation("space.list");
    var find = discoveryOperation("space.find");
    var info = discoveryOperation("space.info");
    var execution =
        new Execution(
            nextId(),
            member,
            session,
            session,
            root,
            space,
            environment,
            "/workspace/project",
            null);
    var json = new ObjectMapper();
    var overview = json.readTree(show.execute(admitted(execution, List.of())).getResultJson());
    assertEquals(space.toString(), overview.path("space").path("id").asText());
    assertEquals("/workspace/project", overview.path("workspace").path("cwd").asText());
    var topics = overview.path("space").path("collections").path("topics");
    assertEquals(91, topics.path("earlier").asInt());
    assertEquals(0, topics.path("more").asInt());
    assertEquals(10, topics.path("items").size());
    assertFalse(topics.path("items").get(0).has("children"));
    var currentGroup = topics.path("items").get(9);
    assertEquals(group.toString(), currentGroup.path("id").asText());
    var currentSession = currentGroup.path("children").path("items").get(0);
    assertEquals(session.toString(), currentSession.path("id").asText());
    assertEquals(2, currentSession.path("threadCount").asInt());
    var nearbyThreads = currentSession.path("children").path("items");
    assertEquals(2, nearbyThreads.size());
    assertTrue(nearbyThreads.get(0).path("current").asBoolean());
    assertEquals(root.toString(), nearbyThreads.get(0).path("id").asText());

    assertEquals(
        "{\"collections\":[\"topics\",\"agents\",\"environments\"]}",
        list.execute(admitted(execution, List.of())).getResultJson());
    var first =
        json.readTree(
            list.execute(admitted(execution, List.of("topics", "--limit", "100"))).getResultJson());
    assertEquals(100, first.path("items").size());
    assertEquals("Group 0", first.path("items").get(0).path("name").asText());
    String from = first.path("nextFrom").asString();
    assertEquals(first.path("items").get(99).path("id").asString(), from);
    var next =
        json.readTree(
            list.execute(admitted(execution, List.of("topics", "--from", from))).getResultJson());
    assertEquals(1, next.path("items").size());
    assertEquals(group.toString(), next.path("items").get(0).path("id").asString());
    assertTrue(next.path("nextFrom").isNull());
    var groupPage =
        json.readTree(list.execute(admitted(execution, List.of(group.toString()))).getResultJson());
    assertEquals(1, groupPage.path("items").size());
    var sessionItem = groupPage.path("items").get(0);
    assertEquals("SESSION", sessionItem.path("type").asString());
    assertEquals(session.toString(), sessionItem.path("id").asString());
    assertEquals("Session", sessionItem.path("name").asString());
    assertEquals(group.toString(), sessionItem.path("parent").path("id").asString());

    var expandThreads = List.of(sessionItem.path("id").asString());
    var threads = json.readTree(list.execute(admitted(execution, expandThreads)).getResultJson());
    assertEquals(
        List.of(root.toString(), alternative.toString()),
        threads
            .path("items")
            .valueStream()
            .map(
                item -> {
                  assertEquals("THREAD", item.path("type").asString());
                  assertEquals(session.toString(), item.path("parent").path("id").asString());
                  assertFalse(item.has("children"));
                  return item.path("id").asString();
                })
            .toList());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        list.execute(admitted(execution, List.of(group.toString(), "--from", root.toString())))
            .getErrorCode());
    var scoped =
        json.readTree(
            find.execute(admitted(execution, List.of("aLtEr", "--in", group.toString())))
                .getResultJson());
    assertEquals(alternative.toString(), scoped.path("items").get(0).path("id").asText());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        find.execute(
                admitted(
                    execution,
                    List.of("aLtEr", "--in", group.toString(), "--from", root.toString())))
            .getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        info.execute(admitted(execution, List.of(child.toString()))).getErrorCode());
    var detail =
        json.readTree(info.execute(admitted(execution, List.of(root.toString()))).getResultJson());
    assertEquals(session.toString(), detail.path("item").path("parent").path("id").asText());
    assertEquals(group.toString(), detail.path("group").path("id").asText());
    assertFalse(detail.has("environment"));
    assertEquals("EXISTING", detail.path("workspaceMode").asText());

    var projected = context.getBean(ChatSpaceTreeProjection.class).project(owner, space);
    var projectedSession =
        projected.sessions().stream()
            .filter(item -> item.id().equals(session))
            .findFirst()
            .orElseThrow();
    assertEquals(
        Set.of(root.toString(), alternative.toString()),
        projectedSession.threads().stream()
            .map(item -> item.id().toString())
            .collect(Collectors.toSet()));

    spaces.removeMember(owner, space, member);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        list.execute(admitted(execution, expandThreads)).getErrorCode());
  }

  @Test
  void discoveryOperationsExposeOnlySameSpaceAgentsAndPublicThreadsWithLiveRecheck()
      throws Exception {
    Long owner = user("discover-owner", false);
    Long member = user("discover-member", false);
    Long space = spaces.create(owner, "Discovery").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    Long otherSpace = spaces.create(owner, "Other Discovery").id();
    spaces.putMember(owner, otherSpace, member, Role.MEMBER);

    Long environment = environment(owner, "discover-env");
    Long session = nextId();
    Long head = nextId();
    Long root = nextId();
    seedHarnessRoot(session, head, root, branchSettings(nextId()));
    jdbc.sql(
            "insert into chat_space_session(workspace_mode,space_id,group_id,position,session_id,environment_id,cwd,created_by_user_id)"
                + " values ('EXISTING',:space,:root,0,:session,:env,'/workspace/project',:owner)")
        .param("space", space)
        .param("root", ChatSpaceGroups.root(jdbc, space))
        .param("session", session)
        .param("env", environment)
        .param("owner", owner)
        .update();

    Long otherSession = nextId();
    Long otherRoot = nextId();
    seedHarnessRoot(otherSession, nextId(), otherRoot, branchSettings(nextId()));
    jdbc.sql(
            "insert into chat_space_session(workspace_mode,space_id,group_id,position,session_id,environment_id,cwd,created_by_user_id)"
                + " values ('EXISTING',:space,:root,0,:session,:env,'/other',:owner)")
        .param("space", otherSpace)
        .param("root", ChatSpaceGroups.root(jdbc, otherSpace))
        .param("session", otherSession)
        .param("env", environment)
        .param("owner", owner)
        .update();

    Long subThread = nextId();
    harnessStore()
        .transaction(
            tx -> {
              Instant now = tx.now();
              tx.threads()
                  .insert(
                      new ThreadState(
                          subThread,
                          session,
                          root,
                          head,
                          null,
                          "child",
                          root,
                          null,
                          ThreadKind.SUBAGENT,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0,
                          1,
                          0,
                          now,
                          now));
              return null;
            });

    Long owned = agent(member, "owned");
    Long shared = agent(owner, "shared");
    Long privateOther = agent(owner, "private");
    shareAgent(space, owner, shared);
    shareAgent(space, member, owned);
    List<Long> expected = new ArrayList<>(List.of(owned, shared));
    for (int i = 0; i < 100; i++) {
      Long extra = agent(owner, "bulk-" + i);
      shareAgent(space, owner, extra);
      expected.add(extra);
    }
    Long onlyOtherSpace = agent(owner, "other-shared");
    shareAgent(otherSpace, owner, onlyOtherSpace);
    Long disabledOwner = user("discover-disabled", false);
    spaces.putMember(owner, space, disabledOwner, Role.MEMBER);
    Long disabledAgent = agent(disabledOwner, "disabled-shared");
    shareAgent(space, disabledOwner, disabledAgent);
    jdbc.sql("update studio_user set disabled_at = current_timestamp where id = :user")
        .param("user", disabledOwner)
        .update();

    Operation agentList = discoveryOperation("space.list");
    Operation agentInspect = discoveryOperation("space.info");
    Operation threadStatus = discoveryOperation("thread.status");
    Operation personalList = discoveryOperation("user.list");
    Operation personalFind = discoveryOperation("user.find");
    Operation personalInspect = discoveryOperation("user.inspect");
    Operation personalInfo = discoveryOperation("user.info");
    var environmentService = context.getBean(EnvironmentService.class);
    when(environmentService.onlineIds(any()))
        .thenAnswer(
            invocation ->
                invocation.<List<Long>>getArgument(0).contains(environment)
                    ? Set.of(environment)
                    : Set.of());
    shares.share(owner, space, AssetKind.ENVIRONMENT, environment);
    Long ownEnvironment = environment(member, "member-env");
    var operations = context.getBeansOfType(Operation.class);
    assertNotNull(agentList);
    assertNotNull(agentInspect);
    assertNotNull(threadStatus);
    assertNotNull(
        new ExecutionOperations(id -> Optional.empty(), List.copyOf(operations.values())));

    ObjectMapper json = context.getBean(ObjectMapper.class);
    Execution execution =
        new Execution(
            nextId(),
            member,
            session,
            session,
            root,
            space,
            environment,
            "/workspace/project",
            shared);

    Set<Long> seen = new HashSet<>();
    List<String> cursors = new ArrayList<>();
    String cursor = null;
    for (int pageNumber = 0; ; pageNumber++) {
      assertTrue(pageNumber < 2, "space list agents pagination did not converge");
      List<String> args =
          cursor == null
              ? List.of("agents", "--limit", "100")
              : List.of("agents", "--from", cursor);
      var result = agentList.execute(admitted(execution, args));
      assertTrue(result.hasResultJson());
      var page = json.readTree(result.getResultJson());
      assertEquals(pageNumber == 0 ? 100 : 2, page.path("items").size());
      for (var item : page.path("items")) {
        assertTrue(seen.add(DecimalLongs.parsePositive(item.path("id").asString(), "id")));
      }
      cursor = page.path("nextFrom").isNull() ? null : page.path("nextFrom").asString();
      if (cursor == null) {
        break;
      }
      cursors.add(cursor);
    }
    assertFalse(cursors.isEmpty());
    assertTrue(seen.contains(DecimalLongs.parsePositive(cursors.getFirst(), "nextFrom")));
    assertEquals(Set.copyOf(expected), seen);
    jdbc.sql("update agent set description = repeat('长', 256) where id in (:ids)")
        .param("ids", expected)
        .update();
    var bounded = agentList.execute(admitted(execution, List.of("agents", "--limit", "100")));
    assertTrue(bounded.getResultJson().getBytes(StandardCharsets.UTF_8).length <= 64 * 1024);
    var page = json.readTree(bounded.getResultJson());
    assertTrue(page.path("budgetLimited").asBoolean());
    int count = page.path("items").size();
    String from = page.path("nextFrom").asString();
    assertEquals(page.path("items").get(count - 1).path("id").asString(), from);
    var next = queryPage(agentList, execution, "agents", "--limit", "100", "--from", from);
    assertEquals(expected.size(), count + next.path("items").size());
    assertFalse(next.path("budgetLimited").asBoolean());
    assertTrue(next.path("nextFrom").isNull());
    var result = agentInspect.execute(admitted(execution, List.of(shared.toString())));
    assertTrue(result.hasResultJson());
    assertFalse(result.getResultJson().contains("systemPrompt"));
    var inspected = json.readTree(result.getResultJson());
    assertEquals(shared.toString(), inspected.path("item").path("id").asString());
    assertTrue(inspected.path("item").path("current").asBoolean());
    assertTrue(inspected.path("shared").asBoolean());
    assertEquals("local", inspected.path("driver").asString());
    assertFalse(inspected.has("environment"));
    assertFalse(inspected.has("environmentReady"));
    var overview =
        json.readTree(
            discoveryOperation("space.show")
                .execute(admitted(execution, List.of()))
                .getResultJson());
    var agentWindow = overview.path("space").path("collections").path("agents");
    assertEquals(10, agentWindow.path("items").size());
    assertEquals(92, agentWindow.path("earlier").asInt() + agentWindow.path("more").asInt());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        agentList
            .execute(admitted(execution, List.of("agents", "--from", onlyOtherSpace.toString())))
            .getErrorCode());

    assertEquals(
        List.of(shared.toString()),
        agentWindow
            .path("items")
            .valueStream()
            .filter(i -> i.path("current").asBoolean())
            .map(i -> i.path("id").asString())
            .toList());
    for (Long hidden : List.of(privateOther, onlyOtherSpace, disabledAgent, otherSession)) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_UNAVAILABLE,
          agentInspect.execute(admitted(execution, List.of(hidden.toString()))).getErrorCode());
    }
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        personalInspect.execute(admitted(execution, List.of(shared.toString()))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        personalList
            .execute(admitted(execution, List.of("agents", "--from", shared.toString())))
            .getErrorCode());
    var mine =
        json.readTree(
            personalFind
                .execute(admitted(execution, List.of("OwNeD", "--in", "agents")))
                .getResultJson());
    assertEquals(1, mine.path("items").size());
    assertEquals(owned.toString(), mine.path("items").get(0).path("id").asText());
    assertFalse(mine.path("items").get(0).path("current").asBoolean());
    var account =
        json.readTree(personalInfo.execute(admitted(execution, List.of())).getResultJson());
    assertEquals(member.toString(), account.path("user").path("id").asText());
    assertFalse(account.path("user").has("passwordHash"));
    assertEquals(
        "{\"collections\":[\"agents\",\"environments\"]}",
        personalList.execute(admitted(execution, List.of())).getResultJson());
    var personalEnvs =
        json.readTree(
            personalList.execute(admitted(execution, List.of("environments"))).getResultJson());
    assertEquals(2, personalEnvs.path("items").size());
    assertTrue(
        personalEnvs
            .path("items")
            .valueStream()
            .anyMatch(i -> i.path("id").asText().equals(ownEnvironment.toString())));
    var environmentItem =
        json.readTree(
            agentInspect
                .execute(admitted(execution, List.of(environment.toString())))
                .getResultJson());
    assertTrue(environmentItem.path("item").path("online").asBoolean());
    assertTrue(environmentItem.path("item").path("current").asBoolean());
    assertEquals(owner.toString(), environmentItem.path("ownerId").asText());
    assertTrue(environmentItem.path("shared").asBoolean());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        personalInspect
            .execute(admitted(execution, List.of(environment.toString())))
            .getErrorCode());

    var status =
        json.readTree(threadStatus.execute(admitted(execution, List.of())).getResultJson());
    assertEquals(root.toString(), status.path("threadId").asString());
    assertEquals(head.toString(), status.path("headEntryId").asString());
    assertTrue(
        Set.of("RUNNING", "EXIT_PENDING", "WAITING", "IDLE")
            .contains(status.path("status").asString()));
    for (Long hidden : List.of(otherRoot, subThread)) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          threadStatus.execute(admitted(execution, List.of(hidden.toString()))).getErrorCode());
    }

    spaces.removeMember(owner, space, member);
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        personalList.execute(admitted(execution, List.of("topics"))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        personalFind
            .execute(admitted(execution, List.of("owned", "--in", session.toString())))
            .getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        personalInfo.execute(admitted(execution, List.of(member.toString()))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        personalFind.execute(admitted(execution, List.of())).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        agentList.execute(admitted(execution, List.of("agents"))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        agentInspect.execute(admitted(execution, List.of(owned.toString()))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        threadStatus.execute(admitted(execution, List.of())).getErrorCode());
  }

  @Test
  void threadQueriesBoundAndFilterRealPublicPaths() {
    Long owner = user("history-owner", false);
    Long member = user("history-member", false);
    Long space = spaces.create(owner, "History").id();
    spaces.putMember(owner, space, member, Role.MEMBER);
    Long foreign = spaces.create(owner, "Other history").id();
    Long env = environment(owner, "history-env");
    Long group =
        directory
            .createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(null, "Parent"))
            .id();
    Long child =
        directory
            .createGroup(owner, space, new ChatSpaceDirectory.CreateGroup(group, "Child"))
            .id();
    Long session = ChatSpaceTestIds.nextId(),
        root = ChatSpaceTestIds.nextId(),
        base = ChatSpaceTestIds.nextId();
    Long foreignSession = ChatSpaceTestIds.nextId(),
        foreignRoot = ChatSpaceTestIds.nextId(),
        foreignBase = ChatSpaceTestIds.nextId();
    seedHarnessRoot(session, base, root, branchSettings(nextId()));
    seedHarnessRoot(foreignSession, foreignBase, foreignRoot, branchSettings(nextId()));
    placeHistorySession(session, space, child, env, owner);
    placeHistorySession(foreignSession, foreign, ChatSpaceGroups.root(jdbc, foreign), env, owner);

    String userMessage =
        "{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"退款 shared\"}]}";
    Long shared = entry(session, base, "MESSAGE", "{\"message\":" + userMessage + "}");
    Long launch = entry(session, shared, "NATIVE_LAUNCH", "{\"input\":[" + userMessage + "]}");
    Long turn = entry(session, launch, "TURN_START", "{}");
    Long nativeInput =
        entry(
            session,
            turn,
            "NATIVE_TERMINAL",
            "{\"status\":\"FAILED\",\"unansweredInput\":[" + userMessage + "]}");
    Long system = entry(session, nativeInput, "SYSTEM", "{\"secret\":\"退款 hidden\"}");
    Long main =
        entry(
            session,
            system,
            "MESSAGE",
            """
        {"message":{"role":"ASSISTANT","contents":[{"type":"thinking","text":"secret"},
        {"type":"text","text":"退款 main"},{"type":"tool_call","argumentsJson":"private"}]}}
        """);
    Long branchEntry = entry(session, shared, "NATIVE_LAUNCH", "{\"input\":[" + userMessage + "]}");
    Long foreignEntry =
        entry(foreignSession, foreignBase, "MESSAGE", "{\"message\":" + userMessage + "}");
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :id")
        .param("head", foreignEntry)
        .param("id", foreignRoot)
        .update();
    Long branch = insertQueryThread(session, branchEntry, null);
    Long privateEntry = entry(session, shared, "MESSAGE", "{\"message\":" + userMessage + "}");
    Long privateThread = insertQueryThread(session, privateEntry, root);
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :id")
        .param("head", main)
        .param("id", root)
        .update();
    var execution =
        new Execution(
            ChatSpaceTestIds.nextId(), member, session, session, root, space, env, "/work", null);
    var history = context.getBean(ExecutionThreadHistoryOperation.class);
    var search = discoveryOperation("thread.search");
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        search.execute(admitted(execution, List.of("长".repeat(342)))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        search.execute(admitted(execution, List.of("退款", "--in", "root"))).getErrorCode());

    var recent = queryPage(history, execution, "--limit", "2");
    assertEquals(List.of(nativeInput.toString(), main.toString()), queryIds(recent));
    assertTrue(recent.path("nextFrom").isString());
    assertEquals(nativeInput.toString(), recent.path("nextFrom").asString());
    assertEquals(
        List.of(shared.toString(), turn.toString()),
        queryIds(queryPage(history, execution, "--from", nativeInput.toString())));
    assertEquals(
        List.of(shared.toString(), turn.toString(), nativeInput.toString()),
        queryIds(queryPage(history, execution, "--around", shared.toString(), "--limit", "3")));
    for (Long hidden : List.of(branchEntry, privateEntry, launch, system)) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          history
              .execute(admitted(execution, List.of("--around", hidden.toString())))
              .getErrorCode());
    }
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        history.execute(admitted(execution, List.of("--detail", "false"))).getErrorCode());

    assertEquals(
        List.of(main.toString(), nativeInput.toString(), shared.toString()),
        queryIds(queryPage(search, execution, "退款")));
    assertTrue(queryIds(queryPage(search, execution, "secret", "--in", "topics")).isEmpty());
    assertTrue(queryIds(queryPage(search, execution, "private", "--in", "topics")).isEmpty());
    assertEquals(
        List.of(branchEntry.toString(), shared.toString()),
        queryIds(queryPage(search, execution, "退款", "--in", branch.toString())));
    for (String scope : List.of(session.toString(), group.toString(), "topics")) {
      var page = queryPage(search, execution, "退款", "--in", scope, "--limit", "2");
      assertEquals(List.of(branchEntry.toString(), main.toString()), queryIds(page));
      assertEquals(branch.toString(), page.path("items").get(0).path("threadId").asString());
      assertEquals(main.toString(), page.path("nextFrom").asString());
      assertEquals(
          List.of(nativeInput.toString(), shared.toString()),
          queryIds(queryPage(search, execution, "退款", "--in", scope, "--from", main.toString())));
    }
    for (Long hidden :
        List.of(privateThread, foreignRoot, foreignSession, ChatSpaceTestIds.nextId())) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          search
              .execute(admitted(execution, List.of("退款", "--in", hidden.toString())))
              .getErrorCode());
    }
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        search
            .execute(admitted(execution, List.of("退款", "--from", branchEntry.toString())))
            .getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        search
            .execute(admitted(execution, List.of("no match", "--from", shared.toString())))
            .getErrorCode());

    jdbc.sql(
            """
        insert into chat_space_group(id, space_id, parent_group_id, name, position)
        select 1000 + n, :space, :parent, 'Extra ' || n, n from generate_series(1, :max) n
        """)
        .param("space", space)
        .param("parent", group)
        .param("max", PublicThreadHistoryQuery.SCOPE_LIMIT)
        .update();
    var oversized = queryPage(search, execution, "退款", "--in", group.toString());
    assertEquals("SCAN_LIMIT", oversized.path("omitted").asString());
    assertTrue(queryIds(oversized).isEmpty());
    assertTrue(oversized.path("nextFrom").isNull());

    Long head = main;
    String large =
        "{\"message\":{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\""
            + "长".repeat(3000)
            + "\"}]}}";
    for (int i = 0; i < 10; i++) {
      head = entry(session, head, "MESSAGE", large);
    }
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :id")
        .param("head", head)
        .param("id", root)
        .update();
    var result = history.execute(admitted(execution, List.of("--detail", "true")));
    assertTrue(result.getResultJson().getBytes(StandardCharsets.UTF_8).length <= 32 * 1024);
    var bounded = context.getBean(ObjectMapper.class).readTree(result.getResultJson());
    assertEquals("BYTE_LIMIT", bounded.path("omitted").asString());
    assertTrue(bounded.path("items").get(0).path("truncated").asBoolean());
    assertEquals(queryIds(bounded).getFirst(), bounded.path("nextFrom").asString());
    assertFalse(
        queryIds(queryPage(history, execution, "--from", bounded.path("nextFrom").asString()))
            .isEmpty());

    var deepHead =
        jdbc.sql(
                """
        with nodes as materialized (select n, 9000000000000000000::bigint + n as id from generate_series(1, 20001) n),
        inserted as (
          insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count)
          select id, :session, lag(id, 1, cast(:head as bigint)) over (order by n),
                 'SYSTEM', '{}'::jsonb, 0, 0 from nodes order by n
        ) select id from nodes where n = 20001
        """)
            .param("session", session)
            .param("head", head)
            .query(Long.class)
            .single();
    Long penultimate = entry(session, deepHead, "MESSAGE", "{\"message\":" + userMessage + "}");
    Long latest = entry(session, penultimate, "MESSAGE", "{\"message\":" + userMessage + "}");
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :id")
        .param("head", latest)
        .param("id", root)
        .update();
    assertEquals(
        List.of(latest.toString()), queryIds(queryPage(history, execution, "--limit", "1")));
    var scanLimited = queryPage(search, execution, "退款");
    assertEquals("SCAN_LIMIT", scanLimited.path("omitted").asString());
    assertTrue(queryIds(scanLimited).isEmpty());
    assertTrue(scanLimited.path("nextFrom").isNull());

    Long liveSession = ChatSpaceTestIds.nextId();
    Long liveRoot = ChatSpaceTestIds.nextId();
    seedHarnessRoot(liveSession, ChatSpaceTestIds.nextId(), liveRoot, branchSettings(nextId()));
    placeHistorySession(liveSession, space, ChatSpaceGroups.root(jdbc, space), env, owner);
    var live =
        new Execution(
            ChatSpaceTestIds.nextId(),
            member,
            liveSession,
            liveSession,
            liveRoot,
            space,
            env,
            "/work",
            null);
    Long trash = ChatSpaceGroups.trash(jdbc, space);
    jdbc.sql("update chat_space_session set group_id = :trash where session_id = :session")
        .param("trash", trash)
        .param("session", session)
        .update();
    var status = context.getBean(ExecutionThreadStatusOperation.class);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        status.execute(admitted(live, List.of(root.toString()))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        history
            .execute(admitted(live, List.of(branch.toString(), "--around", shared.toString())))
            .getErrorCode());
    for (Long hidden : List.of(root, branch, session, trash)) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          search.execute(admitted(live, List.of("退款", "--in", hidden.toString()))).getErrorCode());
    }
    var topics = queryPage(search, live, "退款", "--in", "topics");
    assertTrue(queryIds(topics).isEmpty());
    assertTrue(topics.path("omitted").isNull());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        search.execute(admitted(execution, List.of("退款", "--in", "topics"))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        history.execute(admitted(execution, List.of())).getErrorCode());

    spaces.removeMember(owner, space, member);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        search.execute(admitted(live, List.of("退款", "--in", "topics"))).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        history.execute(admitted(live, List.of())).getErrorCode());
  }

  private JsonNode queryPage(Operation operation, Execution execution, String... args) {
    var result = operation.execute(admitted(execution, List.of(args)));
    assertTrue(result.hasResultJson(), result::toString);
    return context.getBean(ObjectMapper.class).readTree(result.getResultJson());
  }

  private static List<String> queryIds(JsonNode page) {
    List<String> ids = new ArrayList<>();
    for (var item : page.path("items")) {
      assertTrue(item.path("entryId").isString());
      assertTrue(item.path("threadId").isString());
      ids.add(item.path("entryId").asString());
    }
    return ids;
  }

  private Long entry(Long session, Long parent, String kind, String payload) {
    return jdbc.sql(
            """
        insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count)
        values (:id, :session, :parent, :kind, cast(:payload as jsonb), 0, 0) returning id
        """)
        .param("session", session)
        .param("parent", parent)
        .param("id", ChatSpaceTestIds.nextId())
        .param("kind", kind)
        .param("payload", payload)
        .query(Long.class)
        .single();
  }

  private Long insertQueryThread(Long session, Long head, Long parent) {
    Long id = ChatSpaceTestIds.nextId();
    jdbc.sql(
            """
        insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
                                   root_thread_id,kind,execution_control,next_command_sequence,version)
        values (:id,:session,:parent,:head,:hash,'query fixture',:root,:kind,'RUNNABLE',1,0)
        """)
        .param("id", id)
        .param("session", session)
        .param("head", head)
        .param("parent", parent)
        .param("root", parent == null ? id : parent)
        .param("kind", parent == null ? "USER" : "SUBAGENT")
        .param("hash", parent == null ? "a".repeat(64) : null)
        .update();
    return id;
  }

  private void placeHistorySession(Long session, Long space, Long group, Long env, Long owner) {
    jdbc.sql(
            """
        insert into chat_space_session(workspace_mode,space_id,group_id,position,session_id,environment_id,cwd,created_by_user_id)
        values ('EXISTING',:space,:group,0,:session,:env,'/work',:owner)
        """)
        .param("session", session)
        .param("space", space)
        .param("group", group)
        .param("env", env)
        .param("owner", owner)
        .update();
  }

  private Operation discoveryOperation(String name) {
    return context.getBeansOfType(Operation.class).values().stream()
        .filter(operation -> name.equals(operation.name()))
        .findFirst()
        .orElseThrow();
  }

  private void shareAgent(Long space, Long owner, Long agent) {
    jdbc.sql(
            "insert into chat_space_agent(space_id,agent_id,shared_by_user_id) values (:space,:agent,:owner)")
        .param("space", space)
        .param("agent", agent)
        .param("owner", owner)
        .update();
  }

  private boolean departAfter(CyclicBarrier barrier, Long actor, Long space) throws Exception {
    barrier.await();
    try {
      spaces.removeMember(actor, space, actor);
      return true;
    } catch (DomainException ex) {
      assertEquals("LAST_OWNER", ex.reason());
      return false;
    }
  }

  private Long user(String prefix, boolean disabled) {
    return user(prefix, disabled, "USER");
  }

  private Long user(String prefix, boolean disabled, String role) {
    Long id = nextId();
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role,disabled_at) values (:id,:username,'x',:role,case when :disabled then current_timestamp else null end)")
        .param("id", id)
        .param("username", prefix.substring(0, Math.min(prefix.length(), 15)) + "-" + id)
        .param("role", role)
        .param("disabled", disabled)
        .update();
    return id;
  }

  private Long environment(Long owner, String name) {
    Long id = nextId();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config) values (:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", owner)
        .param("name", name + "-" + id)
        .update();
    return id;
  }

  private Long agent(Long owner, String name) {
    Long id = nextId();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,runtime) values (:id,:owner,:name,'local',:environment,'claude')")
        .param("id", id)
        .param("owner", owner)
        .param("name", name + "-" + id)
        .param("environment", environment(owner, "agent-env-" + id))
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
