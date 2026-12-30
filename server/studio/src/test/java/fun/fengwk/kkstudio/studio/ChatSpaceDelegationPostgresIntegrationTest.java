package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.ChatSpaceTestIds.nextId;
import static fun.fengwk.kkstudio.studio.ExecutionTestRequests.admitted;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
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
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.CommandProgress;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper.TurnSubmission;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.http.TurnStartProbe;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreatedDTO;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Testcontainers
class ChatSpaceDelegationPostgresIntegrationTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CWD = "/workspace/project";

  private static DriverManagerDataSource dataSource;
  private static JdbcTransactionManager transactionManager;
  private static TransactionTemplate admissionTx;
  private static JdbcClient jdbc;
  private static AgentShareService agentShares;
  private static HarnessStore harnessStore;
  private static DriverRegistry driverRegistry;
  private static AgentAccessQuery agents;
  private static SpaceAccess access;
  private static SpaceRelations relations;
  private static HarnessPlacementQuery placements;
  private static ChatSpaceDelegationLedger ledger;

  private ChatSpaceSessionCreation sessionCreation;
  private HarnessTurnSubmissionService turnSubmissions;
  private HarnessThreadService threadService;
  private ChatSpaceDelegationService service;
  private ExecutionSessionCreateOperation create;
  private ExecutionThreadBranchOperation branch;
  private ExecutionThreadSendOperation send;
  private ExecutionThreadStopOperation stop;
  private ExecutionThreadWaitOperation wait;

  @BeforeAll
  static void migrateAndWire() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .load()
        .migrate();
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    transactionManager = new JdbcTransactionManager(dataSource);
    admissionTx = new TransactionTemplate(transactionManager);
    admissionTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    jdbc = JdbcClient.create(dataSource);
    agents = new AgentAccessQuery(jdbc);
    EnvironmentAccessQuery environments = new EnvironmentAccessQuery(jdbc);
    relations = new ChatSpaceJdbcRelations(jdbc);
    StudioUserLock users = new StudioUserLock(jdbc);
    var notifications = mock(NotificationBus.class);
    agentShares =
        new AgentShareService(new AgentShareRepository(jdbc), users, event -> {}, notifications);
    access =
        new SpaceAccess(
            relations,
            users,
            jdbc,
            environments,
            agents,
            new EnvironmentShareService(
                new EnvironmentShareRepository(jdbc), users, event -> {}, notifications),
            agentShares);
    placements = new HarnessPlacementQuery(jdbc);
    ledger = new ChatSpaceDelegationLedger(jdbc);
    HarnessStore store =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactionManager, ChatSpaceTestIds::nextId, mock(NotificationBus.class));
    harnessStore = store;
    driverRegistry =
        new DriverRegistry(
            new BuiltinAgentDriver(
                (threadId, sessionId, path, preparationJson) -> null, mock(ModelProcessor.class)));
    new HarnessRuntime(store, driverRegistry, () -> new CompactionConfig(20_000));
  }

  @BeforeEach
  void freshMocks() {
    sessionCreation = mock(ChatSpaceSessionCreation.class);
    turnSubmissions = mock(HarnessTurnSubmissionService.class);
    threadService = mock(HarnessThreadService.class);
    installDefaultSessionCreationStubs(sessionCreation);
    service =
        new ChatSpaceDelegationService(
            sessionCreation,
            provider(turnSubmissions),
            provider(threadService),
            relations,
            access,
            placements,
            ledger,
            transactionManager,
            harnessRuntime(),
            mock(ChatSpaceForks.class),
            new HarnessTurnAuthorization(
                placements, relations, access, new ChatSpaceThreadWorkspaces(jdbc, placements)));
    create = new ExecutionSessionCreateOperation(service, JSON);
    branch = new ExecutionThreadBranchOperation(service, JSON);
    send = new ExecutionThreadSendOperation(service, JSON);
    stop = new ExecutionThreadStopOperation(service, JSON);
    wait = new ExecutionThreadWaitOperation(service, JSON);
    installDefaultSendStub();
  }

  private static <T> ObjectProvider<T> provider(T instance) {
    return new ObjectProvider<>() {
      @Override
      public T getObject() {
        return instance;
      }

      @Override
      public T getObject(Object... args) {
        return instance;
      }

      @Override
      public T getIfAvailable() {
        return instance;
      }

      @Override
      public T getIfUnique() {
        return instance;
      }
    };
  }

  private record Source(
      Long actor,
      Long space,
      Long env,
      Long agent,
      Long session,
      Long thread,
      Long control,
      Long head,
      Execution execution) {}

  private record RootFixture(Long session, Long threadId, Long head, @Nullable Long control) {}

  private Source source(boolean collaborate) {
    Long actor = user();
    Long space = space(actor);
    Long env = environment(actor);
    Long agent = agent(actor, env, collaborate);
    RootFixture root = seedRootFixture(space, actor, env, agent, actor, true, List.of());
    return new Source(
        actor,
        space,
        env,
        agent,
        root.session(),
        root.threadId(),
        root.control(),
        root.head(),
        new Execution(
            root.control(),
            actor,
            root.session(),
            root.session(),
            root.threadId(),
            space,
            env,
            CWD,
            agent));
  }

  private boolean collaborate(Source source) {
    var execution = source.execution();
    return agentShares
        .effectiveCliPermissions(execution.actor(), execution.agent(), true)
        .contains("COLLABORATE");
  }

  private ExecutionRequest checked(Source source, List<String> args) {
    return new ExecutionRequest(
        source.execution(), nextId(), args, "op", null, () -> collaborate(source));
  }

  @Test
  void unqualifiedOrInvisibleSelfInternalRequestsNeverEnterPreparation() {
    Source denied = source(false);
    RootFixture t1 = targetRoot(denied.space(), denied.actor(), denied.env());
    long before = commandCount(t1.threadId());

    assertForbidden(create.execute(checked(denied, createArgs(denied, t1))));
    assertForbidden(
        branch.execute(checked(denied, branchArgs(denied, t1.threadId(), denied.head()))));
    assertForbidden(send.execute(checked(denied, sendArgs(denied, t1.threadId()))));
    assertForbidden(
        stop.execute(checked(denied, stopArgs(UUID.randomUUID(), t1.threadId(), nextId()))));
    assertEquals(0, ledger.listBySourceControl(denied.control()).size());
    assertEquals(before, commandCount(t1.threadId()), "Business target write must roll back");

    Source s = source(true);
    Long otherOwner = user();
    Long foreignSpace = space(otherOwner);
    RootFixture foreign = targetRoot(foreignSpace, otherOwner, environment(otherOwner));
    assertForbidden(send.execute(admitted(s.execution(), sendArgs(s, foreign.threadId()))));
    assertForbidden(
        branch.execute(admitted(s.execution(), branchArgs(s, foreign.threadId(), nextId()))));
    Long subagent = seedSubagent(s);
    assertForbidden(
        send.execute(
            admitted(
                s.execution(),
                List.of(
                    subagent.toString(),
                    "--key",
                    UUID.randomUUID().toString(),
                    "--message",
                    "go",
                    "--control",
                    nextId().toString()))));
    assertForbidden(send.execute(admitted(s.execution(), sendArgs(s, s.thread()))));
    assertEquals(0, ledger.listBySourceControl(s.control()).size());
    verifyNoInteractions(sessionCreation, turnSubmissions, threadService);
  }

  @Test
  void sessionCreateRequiresExplicitWorkspaceModeAndReplaysExactRequest() throws Exception {
    ChatSpaceSessionCreation creation = mock(ChatSpaceSessionCreation.class);
    ChatSpaceDelegationService svc = buildService(creation);
    ExecutionSessionCreateOperation op = new ExecutionSessionCreateOperation(svc, JSON);
    Source s = source(true);
    Long targetAgent = agent(s.actor(), s.env(), false);
    UUID key = UUID.randomUUID();
    installDefaultSessionCreationStubs(creation);

    List<String> args =
        List.of(
            "--key",
            key.toString(),
            "--agent",
            targetAgent.toString(),
            "--environment",
            s.env().toString(),
            "--title",
            "Delegated",
            "--workspace-mode",
            "EXISTING",
            "--cwd",
            "/existing/dir");
    List<String> missingMode =
        List.of(
            "--key",
            UUID.randomUUID().toString(),
            "--agent",
            targetAgent.toString(),
            "--environment",
            s.env().toString(),
            "--title",
            "NoMode");

    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        op.execute(admitted(s.execution(), missingMode)).getErrorCode());
    var first = op.execute(admitted(s.execution(), args));
    assertSuccess(first);
    JsonNode body = JSON.readTree(first.getResultJson());
    assertFalse(body.has("commandSequence"));
    assertFalse(body.has("controlId"));
    assertEquals("main", body.path("threadName").asString());
    assertEquals(key.toString(), body.path("key").asString());
    assertEquals(0, commandCount(Long.valueOf(body.path("threadId").asString())));

    var replay = op.execute(admitted(s.execution(), args));
    assertSuccess(replay);
    assertEquals(first.getResultJson(), replay.getResultJson());
    assertTrue(ledger.listBySourceControl(s.control()).isEmpty());

    List<String> differentTitle = new ArrayList<>(args);
    differentTitle.set(differentTitle.indexOf("--title") + 1, "Different title");
    var rejected = op.execute(admitted(s.execution(), differentTitle));
    assertConflict("IDEMPOTENCY_KEY_REUSED", rejected);
    assertEquals(key.toString(), JSON.readTree(rejected.getResultJson()).path("key").asString());

    var managed =
        op.execute(
            admitted(
                s.execution(),
                List.of(
                    "--key",
                    UUID.randomUUID().toString(),
                    "--agent",
                    targetAgent.toString(),
                    "--environment",
                    s.env().toString(),
                    "--title",
                    "Managed",
                    "--workspace-mode",
                    "MANAGED")));
    assertSuccess(managed);
    ArgumentCaptor<ChatSpaceSessionCreateDTO> captor =
        ArgumentCaptor.forClass(ChatSpaceSessionCreateDTO.class);
    verify(creation, times(4)).create(any(), any(), any(), captor.capture(), any(), any());
    assertEquals(WorkspaceMode.EXISTING, captor.getAllValues().get(0).workspaceMode());
    assertEquals(WorkspaceMode.MANAGED, captor.getAllValues().get(3).workspaceMode());
    assertEquals(null, captor.getAllValues().get(3).cwd());
    assertEquals(0, ledger.listBySourceControl(s.control()).size());

    List<List<String>> invalidCwd =
        List.of(
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--agent",
                targetAgent.toString(),
                "--environment",
                s.env().toString(),
                "--title",
                "M1",
                "--workspace-mode",
                "MANAGED",
                "--cwd",
                ""),
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--agent",
                targetAgent.toString(),
                "--environment",
                s.env().toString(),
                "--title",
                "M2",
                "--workspace-mode",
                "MANAGED",
                "--cwd",
                "/unexpected"),
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--agent",
                targetAgent.toString(),
                "--environment",
                s.env().toString(),
                "--title",
                "E1",
                "--workspace-mode",
                "EXISTING"),
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--agent",
                targetAgent.toString(),
                "--environment",
                s.env().toString(),
                "--title",
                "E2",
                "--workspace-mode",
                "EXISTING",
                "--cwd",
                "relative/dir"),
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--agent",
                targetAgent.toString(),
                "--environment",
                s.env().toString(),
                "--title",
                "E3",
                "--workspace-mode",
                "EXISTING",
                "--cwd",
                ""));
    for (List<String> bad : invalidCwd) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          op.execute(admitted(s.execution(), bad)).getErrorCode());
    }
    assertTrue(
        ledger.listBySourceControl(s.control()).isEmpty(),
        "Session creation does not dispatch a turn; rejected arguments must not create a receipt");
    verify(creation, times(4)).create(any(), any(), any(), any(), any(), any());
  }

  @Test
  void managedBranchRecordsReservedTargetAndControlAndRequalifiesReplay() {
    Source s = source(true);
    Long envOwner = user();
    addMember(s.space(), envOwner);
    Long env = environment(envOwner);
    jdbc.sql("insert into environment_share(user_id,environment_id) values (?,?)")
        .params(s.actor(), env)
        .update();
    RootFixture sourceBranch =
        seedRootFixture(s.space(), s.actor(), env, s.agent(), s.actor(), true, List.of());
    Long cut =
        appendContinuationEnd(
            sourceBranch.session(), sourceBranch.threadId(), sourceBranch.head(), false);
    String commit = "a".repeat(40);
    jdbc.sql(
            "update space_session set workspace_mode = 'MANAGED', cwd = null where session_id = :session")
        .param("session", sourceBranch.session())
        .update();
    ChatSpaceSessionCreation.insertManagedThreadWorkspace(
        jdbc, sourceBranch.session(), sourceBranch.threadId(), CWD, commit);
    HostStamp stamp = new HostStamp(new EnvironmentId(env), UUID.randomUUID());
    var hosts = mock(EnvironmentHostQueries.class);
    when(hosts.ready(stamp.environmentId())).thenReturn(Optional.of(stamp));
    var workspace = mock(HostWorkspace.class);
    when(workspace.available(stamp)).thenReturn(true);
    when(workspace.fork(any(), eq(commit)))
        .thenAnswer(
            inv -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              HostWorkspace.Target target = inv.getArgument(0);
              assertEquals(sourceBranch.session(), target.sessionId());
              assertNotEquals(sourceBranch.threadId(), target.threadId());
              return new HostWorkspace.Checkout("/managed/" + target.threadId(), commit);
            });
    var versions = mock(WorkspaceVersions.class);
    when(versions.findCommit(sourceBranch.session(), cut)).thenReturn(Optional.of(commit));
    var preparation = mock(TurnPreparation.class);
    when(preparation.select(any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            inv ->
                new TurnPreparation.Selection(
                    inv.getArgument(0),
                    inv.getArgument(1),
                    inv.getArgument(2),
                    inv.getArgument(3),
                    inv.getArgument(4),
                    inv.getArgument(5),
                    null,
                    null));
    when(preparation.freeze(any(), any())).thenReturn("{}");
    var acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    when(acceptance.createExecutionBranch(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            inv ->
                harnessRuntime()
                    .createExecutionBranch(
                        inv.getArgument(0),
                        inv.getArgument(1),
                        inv.getArgument(2),
                        inv.getArgument(3),
                        inv.getArgument(4),
                        inv.getArgument(5),
                        AcceptancePreflight.IDENTITY,
                        inv.getArgument(7)));
    var creation =
        realSessionCreation(
            mock(SessionCwdProbe.class), hosts, workspace, versions, preparation, acceptance);
    var op = new ExecutionThreadBranchOperation(buildService(creation), JSON);
    UUID key = UUID.randomUUID();
    List<String> args =
        List.of(
            sourceBranch.threadId().toString(),
            "--key",
            key.toString(),
            "--name",
            "Side quest",
            "--message",
            "branch msg",
            "--at",
            cut.toString());
    for (String forbiddenValue : List.of("false", "true")) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          op.execute(
                  admitted(
                      s.execution(),
                      concatList(args, List.of("--use-current-files", forbiddenValue))))
              .getErrorCode());
    }
    assertEquals(0, ledger.listBySourceControl(s.control()).size());
    var first = op.execute(admitted(s.execution(), args));
    assertSuccess(first);
    var body = JSON.readTree(first.getResultJson());
    var receipt =
        harnessRuntime()
            .findTurnReceipt(Long.valueOf(body.path("threadId").asString()), key)
            .orElseThrow();
    assertEquals(sourceBranch.session().toString(), body.path("sessionId").asString());
    assertEquals(receipt.commandSequence(), body.path("commandSequence").asLong());
    assertEquals(receipt.controlId().toString(), body.path("controlId").asString());

    var replay = op.execute(admitted(s.execution(), args));
    assertSuccess(replay);
    assertEquals(first.getResultJson(), replay.getResultJson());
    jdbc.sql("delete from environment_share where user_id=? and environment_id=?")
        .params(s.actor(), env)
        .update();
    assertForbidden(op.execute(admitted(s.execution(), args)));
    var target = ArgumentCaptor.forClass(HostWorkspace.Target.class);
    verify(workspace).fork(target.capture(), eq(commit));
    assertEquals(receipt.threadId(), target.getValue().threadId());
    List<ChatSpaceDelegationLedger.Entry> rows = ledger.listBySourceControl(s.control());
    assertEquals(1, rows.size());
    assertEquals(receipt.threadId(), rows.getFirst().targetThreadId());
    assertEquals(receipt.controlId(), rows.getFirst().targetControlId());
    assertTrue(rows.getFirst().startsControl());
  }

  @Test
  void concurrentSourceStopAndRevocationAreRecheckedInsideAdmissionAndRollback() throws Exception {
    for (boolean stopSource : List.of(true, false)) {
      Source s = source(true);
      RootFixture target = targetRoot(s.space(), s.actor(), s.env());
      long targetBefore = commandCount(target.threadId());

      doAnswer(
              inv -> {
                Long actor = inv.getArgument(0);
                TurnSubmission sub = inv.getArgument(1);
                Runnable before = inv.getArgument(2);
                return admissionTx.execute(
                    st -> {
                      try (Connection c =
                              DriverManager.getConnection(
                                  POSTGRES.getJdbcUrl(),
                                  POSTGRES.getUsername(),
                                  POSTGRES.getPassword());
                          Statement stmt = c.createStatement()) {
                        if (stopSource) {
                          stmt.executeUpdate(
                              "update harness_thread set execution_control = 'STOPPED' where id = '"
                                  + s.thread()
                                  + "'");
                        } else {
                          stmt.executeUpdate(
                              "update agent set cli_permissions = '{READ}' where id = '"
                                  + s.agent()
                                  + "'");
                        }
                      } catch (SQLException e) {
                        throw new IllegalStateException(e);
                      }
                      // Fresh READ_COMMITTED recheck after external commit must reject and roll
                      // back.
                      before.run();
                      insertCommandInternal(
                          sub.threadId(), nextSeq(sub.threadId()), sub.key(), nextId(), actor);
                      return new TurnReceipt(target.session(), sub.threadId(), 1L, nextId());
                    });
              })
          .when(turnSubmissions)
          .submit(any(), any(), any(), any());

      assertForbidden(send.execute(checked(s, sendArgs(s, target.threadId()))));
      assertEquals(0, ledger.listBySourceControl(s.control()).size());
      assertEquals(targetBefore, commandCount(target.threadId()));
    }
  }

  @Test
  void lastConcurrencySlotAndLastTotalSlotAreAtomicUnderRealContention() throws Exception {
    // Concurrency: 3 busy target controls already, 4 concurrent admissions compete for the 4th
    // slot.
    Source s = source(true);
    for (int i = 0; i < 3; i++) {
      RootFixture busy = targetRoot(s.space(), s.actor(), s.env());
      UUID key = UUID.randomUUID();
      Long control = nextId();
      insertCommandInternal(busy.threadId(), 1L, key, control, s.actor());
      ledger.insert(
          new ChatSpaceDelegationLedger.Entry(
              s.control(),
              key,
              "a".repeat(64),
              s.thread(),
              s.actor(),
              s.space(),
              busy.threadId(),
              1L,
              control,
              true));
    }
    List<RootFixture> targets = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      targets.add(targetRoot(s.space(), s.actor(), s.env()));
    }
    List<ExecutionResult> results =
        raceDispatches(
            targets.stream()
                .map(
                    t ->
                        (Callable<ExecutionResult>)
                            () -> send.execute(admitted(s.execution(), sendArgs(s, t.threadId()))))
                .toList());
    assertOneAdmission(results, "DELEGATION_CONCURRENCY_EXCEEDED");
    assertEquals(4, ledger.listBySourceControl(s.control()).size());
    var another = targetRoot(s.space(), s.actor(), s.env());
    assertConflict(
        "DELEGATION_CONCURRENCY_EXCEEDED",
        send.execute(admitted(s.execution(), sendArgs(s, another.threadId()))));
    verify(turnSubmissions, times(4)).submit(any(), any(), any(), any());

    // Total: 7 rows for source control C1, 4 concurrent admissions compete for the 8th slot.
    Source s2 = source(true);
    for (int i = 0; i < 7; i++) {
      RootFixture idle = targetRoot(s2.space(), s2.actor(), s2.env());
      Long completedControl = nextId();
      UUID key = UUID.randomUUID();
      insertCommandInternal(idle.threadId(), 1, key, completedControl, s2.actor());
      jdbc.sql(
              "update harness_thread_command set cancelled_at = now(), stop_request_id = :stop where thread_id = :t")
          .param("stop", UUID.randomUUID())
          .param("t", idle.threadId())
          .update();
      ledger.insert(
          new ChatSpaceDelegationLedger.Entry(
              s2.control(),
              key,
              "b".repeat(64),
              s2.thread(),
              s2.actor(),
              s2.space(),
              idle.threadId(),
              1L,
              completedControl,
              false));
    }
    List<RootFixture> targets2 = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      targets2.add(targetRoot(s2.space(), s2.actor(), s2.env()));
    }
    List<ExecutionResult> totalResults =
        raceDispatches(
            targets2.stream()
                .map(
                    t ->
                        (Callable<ExecutionResult>)
                            () ->
                                send.execute(admitted(s2.execution(), sendArgs(s2, t.threadId()))))
                .toList());
    assertOneAdmission(totalResults, "DELEGATION_LIMIT_EXCEEDED");
    assertEquals(8, ledger.listBySourceControl(s2.control()).size());
    assertConflict(
        "DELEGATION_LIMIT_EXCEEDED",
        branch.execute(admitted(s2.execution(), branchArgs(s2, s2.thread(), s2.head()))));
    verifyNoInteractions(sessionCreation);

    // A new control on the SAME source Thread has a fresh quota (not permanently capped by Thread).
    Long newControl = switchOpenTurnControl(s2.thread(), s2.thread());
    Execution newExecution =
        new Execution(
            newControl,
            s2.actor(),
            s2.session(),
            s2.session(),
            s2.thread(),
            s2.space(),
            s2.env(),
            CWD,
            s2.agent());
    RootFixture freshTarget = targetRoot(s2.space(), s2.actor(), s2.env());
    assertSuccess(
        send.execute(admitted(newExecution, sendArgsFor(newExecution, freshTarget.threadId()))));
  }

  @Test
  void expiredExecutionCannotCommitAfterPreparation() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    AtomicBoolean active = new AtomicBoolean(true);
    doAnswer(
            inv -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              active.set(false);
              return invokeDefaultSend(inv);
            })
        .when(turnSubmissions)
        .submit(any(), any(), any(), any());
    assertForbidden(
        send.execute(
            new ExecutionRequest(
                s.execution(), nextId(), sendArgs(s, target.threadId()), "op", null, active::get)));
    verify(turnSubmissions).submit(any(), any(), any(), any());
    assertEquals(0, commandCount(target.threadId()));
    assertTrue(ledger.listBySourceControl(s.control()).isEmpty());
  }

  @Test
  void concurrentExactRetryReturnsOneReceiptAndWritesOnce() throws Exception {
    Source source = source(true);
    RootFixture target = targetRoot(source.space(), source.actor(), source.env());
    List<String> args = sendArgs(source, target.threadId());
    Callable<ExecutionResult> submit = () -> send.execute(admitted(source.execution(), args));
    var results = raceDispatches(List.of(submit, submit, submit, submit));
    for (var result : results) {
      assertSuccess(result);
      assertEquals(results.getFirst().getResultJson(), result.getResultJson());
    }
    assertEquals(1, commandCount(target.threadId()));
    assertEquals(1, ledger.listBySourceControl(source.control()).size());
  }

  private List<ExecutionResult> raceDispatches(List<Callable<ExecutionResult>> calls)
      throws Exception {
    // Force every contender past preflight before any can enter the admission transaction.
    var barrier = new CyclicBarrier(calls.size());
    doAnswer(
            inv -> {
              barrier.await(10, TimeUnit.SECONDS);
              return invokeDefaultSend(inv);
            })
        .when(turnSubmissions)
        .submit(any(), any(), any(), any());
    ExecutorService pool = Executors.newFixedThreadPool(calls.size());
    try {
      List<CompletableFuture<ExecutionResult>> futures = new ArrayList<>();
      for (var call : calls) {
        futures.add(
            CompletableFuture.supplyAsync(
                () -> {
                  try {
                    return call.call();
                  } catch (Exception e) {
                    throw new IllegalStateException(e);
                  }
                },
                pool));
      }
      List<ExecutionResult> out = new ArrayList<>();
      for (var f : futures) {
        out.add(f.get(15, TimeUnit.SECONDS));
      }
      return out;
    } finally {
      pool.shutdownNow();
      installDefaultSendStub();
    }
  }

  private Long switchOpenTurnControl(Long thread, Long ownerThread) {
    Long newControl = nextId();
    Long head =
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", thread)
            .query(Long.class)
            .single();
    jdbc.sql(
            """
        insert into harness_control_authorization
        (control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
         environment_id, environment_owner_id, cwd, delegation_path)
        select :c, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
         environment_id, environment_owner_id, cwd, delegation_path
        from harness_control_authorization where control_id = cast((select payload ->> 'identity' from harness_entry where id = :head) as bigint)
        """)
        .param("c", newControl)
        .param("head", head)
        .update();
    jdbc.sql(
            "update harness_entry set payload = jsonb_set(payload, '{identity}', to_jsonb(cast(:c as text)))"
                + " where id = :head")
        .param("c", newControl.toString())
        .param("head", head)
        .update();
    return newControl;
  }

  @Test
  void recursionAndQuotaArePerControlAndNewUserControlRestoresEligibility() {
    Source s = source(true);
    Long targetAgent = agent(s.actor(), s.env(), true);
    RootFixture t =
        seedRootFixture(s.space(), s.actor(), s.env(), targetAgent, s.actor(), true, List.of());
    Long oldControl = t.control();
    insertCommandInternal(t.threadId(), 1, UUID.randomUUID(), oldControl, s.actor());
    // Mark t's current control as a previously delegated target control.
    ledger.insert(
        new ChatSpaceDelegationLedger.Entry(
            s.control(),
            UUID.randomUUID(),
            "c".repeat(64),
            s.thread(),
            s.actor(),
            s.space(),
            t.threadId(),
            1L,
            oldControl,
            true));

    Execution delegatedControlExecution =
        new Execution(
            oldControl,
            s.actor(),
            t.session(),
            t.session(),
            t.threadId(),
            s.space(),
            s.env(),
            CWD,
            targetAgent);
    RootFixture victim = targetRoot(s.space(), s.actor(), s.env());
    assertForbidden(
        send.execute(
            admitted(
                delegatedControlExecution,
                sendArgsFor(delegatedControlExecution, victim.threadId()))));
    verifyNoInteractions(turnSubmissions);
    assertEquals(1, ledger.listBySourceControl(s.control()).size());

    // New user execution on the SAME Thread T has a new source control id -> delegation eligibility
    // restored.
    Long freshControl = switchOpenTurnControl(t.threadId(), t.threadId());
    Execution userExecution =
        new Execution(
            freshControl,
            s.actor(),
            t.session(),
            t.session(),
            t.threadId(),
            s.space(),
            s.env(),
            CWD,
            targetAgent);
    assertSuccess(
        send.execute(admitted(userExecution, sendArgsFor(userExecution, victim.threadId()))));
    assertEquals(1, ledger.listBySourceControl(freshControl).size());
  }

  @Test
  void sourceThreadDeletionPreservesRecursionLineageAndTargetDeletionCascades() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    Long targetControl = nextId();
    insertCommandInternal(target.threadId(), 1, UUID.randomUUID(), targetControl, s.actor());
    ledger.insert(
        new ChatSpaceDelegationLedger.Entry(
            s.control(),
            UUID.randomUUID(),
            "d".repeat(64),
            s.thread(),
            s.actor(),
            s.space(),
            target.threadId(),
            1L,
            targetControl,
            true));

    jdbc.sql("delete from harness_thread where id = :id").param("id", s.thread()).update();
    assertEquals(1, ledger.listBySourceControl(s.control()).size());
    assertEquals(null, ledger.listBySourceControl(s.control()).getFirst().sourceThreadId());
    assertTrue(
        ledger.isDelegatedTargetControl(targetControl),
        "Source deletion must not unlock target recursion");

    jdbc.sql("delete from harness_thread_command where thread_id = :id")
        .param("id", target.threadId())
        .update();
    jdbc.sql("delete from harness_thread where id = :id").param("id", target.threadId()).update();
    assertEquals(
        0,
        ledger.listBySourceControl(s.control()).size(),
        "Target deep delete cascades ledger rows");
  }

  @Test
  void appendDoesNotGrantStopAndPreexistingCommandKeyCannotBeClaimed() {
    Source s = source(true);
    RootFixture activeTarget =
        seedRootFixture(s.space(), s.actor(), s.env(), s.agent(), s.actor(), true, List.of());
    Long foreignControl = activeTarget.control();
    installDefaultSendStub();

    // Append into an active control started by someone else.
    var appended =
        send.execute(
            admitted(
                s.execution(),
                List.of(
                    activeTarget.threadId().toString(),
                    "--key",
                    UUID.randomUUID().toString(),
                    "--message",
                    "steer",
                    "--control",
                    foreignControl.toString())));
    assertSuccess(appended);
    ChatSpaceDelegationLedger.Entry appendRow =
        ledger.listBySourceControl(s.control()).stream()
            .filter(e -> !e.startsControl())
            .findFirst()
            .orElseThrow();
    assertEquals(foreignControl, appendRow.targetControlId());

    // Appending does NOT authorize stopping the target control.
    when(threadService.stop(any(), any()))
        .thenThrow(DomainException.forbidden("DENIED", "not owned"));
    assertForbidden(
        stop.execute(
            admitted(
                s.execution(),
                stopArgs(UUID.randomUUID(), activeTarget.threadId(), foreignControl))));
    verify(threadService).stop(eq(new StudioPrincipal(s.actor(), StudioRole.USER)), any());

    // Pre-existing non-delegation command key cannot be claimed by --key.
    RootFixture t2 = targetRoot(s.space(), s.actor(), s.env());
    UUID existingKey = UUID.randomUUID();
    insertCommandInternal(t2.threadId(), 50L, existingKey, nextId(), s.actor());
    assertConflict(
        "IDEMPOTENCY_KEY_REUSED",
        send.execute(admitted(s.execution(), sendArgsWithKey(s, t2.threadId(), existingKey))));
    assertTrue(
        ledger.findByKey(s.control(), existingKey).isEmpty(),
        "Foreign pre-existing key must not be recorded");
    assertForbidden(
        wait.execute(
            admitted(
                s.execution(),
                List.of(t2.threadId().toString(), "--key", existingKey.toString()))));
  }

  @Test
  void sameKeyUnderDifferentSourceControlsIsTrackedSeparatelyPerControl() {
    Source s = source(true);
    RootFixture target1 = targetRoot(s.space(), s.actor(), s.env());
    UUID key = UUID.randomUUID();
    assertSuccess(
        send.execute(admitted(s.execution(), sendArgsWithKey(s, target1.threadId(), key))));
    verify(turnSubmissions, times(1)).submit(any(), any(), any(), any());

    Long otherControl = switchOpenTurnControl(s.thread(), s.thread());
    Execution otherExecution =
        new Execution(
            otherControl,
            s.actor(),
            s.session(),
            s.session(),
            s.thread(),
            s.space(),
            s.env(),
            CWD,
            s.agent());
    RootFixture target2 = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(admitted(otherExecution, sendArgsWithKey(s, target2.threadId(), key))));
    assertEquals(1, ledger.listBySourceControl(s.control()).size());
    assertEquals(1, ledger.listBySourceControl(otherControl).size());
  }

  @Test
  void waitChecksAuthorizationMembershipAndSameSpaceVisibilityBeforeReturningData()
      throws Exception {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    UUID key = UUID.randomUUID();
    assertSuccess(
        send.execute(admitted(s.execution(), sendArgsWithKey(s, target.threadId(), key))));
    ChatSpaceDelegationLedger.Entry row = ledger.listBySourceControl(s.control()).getFirst();
    List<String> waitArgs =
        List.of(target.threadId().toString(), "--key", key.toString(), "--timeout", "0");

    var ok = wait.execute(admitted(s.execution(), waitArgs));
    assertSuccess(ok);
    assertEquals("QUEUED", JSON.readTree(ok.getResultJson()).path("status").asString());
    assertEquals(
        row.commandKey().toString(), JSON.readTree(ok.getResultJson()).path("key").asString());
    assertForbidden(
        wait.execute(
            admitted(s.execution(), List.of(s.thread().toString(), "--key", key.toString()))));

    // authorized == false must forbid and return NO payload.
    var unauthorized =
        wait.execute(
            new ExecutionRequest(s.execution(), nextId(), waitArgs, "op", null, () -> false));
    assertForbidden(unauthorized);
    assertFalse(unauthorized.hasResultJson());

    // Different source_control_id on the same thread cannot track this command.
    Long otherControl = switchOpenTurnControl(s.thread(), s.thread());
    Execution otherExec =
        new Execution(
            otherControl,
            s.actor(),
            s.session(),
            s.session(),
            s.thread(),
            s.space(),
            s.env(),
            CWD,
            s.agent());
    assertForbidden(wait.execute(admitted(otherExec, waitArgs)));

    // Removing membership blocks wait even when authorized() is true.
    Long successor = user();
    addMember(s.space(), successor);
    jdbc.sql("update space set owner_user_id=? where id=?").params(successor, s.space()).update();
    jdbc.sql("delete from space_member where space_id = :space and user_id = :user")
        .param("space", s.space())
        .param("user", s.actor())
        .update();
    assertForbidden(wait.execute(admitted(s.execution(), waitArgs)));
    assertFalse(wait.execute(admitted(s.execution(), waitArgs)).hasResultJson());
  }

  @Test
  void sendAcrossSpacesRequiresCurrentTargetMembership() {
    Source s = source(true);
    Long space = space(user());
    addMember(space, s.actor());
    var target = targetRoot(space, s.actor(), s.env());
    var args = sendArgs(s, target.threadId());
    assertSuccess(send.execute(admitted(s.execution(), args)));
    jdbc.sql("delete from space_member where space_id=? and user_id=?")
        .params(space, s.actor())
        .update();
    assertForbidden(send.execute(admitted(s.execution(), args)));
  }

  @Test
  void waitRejectsCrossSpaceTargetPlacementChangeWithoutReturningData() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(
            admitted(s.execution(), sendArgsWithKey(s, target.threadId(), UUID.randomUUID()))));
    ChatSpaceDelegationLedger.Entry row = ledger.listBySourceControl(s.control()).getFirst();
    Long anotherSpace = space(user());
    jdbc.sql("update space_session set space_id=:other,folder_id=null where session_id=:session")
        .param("other", anotherSpace)
        .param("session", target.session())
        .update();
    assertForbidden(
        wait.execute(
            admitted(
                s.execution(),
                List.of(target.threadId().toString(), "--key", String.valueOf(row.commandKey())))));
  }

  @Test
  void waitWithoutHoldingTransactionObservesExternalApply() throws Exception {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(
            admitted(s.execution(), sendArgsWithKey(s, target.threadId(), UUID.randomUUID()))));
    ChatSpaceDelegationLedger.Entry row = ledger.listBySourceControl(s.control()).getFirst();

    var queued = new CountDownLatch(1);
    var states = new ArrayList<String>();
    HarnessPlacementQuery observing =
        new HarnessPlacementQuery(jdbc) {
          @Override
          public Optional<CommandProgress> commandBySequence(Long threadId, long sequence) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(target.threadId(), threadId);
            assertEquals(row.targetSequence(), sequence);
            var progress = super.commandBySequence(threadId, sequence);
            String state = progress.orElseThrow().state();
            states.add(state);
            if (state.equals("QUEUED")) {
              queued.countDown();
            }
            return progress;
          }
        };
    ChatSpaceDelegationService svc =
        new ChatSpaceDelegationService(
            mock(ChatSpaceSessionCreation.class),
            provider(turnSubmissions),
            provider(threadService),
            relations,
            access,
            observing,
            ledger,
            transactionManager,
            harnessRuntime(),
            mock(ChatSpaceForks.class),
            new HarnessTurnAuthorization(
                placements, relations, access, new ChatSpaceThreadWorkspaces(jdbc, placements)));
    ExecutionThreadWaitOperation op = new ExecutionThreadWaitOperation(svc, JSON);

    List<String> args =
        List.of(
            target.threadId().toString(),
            "--key",
            String.valueOf(row.commandKey()),
            "--timeout",
            "10");
    Long appliedEntry;
    ExecutionResult finished;
    try (var pool = Executors.newSingleThreadExecutor()) {
      var pending = pool.submit(() -> op.execute(admitted(s.execution(), args)));
      try {
        assertTrue(queued.await(5, TimeUnit.SECONDS));
        appliedEntry =
            applyCommandWithTurnStart(
                target.threadId(), row.targetSequence(), row.targetControlId());
        finished = pending.get(5, TimeUnit.SECONDS);
      } finally {
        pending.cancel(true);
      }
    }
    assertSuccess(finished);
    assertEquals("QUEUED", states.getFirst());
    assertEquals("APPLIED", states.getLast());
    JsonNode body = JSON.readTree(finished.getResultJson());
    assertEquals("APPLIED", body.path("status").asString());
    assertTrue(body.path("timedOut").isBoolean());
    assertFalse(body.path("timedOut").asBoolean());
    assertEquals(row.targetControlId().toString(), body.path("controlId").asString());
    assertEquals(appliedEntry.toString(), body.path("appliedEntryId").asString());
  }

  @Test
  void stopUsesWebOwnershipAndExactControlAcrossSources() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    Long targetControl = nextId();
    UUID key = UUID.randomUUID();
    doAnswer(
            inv -> {
              TurnSubmission sub = inv.getArgument(1);
              admissionTx.execute(
                  st -> {
                    inv.<Runnable>getArgument(2).run();
                    insertCommandInternal(
                        sub.threadId(),
                        nextSeq(sub.threadId()),
                        sub.key(),
                        targetControl,
                        s.actor());
                    inv.<Runnable>getArgument(3).run();
                    return null;
                  });
              return new TurnReceipt(
                  target.session(),
                  target.threadId(),
                  nextSeq(target.threadId()) - 1,
                  targetControl);
            })
        .when(turnSubmissions)
        .submit(any(), any(), any(), any());

    assertSuccess(
        send.execute(admitted(s.execution(), sendArgsWithKey(s, target.threadId(), key))));
    var dto = new HarnessThreadStopResultDTO();
    dto.setStatus(HarnessThreadStopResultDTO.Status.STOPPED);
    when(threadService.stop(any(), any()))
        .thenAnswer(
            inv -> {
              TurnStopCommand command = inv.getArgument(1);
              if (!command.controlId().equals(targetControl)) {
                throw DomainException.forbidden("DENIED", "wrong control");
              }
              return dto;
            });
    UUID stopKey = UUID.randomUUID();
    var active = new AtomicBoolean(true);
    assertForbidden(
        stop.execute(
            new ExecutionRequest(
                s.execution(),
                nextId(),
                stopArgs(stopKey, target.threadId(), targetControl),
                "thread.stop",
                null,
                () -> active.getAndSet(false))));
    verifyNoInteractions(threadService);
    assertSuccess(
        stop.execute(admitted(s.execution(), stopArgs(stopKey, target.threadId(), targetControl))));

    assertForbidden(
        stop.execute(
            admitted(s.execution(), stopArgs(UUID.randomUUID(), target.threadId(), nextId()))));
    Long otherControl = switchOpenTurnControl(s.thread(), s.thread());
    Execution otherSource =
        new Execution(
            otherControl,
            s.actor(),
            s.session(),
            s.session(),
            s.thread(),
            s.space(),
            s.env(),
            CWD,
            s.agent());
    assertSuccess(
        stop.execute(
            admitted(otherSource, stopArgs(UUID.randomUUID(), target.threadId(), targetControl))));

    ArgumentCaptor<TurnStopCommand> captor = ArgumentCaptor.forClass(TurnStopCommand.class);
    verify(threadService, times(3))
        .stop(eq(new StudioPrincipal(s.actor(), StudioRole.USER)), captor.capture());
    assertEquals(targetControl, captor.getAllValues().getFirst().controlId());
    assertEquals(stopKey, captor.getAllValues().getFirst().stopRequestId());
  }

  @Test
  void sourceControlAuthorizationChecksActorAgentDepthAndExactAnchor() {
    Source wrongActor = source(true);
    RootFixture targetA = targetRoot(wrongActor.space(), wrongActor.actor(), wrongActor.env());
    Long otherUser = user();
    jdbc.sql("update harness_control_authorization set actor_id = :other where control_id = :c")
        .param("other", otherUser)
        .param("c", wrongActor.control())
        .update();
    assertForbidden(
        send.execute(admitted(wrongActor.execution(), sendArgs(wrongActor, targetA.threadId()))));

    Source wrongAgent = source(true);
    RootFixture targetB = targetRoot(wrongAgent.space(), wrongAgent.actor(), wrongAgent.env());
    var missingAgent =
        new Execution(
            wrongAgent.control(),
            wrongAgent.actor(),
            wrongAgent.session(),
            wrongAgent.session(),
            wrongAgent.thread(),
            wrongAgent.space(),
            wrongAgent.env(),
            CWD,
            null);
    assertForbidden(send.execute(admitted(missingAgent, sendArgs(wrongAgent, targetB.threadId()))));
    Long otherAgent = agent(wrongAgent.actor(), wrongAgent.env(), true);
    jdbc.sql("update harness_control_authorization set agent_id = :agent where control_id = :c")
        .param("agent", otherAgent)
        .param("c", wrongAgent.control())
        .update();
    assertForbidden(
        send.execute(admitted(wrongAgent.execution(), sendArgs(wrongAgent, targetB.threadId()))));

    Source deepSource = source(true);
    RootFixture deepRoot =
        seedRootFixture(
            deepSource.space(),
            deepSource.actor(),
            deepSource.env(),
            deepSource.agent(),
            deepSource.actor(),
            true,
            List.of(deepSource.agent()));
    Execution deepExecution =
        new Execution(
            deepRoot.control(),
            deepSource.actor(),
            deepRoot.session(),
            deepRoot.session(),
            deepRoot.threadId(),
            deepSource.space(),
            deepSource.env(),
            CWD,
            deepSource.agent());
    RootFixture targetC = targetRoot(deepSource.space(), deepSource.actor(), deepSource.env());
    assertForbidden(
        send.execute(admitted(deepExecution, sendArgs(deepSource, targetC.threadId()))));

    Source wrongAnchor = source(true);
    Long sibling = nextId();
    jdbc.sql(
            "insert into harness_thread (id, session_id, parent_thread_id, head_entry_id, request_hash, name, root_thread_id, kind, execution_control, next_command_sequence, version)"
                + " select :id, session_id, null, head_entry_id, repeat('b', 64), :name, :id, 'USER', 'RUNNABLE', 1, 0"
                + " from harness_thread where id = :src")
        .param("id", sibling)
        .param("name", "sib-" + sibling.toString().substring(0, 8))
        .param("src", wrongAnchor.thread())
        .update();
    jdbc.sql("update harness_control_authorization set thread_id = :anchor where control_id = :c")
        .param("anchor", sibling)
        .param("c", wrongAnchor.control())
        .update();
    RootFixture targetD = targetRoot(wrongAnchor.space(), wrongAnchor.actor(), wrongAnchor.env());
    assertForbidden(
        send.execute(admitted(wrongAnchor.execution(), sendArgs(wrongAnchor, targetD.threadId()))));
    assertEquals(0, ledger.listBySourceControl(wrongActor.control()).size());
    assertEquals(0, ledger.listBySourceControl(wrongAgent.control()).size());
    assertEquals(0, ledger.listBySourceControl(deepRoot.control()).size());
    assertEquals(0, ledger.listBySourceControl(wrongAnchor.control()).size());
  }

  @Test
  void sameSpaceTwoDispatchesAreIndependentlyTrackableAndReplaySafe() throws Exception {
    Source s = source(true);
    RootFixture firstTarget = targetRoot(s.space(), s.actor(), s.env());
    RootFixture secondTarget = targetRoot(s.space(), s.actor(), s.env());
    UUID key1 = UUID.randomUUID();
    UUID key2 = UUID.randomUUID();
    List<String> args1 = sendArgsWithKey(s, firstTarget.threadId(), key1);
    List<String> args2 = sendArgsWithKey(s, secondTarget.threadId(), key2);

    var first = send.execute(admitted(s.execution(), args1));
    var second = send.execute(admitted(s.execution(), args2));
    assertSuccess(first);
    assertSuccess(second);
    JsonNode body1 = JSON.readTree(first.getResultJson());
    JsonNode body2 = JSON.readTree(second.getResultJson());
    assertEquals(firstTarget.threadId().toString(), body1.path("threadId").asString());
    assertEquals(secondTarget.threadId().toString(), body2.path("threadId").asString());
    assertEquals(1L, body1.path("commandSequence").asLong());
    assertEquals(1L, body2.path("commandSequence").asLong());
    assertFalse(body1.path("controlId").asString().equals(body2.path("controlId").asString()));

    assertEquals(
        first.getResultJson(), send.execute(admitted(s.execution(), args1)).getResultJson());
    assertEquals(
        second.getResultJson(), send.execute(admitted(s.execution(), args2)).getResultJson());
    verify(turnSubmissions, times(2)).submit(any(), any(), any(), any());
    assertEquals(1L, commandCount(firstTarget.threadId()));
    assertEquals(1L, commandCount(secondTarget.threadId()));
    List<ChatSpaceDelegationLedger.Entry> rows = ledger.listBySourceControl(s.control());
    assertEquals(2, rows.size());
    assertTrue(rows.stream().allMatch(r -> r.spaceId().equals(s.space())));

    Long control1 = Long.valueOf(body1.path("controlId").asString());
    Long appliedEntry = applyCommandWithTurnStart(firstTarget.threadId(), 1L, control1);
    Boolean cleared =
        jdbc.sql(
                "select payload is null from harness_thread_command where thread_id = :t and sequence = 1")
            .param("t", firstTarget.threadId())
            .query(Boolean.class)
            .single();
    assertTrue(cleared);

    var appliedWait =
        wait.execute(
            admitted(
                s.execution(),
                List.of(
                    firstTarget.threadId().toString(),
                    "--key",
                    key1.toString(),
                    "--timeout",
                    "5")));
    assertSuccess(appliedWait);
    JsonNode appliedBody = JSON.readTree(appliedWait.getResultJson());
    assertEquals("APPLIED", appliedBody.path("status").asString());
    assertFalse(appliedBody.path("timedOut").asBoolean());
    assertEquals(control1.toString(), appliedBody.path("controlId").asString());
    assertEquals(appliedEntry.toString(), appliedBody.path("appliedEntryId").asString());

    var queuedWait =
        wait.execute(
            admitted(
                s.execution(),
                List.of(
                    secondTarget.threadId().toString(),
                    "--key",
                    key2.toString(),
                    "--timeout",
                    "0")));
    assertSuccess(queuedWait);
    JsonNode queuedBody = JSON.readTree(queuedWait.getResultJson());
    assertEquals("QUEUED", queuedBody.path("status").asString());
    assertTrue(queuedBody.path("timedOut").asBoolean());
  }

  private static List<String> concatList(List<String> first, List<String> second) {
    List<String> out = new ArrayList<>(first);
    out.addAll(second);
    return out;
  }

  @Test
  void multilineRequestHashBoundariesAndStrictTimeoutRejectAmbiguityOrClamp() {
    Source s = source(true);
    RootFixture other =
        seedRootFixture(s.space(), s.actor(), s.env(), s.agent(), s.actor(), true, List.of());
    Long cut = appendContinuationEnd(other.session(), other.threadId(), other.head(), false);
    UUID key = UUID.randomUUID();
    List<String> first =
        List.of(
            other.threadId().toString(),
            "--key",
            key.toString(),
            "--name",
            "Hash",
            "--at",
            cut.toString(),
            "--message",
            "extra\nbody");
    List<String> different = new ArrayList<>(first);
    different.set(4, "Hash\nextra");
    different.set(8, "body");
    assertSuccess(branch.execute(admitted(s.execution(), first)));
    assertConflict("IDEMPOTENCY_KEY_REUSED", branch.execute(admitted(s.execution(), different)));
    assertEquals(1, ledger.listBySourceControl(s.control()).size());
    verify(sessionCreation, times(1))
        .branch(any(), any(), any(), any(), any(), any(), any(), any());
    UUID sendKey = UUID.randomUUID();

    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(admitted(s.execution(), sendArgsWithKey(s, target.threadId(), sendKey))));
    for (long badTimeout : List.of(-1L, 16L)) {
      DomainException failure =
          assertThrows(
              DomainException.class,
              () ->
                  service.threadWait(
                      s.execution(),
                      new ChatSpaceDelegationService.Wait(target.threadId(), sendKey, badTimeout),
                      () -> true));
      assertEquals("VALIDATION", failure.code().name());
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          wait.execute(
                  admitted(
                      s.execution(),
                      List.of(
                          target.threadId().toString(),
                          "--key",
                          sendKey.toString(),
                          "--timeout",
                          String.valueOf(badTimeout))))
              .getErrorCode());
    }
    assertSuccess(
        wait.execute(
            admitted(
                s.execution(),
                List.of(
                    target.threadId().toString(), "--key", sendKey.toString(), "--timeout", "0"))));
  }

  @Test
  void turnGapKeepsConcurrencySlotWhileFinishedOtherControlDoesNot() {
    Source s = source(true);
    List<RootFixture> targets = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      RootFixture t = targetRoot(s.space(), s.actor(), s.env());
      targets.add(t);
      assertSuccess(
          send.execute(
              admitted(s.execution(), sendArgsWithKey(s, t.threadId(), UUID.randomUUID()))));
    }
    RootFixture gapTarget = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(
            admitted(s.execution(), sendArgsWithKey(s, gapTarget.threadId(), UUID.randomUUID()))));
    ChatSpaceDelegationLedger.Entry gapRow =
        ledger.listBySourceControl(s.control()).stream()
            .filter(r -> r.targetThreadId().equals(gapTarget.threadId()))
            .findFirst()
            .orElseThrow();
    Long turnStart =
        applyCommandWithTurnStart(
            gapTarget.threadId(), gapRow.targetSequence(), gapRow.targetControlId());
    Long end = appendContinuationEnd(gapTarget.session(), gapTarget.threadId(), turnStart, true);
    assertEquals(
        end,
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", gapTarget.threadId())
            .query(Long.class)
            .single());
    assertTrue(placements.openTurnRow(gapTarget.threadId()).isEmpty());
    assertEquals(
        ThreadRuntimeStatus.RUNNING,
        harnessRuntime()
            .getThreadStatuses(List.of(gapTarget.threadId()))
            .getFirst()
            .runtimeStatus());

    RootFixture fifth = targetRoot(s.space(), s.actor(), s.env());
    assertConflict(
        "DELEGATION_CONCURRENCY_EXCEEDED",
        send.execute(admitted(s.execution(), sendArgs(s, fifth.threadId()))));
    assertEquals(4, ledger.listBySourceControl(s.control()).size());
    assertEquals(0, commandCount(fifth.threadId()));

    // Four ledger rows for already-finished old controls on threads now running other controls
    // must not consume concurrency slots.
    Source fresh = source(true);
    for (int i = 0; i < 4; i++) {
      RootFixture runningNew =
          seedRootFixture(
              fresh.space(),
              fresh.actor(),
              fresh.env(),
              fresh.agent(),
              fresh.actor(),
              true,
              List.of());
      Long oldControl = nextId();
      insertCommandInternal(
          runningNew.threadId(), 1L, UUID.randomUUID(), oldControl, fresh.actor());
      jdbc.sql(
              "update harness_thread_command set applied_entry_id = :entry, payload = null where thread_id = :t and sequence = 1")
          .param("entry", runningNew.head())
          .param("t", runningNew.threadId())
          .update();
      ledger.insert(
          new ChatSpaceDelegationLedger.Entry(
              fresh.control(),
              UUID.randomUUID(),
              "f".repeat(64),
              fresh.thread(),
              fresh.actor(),
              fresh.space(),
              runningNew.threadId(),
              1L,
              oldControl,
              true));
    }
    RootFixture fifthFresh = targetRoot(fresh.space(), fresh.actor(), fresh.env());
    assertSuccess(
        send.execute(admitted(fresh.execution(), sendArgs(fresh, fifthFresh.threadId()))));
  }

  private Long appendContinuationEnd(
      Long session, Long thread, Long turnStartId, boolean continueModel) {
    Long endId = nextId();
    Long parent =
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", thread)
            .query(Long.class)
            .single();
    harnessStore.transaction(
        tx -> {
          Long input = tx.nextId();
          Long answer = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      input,
                      session,
                      parent,
                      new MessagePayload(AgentMessage.user("task"), null, null),
                      tx.now()));
          tx.entries()
              .insert(
                  new Entry(
                      answer,
                      session,
                      input,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new TextMessageContent("partial"))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L)),
                          null),
                      tx.now()));
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      session,
                      answer,
                      new TurnEndPayload(
                          turnStartId, TurnEndOutcome.COMPLETED, continueModel, null),
                      tx.now()));
          return null;
        });
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :t")
        .param("head", endId)
        .param("t", thread)
        .update();
    return endId;
  }

  @Test
  void delegationAppendUsesRealThreadOperationAdmissionAndReplayIgnoresLaterOccupancy() {
    Source s = source(true);
    RootFixture active =
        seedRootFixture(s.space(), s.actor(), s.env(), s.agent(), s.actor(), true, List.of());
    ChatSpaceThreadOperations operations = new ChatSpaceThreadOperations(jdbc);
    ThreadOperationAdmission admission = new ThreadOperationAdmission(jdbc, operations);

    HarnessTurnAuthorization authz = mock(HarnessTurnAuthorization.class);
    AgentRuntimeReader readers = mock(AgentRuntimeReader.class);
    when(readers.readCurrent(any(), any(), any()))
        .thenAnswer(inv -> runtimeAgent(inv.getArgument(0)));
    when(readers.readCurrentAgent(any(), any()))
        .thenAnswer(inv -> runtimeAgent(inv.getArgument(0)));
    ModelImageCountLimitResolver limits = mock(ModelImageCountLimitResolver.class);
    HarnessCommandAcceptanceOrchestrator acceptance =
        mock(HarnessCommandAcceptanceOrchestrator.class);
    doAnswer(
            inv -> {
              TurnCommand.Append append = inv.getArgument(0);
              long seq = nextSeq(append.threadId());
              insertCommandInternal(
                  append.threadId(),
                  seq,
                  append.idempotencyKey(),
                  append.controlId(),
                  append.actorId());
              return new TurnReceipt(active.session(), append.threadId(), seq, append.controlId());
            })
        .when(acceptance)
        .submitTurn(any(), any(), any());

    HarnessTurnSubmissionService realSubmissions =
        new HarnessTurnSubmissionService(
            harnessRuntime(),
            authz,
            readers,
            acceptance,
            limits,
            transactionManager,
            mock(TurnPreparation.class),
            mock(TurnStartProbe.class),
            admission);
    ChatSpaceDelegationService svc =
        new ChatSpaceDelegationService(
            mock(ChatSpaceSessionCreation.class),
            provider(realSubmissions),
            provider(threadService),
            relations,
            access,
            placements,
            ledger,
            transactionManager,
            harnessRuntime(),
            mock(ChatSpaceForks.class),
            new HarnessTurnAuthorization(
                placements, relations, access, new ChatSpaceThreadWorkspaces(jdbc, placements)));
    ExecutionThreadSendOperation sendOp = new ExecutionThreadSendOperation(svc, JSON);
    UUID key = UUID.randomUUID();
    List<String> appendArgs =
        List.of(
            active.threadId().toString(),
            "--key",
            key.toString(),
            "--message",
            "steer",
            "--control",
            active.control().toString());

    Long opId = nextId();
    operations.acquire(
        s.actor(),
        s.space(),
        opId,
        ChatSpaceThreadOperations.KIND_WORKSPACE_REBUILD,
        List.of(active.threadId()));
    assertConflict(
        "THREAD_OPERATION_CONFLICT", sendOp.execute(admitted(s.execution(), appendArgs)));
    assertEquals(0, ledger.listBySourceControl(s.control()).size());
    assertEquals(0, commandCount(active.threadId()));

    operations.release(opId);
    var accepted = sendOp.execute(admitted(s.execution(), appendArgs));
    assertSuccess(accepted);
    assertEquals(1, commandCount(active.threadId()));

    Long opId2 = nextId();
    operations.acquire(
        s.actor(),
        s.space(),
        opId2,
        ChatSpaceThreadOperations.KIND_WORKSPACE_REBUILD,
        List.of(active.threadId()));
    var replayed = sendOp.execute(admitted(s.execution(), appendArgs));
    assertSuccess(replayed);
    assertEquals(accepted.getResultJson(), replayed.getResultJson());
    assertEquals(1, commandCount(active.threadId()));
    verify(acceptance, times(1)).submitTurn(any(), any(), any());
    operations.release(opId2);
  }

  @Test
  void realSessionCreationCatchesRevocationDuringHostPreparationWithoutHoldingOuterLocks()
      throws Exception {
    for (boolean revoke : List.of(true, false)) {
      Source s = source(true);
      Long targetAgent = agent(s.actor(), s.env(), false);
      UUID key = UUID.randomUUID();

      SessionCwdProbe probe = mock(SessionCwdProbe.class);
      HostStamp stamp = new HostStamp(new EnvironmentId(s.env()), UUID.randomUUID());
      when(probe.probe(eq(new EnvironmentId(s.env())), any()))
          .thenAnswer(
              inv -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                if (revoke) {
                  jdbc.sql("update agent set cli_permissions = '{READ}' where id = :agent")
                      .param("agent", s.agent())
                      .update();
                }
                return stamp;
              });
      HarnessCommandAcceptanceOrchestrator acceptance =
          mock(HarnessCommandAcceptanceOrchestrator.class);

      doAnswer(
              inv -> {
                Long sid = inv.getArgument(0);
                Long tid = inv.getArgument(1);
                seedRootFixtureCore(sid, tid, s.space(), s.actor(), s.env());
                inv.<Consumer<Long>>getArgument(5).accept(sid);
                return Optional.empty();
              })
          .when(acceptance)
          .createSession(any(), any(), any(), any(), isNull(), any(), isNull(), eq(s.space()));

      ChatSpaceSessionCreation realCreation =
          realSessionCreation(
              probe,
              mock(EnvironmentHostQueries.class),
              mock(HostWorkspace.class),
              mock(WorkspaceVersions.class),
              mock(TurnPreparation.class),
              acceptance);
      ChatSpaceDelegationService svc = buildService(realCreation);
      var result =
          new ExecutionSessionCreateOperation(svc, JSON)
              .execute(
                  new ExecutionRequest(
                      s.execution(),
                      nextId(),
                      List.of(
                          "--key",
                          key.toString(),
                          "--agent",
                          targetAgent.toString(),
                          "--environment",
                          s.env().toString(),
                          "--title",
                          "Real",
                          "--workspace-mode",
                          "EXISTING",
                          "--cwd",
                          "/real/dir"),
                      "op",
                      null, // Like HarnessExecutionLookup, the handle check must be able to open a
                      // Harness
                      // snapshot.
                      () ->
                          harnessRuntime()
                                      .getThreadStatuses(List.of(s.thread()))
                                      .getFirst()
                                      .runtimeStatus()
                                  == ThreadRuntimeStatus.RUNNING
                              && collaborate(s)));
      if (revoke) {
        assertForbidden(result);
        assertEquals(0, ledger.listBySourceControl(s.control()).size());
        Long placementsCount =
            jdbc.sql("select count(*) from space_session where cwd = '/real/dir'")
                .query(Long.class)
                .single();
        // Placement for this session must have rolled back with inner admission tx.
        Long ownPlaced =
            jdbc.sql(
                    "select count(*) from space_session where environment_id = :env and cwd = '/real/dir'")
                .param("env", s.env())
                .query(Long.class)
                .single();
        assertEquals(0L, ownPlaced, placementsCount + " placements must be rolled back");
      } else {
        assertSuccess(result);
        assertEquals(0, ledger.listBySourceControl(s.control()).size());
        Long ownPlaced =
            jdbc.sql(
                    "select count(*) from space_session where environment_id = :env and cwd = '/real/dir'")
                .param("env", s.env())
                .query(Long.class)
                .single();
        assertEquals(1L, ownPlaced);
      }
    }
  }

  private ChatSpaceSessionCreation realSessionCreation(
      SessionCwdProbe probe,
      EnvironmentHostQueries hosts,
      HostWorkspace workspace,
      WorkspaceVersions versions,
      TurnPreparation preparation,
      HarnessCommandAcceptanceOrchestrator acceptance) {
    var spaces =
        new ChatSpaceService(
            jdbc,
            new StudioUserLock(jdbc),
            relations,
            access,
            mock(ChatSpaceRevocations.class),
            mock(NotificationBus.class),
            event -> {},
            ChatSpaceTestIds::nextId);
    var workspaces = new ChatSpaceThreadWorkspaces(jdbc, placements);
    var agentRuntimes = mock(AgentRuntimeReader.class);
    when(agentRuntimes.resolve(any(), isNull()))
        .thenAnswer(inv -> runtimeAgent(inv.getArgument(0)));
    return new ChatSpaceSessionCreation(
        spaces,
        probe,
        access,
        new HarnessTurnAuthorization(placements, relations, access, workspaces),
        agentRuntimes,
        preparation,
        acceptance,
        harnessRuntime(),
        mock(ModelImageCountLimitResolver.class),
        jdbc,
        transactionManager,
        hosts,
        provider(workspace),
        versions,
        workspaces,
        new ThreadOperationAdmission(jdbc, new ChatSpaceThreadOperations(jdbc)),
        new ChatSpaceCreations(jdbc, transactionManager, ChatSpaceTestIds::nextId));
  }

  private static HarnessRuntime harnessRuntime() {
    return new HarnessRuntime(harnessStore, driverRegistry, () -> new CompactionConfig(20_000));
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

  private ChatSpaceDelegationService buildService(ChatSpaceSessionCreation creation) {
    return new ChatSpaceDelegationService(
        creation,
        provider(turnSubmissions),
        provider(threadService),
        relations,
        access,
        placements,
        ledger,
        transactionManager,
        harnessRuntime(),
        mock(ChatSpaceForks.class),
        new HarnessTurnAuthorization(
            placements, relations, access, new ChatSpaceThreadWorkspaces(jdbc, placements)));
  }

  private void installDefaultSessionCreationStubs(ChatSpaceSessionCreation creation) {
    Map<UUID, ChatSpaceSessionCreateDTO> requests = new HashMap<>();
    Map<UUID, ChatSpaceSessionCreatedDTO> receipts = new HashMap<>();
    doAnswer(
            inv -> {
              Long actor = inv.getArgument(0);
              Long space = inv.getArgument(1);
              UUID key = inv.getArgument(2);
              ChatSpaceSessionCreateDTO dto = inv.getArgument(3);
              if (receipts.containsKey(key)) {
                if (!dto.equals(requests.get(key))) {
                  throw DomainException.conflict("IDEMPOTENCY_KEY_REUSED", "different request");
                }
                return receipts.get(key);
              }
              Long sid = nextId();
              Long tid = nextId();

              return Objects.requireNonNull(
                  admissionTx.execute(
                      st -> {
                        inv.<Consumer<Long>>getArgument(4).accept(tid);
                        if (placements.threadControlRow(tid).isEmpty()) {
                          seedRootFixtureWithIds(sid, tid, space, actor, dto.environmentId());
                        }
                        requests.put(key, dto);
                        var receipt = new ChatSpaceSessionCreatedDTO(sid, tid);
                        receipts.put(key, receipt);
                        return receipt;
                      }));
            })
        .when(creation)
        .create(any(), any(), any(), any(), any(), any());
    doAnswer(
            inv -> {
              Long actor = inv.getArgument(0);
              Long space = inv.getArgument(1);
              Long source = inv.getArgument(2);
              UUID key = inv.getArgument(3);
              ChatSpaceBranchCreateDTO request = inv.getArgument(4);
              Long tid = nextId();
              Long session = placements.threadControlRow(source).orElseThrow().sessionId();
              var placement = relations.placement(session).orElseThrow();
              inv.<Consumer<Long>>getArgument(5).accept(tid);
              return Objects.requireNonNull(
                  admissionTx.execute(
                      st -> {
                        inv.<Consumer<Long>>getArgument(6).accept(tid);
                        var opening =
                            new OpeningTurn(
                                actor,
                                key,
                                null,
                                new AgentMessage(
                                    AgentMessageRole.USER,
                                    HarnessRuntimeRequestMapper.toUserMessageContents(
                                        request.contents())),
                                new TurnIdentity.AgentRef(request.agentId(), actor, "builtin"),
                                new TurnIdentity.Placement(
                                    placement.environmentId(),
                                    envOwnerOf(placement.environmentId()),
                                    placement.cwd()),
                                space,
                                null);
                        var receipt =
                            harnessRuntime()
                                .createExecutionBranch(
                                    source,
                                    request.expectedHeadEntryId(),
                                    request.turnEndEntryId(),
                                    tid,
                                    request.title(),
                                    opening,
                                    AcceptancePreflight.IDENTITY,
                                    null);
                        inv.<Consumer<Long>>getArgument(7).accept(tid);
                        return receipt;
                      }));
            })
        .when(creation)
        .branch(any(), any(), any(), any(), any(), any(), any(), any());
  }

  private void installDefaultSendStub() {
    doAnswer(inv -> invokeDefaultSend(inv))
        .when(turnSubmissions)
        .submit(any(), any(), any(), any());
  }

  private Object invokeDefaultSend(InvocationOnMock inv) {
    Long actor = inv.getArgument(0);
    TurnSubmission sub = inv.getArgument(1);
    Runnable before = inv.getArgument(2);
    Runnable after = inv.getArgument(3);
    return Objects.requireNonNull(
        admissionTx.execute(
            st -> {
              before.run();
              long seq = nextSeq(sub.threadId());
              Long targetControl = sub.controlId() != null ? sub.controlId() : nextId();
              insertCommandInternal(sub.threadId(), seq, sub.key(), targetControl, actor);
              after.run();
              return new TurnReceipt(
                  placements.threadControlRow(sub.threadId()).orElseThrow().sessionId(),
                  sub.threadId(),
                  seq,
                  targetControl);
            }));
  }

  private long nextSeq(Long thread) {
    return jdbc.sql(
            "select coalesce(max(sequence), 0) + 1 from harness_thread_command where thread_id = :t")
        .param("t", thread)
        .query(Long.class)
        .single();
  }

  private TurnIdentity controlIdentity(Long thread, Long controlId, Long actor) {
    Long session = placements.threadControlRow(thread).orElseThrow().sessionId();
    Long space = relations.placement(session).map(SpaceRelations.Placement::spaceId).orElse(null);
    return jdbc.sql(
            "select actor_id, space_id, agent_id, agent_owner_id, driver_id, environment_id,"
                + " environment_owner_id, cwd, delegation_path"
                + " from harness_control_authorization where control_id = :c")
        .param("c", controlId)
        .query(
            (rs, row) -> {
              Long env = rs.getObject("environment_id", Long.class);
              Object[] path = (Object[]) rs.getArray("delegation_path").getArray();
              List<Long> delegation = Arrays.stream(path).map(value -> (Long) value).toList();
              return new TurnIdentity(
                  controlId,
                  rs.getObject("actor_id", Long.class),
                  rs.getObject("space_id", Long.class),
                  new TurnIdentity.AgentRef(
                      rs.getObject("agent_id", Long.class),
                      rs.getObject("agent_owner_id", Long.class),
                      rs.getString("driver_id")),
                  env == null
                      ? null
                      : new TurnIdentity.Placement(
                          env,
                          rs.getObject("environment_owner_id", Long.class),
                          rs.getString("cwd")),
                  delegation);
            })
        .optional()
        .orElseGet(
            () ->
                new TurnIdentity(
                    controlId,
                    actor,
                    space,
                    new TurnIdentity.AgentRef(nextId(), actor, "builtin"),
                    null,
                    List.of()));
  }

  private void insertCommandInternal(Long thread, long seq, UUID key, Long controlId, Long actor) {
    Long existing =
        jdbc.sql(
                "select count(*) from harness_thread_command where thread_id = :t and sequence = :seq")
            .param("t", thread)
            .param("seq", seq)
            .query(Long.class)
            .single();
    if (existing > 0) {
      return;
    }
    TurnIdentity identity = controlIdentity(thread, controlId, actor);
    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("task"))),
            identity,
            null,
            null);
    harnessStore.transaction(
        tx -> {
          tx.threads().lock(thread);
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          thread,
                          seq,
                          payload,
                          key,
                          "d".repeat(64),
                          null,
                          null,
                          null,
                          tx.now(),
                          actor)));
          return null;
        });
  }

  private Long applyCommandWithTurnStart(Long thread, long sequence, Long controlId) {
    Long session = placements.threadControlRow(thread).orElseThrow().sessionId();
    Long parent =
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", thread)
            .query(Long.class)
            .single();
    Long actor =
        jdbc.sql("select actor_id from harness_control_authorization where control_id = :c")
            .param("c", controlId)
            .query(Long.class)
            .single();
    TurnIdentity identity = controlIdentity(thread, controlId, actor);
    BranchSettings settings = new BranchSettings(identity.agent().agentId(), null);
    Long entry = nextId();
    harnessStore.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      entry,
                      session,
                      parent,
                      TurnStartPayload.execution(TurnStartReason.INPUT, settings, thread, identity),
                      tx.now()));
          return null;
        });
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :t")
        .param("head", entry)
        .param("t", thread)
        .update();
    jdbc.sql(
            "update harness_thread_command set applied_entry_id = :entry, payload = null where thread_id = :t and sequence = :seq")
        .param("entry", entry)
        .param("t", thread)
        .param("seq", sequence)
        .update();
    return entry;
  }

  private static void assertOneAdmission(List<ExecutionResult> results, String rejection) {
    assertEquals(4, results.size());
    int admitted = 0;
    for (var result : results) {
      if (JSON.readTree(result.getResultJson()).has("code")) {
        assertConflict(rejection, result);
      } else {
        assertSuccess(result);
        admitted++;
      }
    }
    assertEquals(1, admitted, results.toString());
  }

  private static void assertSuccess(ExecutionResult result) {
    assertEquals(
        ExecutionErrorCode.EXECUTION_ERROR_CODE_UNSPECIFIED,
        result.getErrorCode(),
        result.getResultJson());
    assertTrue(result.hasResultJson());
    assertFalse(JSON.readTree(result.getResultJson()).has("code"), result.getResultJson());
  }

  private static void assertConflict(String code, ExecutionResult result) {
    var diagnostic = JSON.readTree(result.getResultJson());
    assertEquals(code, diagnostic.path("code").asString());
    assertEquals("NOT_STARTED", diagnostic.path("outcome").asString());
  }

  private static void assertForbidden(ExecutionResult result) {
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN, result.getErrorCode(), result.getResultJson());
    assertFalse(result.hasResultJson());
  }

  private static List<String> createArgs(Source s, RootFixture target) {
    return List.of(
        "--key",
        UUID.randomUUID().toString(),
        "--agent",
        s.agent().toString(),
        "--environment",
        s.env().toString(),
        "--title",
        "New",
        "--workspace-mode",
        "EXISTING",
        "--cwd",
        "/workspace/project");
  }

  private List<String> branchArgs(Source s, Long thread, Long head) {
    return List.of(
        thread.toString(),
        "--key",
        UUID.randomUUID().toString(),
        "--name",
        "Branch",
        "--message",
        "go",
        "--at",
        head.toString());
  }

  private List<String> sendArgs(Source s, Long targetThread) {
    return sendArgsWithKey(s, targetThread, UUID.randomUUID());
  }

  private List<String> sendArgsWithKey(Source s, Long targetThread, UUID key) {
    return List.of(
        targetThread.toString(),
        "--key",
        key.toString(),
        "--message",
        "go",
        "--head",
        nextId().toString(),
        "--agent",
        s.agent().toString());
  }

  private static List<String> stopArgs(UUID key, Long thread, Long control) {
    return List.of(thread.toString(), "--key", key.toString(), "--control", control.toString());
  }

  private List<String> sendArgsFor(Execution execution, Long targetThread) {
    Long agent =
        jdbc.sql(
                "select id from agent where owner_user_id = :o and 'COLLABORATE'=any(cli_permissions) limit 1")
            .param("o", execution.actor())
            .query(Long.class)
            .optional()
            .orElseGet(() -> nextId());
    return List.of(
        targetThread.toString(),
        "--key",
        UUID.randomUUID().toString(),
        "--message",
        "go",
        "--head",
        nextId().toString(),
        "--agent",
        agent.toString());
  }

  private long commandCount(Long thread) {
    return jdbc.sql("select count(*) from harness_thread_command where thread_id = :t")
        .param("t", thread)
        .query(Long.class)
        .single();
  }

  private Long user() {
    Long id = nextId();
    jdbc.sql(
            "insert into user_account(id,username,password_hash,role) values (:id,:name,'x','USER')")
        .param("id", id)
        .param("name", "u" + id)
        .update();
    return id;
  }

  private Long space(Long owner) {
    Long id = nextId();
    admissionTx.executeWithoutResult(
        status -> {
          jdbc.sql("insert into space(id,title,owner_user_id) values (:id,'Space',:owner)")
              .param("id", id)
              .param("owner", owner)
              .update();
          addMember(id, owner);
        });
    return id;
  }

  private void addMember(Long space, Long user) {
    jdbc.sql("insert into space_member(space_id,user_id) values (:space,:user)")
        .param("space", space)
        .param("user", user)
        .update();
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

  private Long agent(Long owner, Long env, boolean collaborate) {
    Long id = nextId();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,runtime,cli_permissions)"
                + " values (:id,:owner,:name,'local',:env,'claude', case when :allow then array['COLLABORATE'] else array['READ'] end)")
        .param("id", id)
        .param("owner", owner)
        .param("name", "ag-" + id)
        .param("env", env)
        .param("allow", collaborate)
        .update();
    return id;
  }

  private RootFixture targetRoot(Long space, Long owner, Long env) {
    return seedRootFixture(space, owner, env, agent(owner, env, false), owner, false, List.of());
  }

  private RootFixture seedRootFixture(
      Long space,
      Long actor,
      Long env,
      Long agent,
      Long agentOwner,
      boolean openTurn,
      List<Long> delegationPath) {
    Long session = nextId();
    Long thread = nextId();
    Long control = openTurn ? nextId() : null;
    Long rootEntryId = nextId();
    Long turnStartId = nextId();
    BranchSettings settings = new BranchSettings(agent, BuiltinExecution.of(nextId(), null));
    TurnIdentity identity =
        openTurn
            ? new TurnIdentity(
                control,
                actor,
                space,
                new TurnIdentity.AgentRef(agent, agentOwner, "builtin"),
                new TurnIdentity.Placement(env, envOwnerOf(env), CWD),
                delegationPath)
            : null;
    harnessStore.transaction(
        tx -> {
          Instant now = tx.now();
          tx.sessions().insert(new Session(session, "Session", now));
          tx.entries()
              .insert(new Entry(rootEntryId, session, null, new RootPayload(settings), now));
          Long head = rootEntryId;
          if (openTurn) {
            tx.entries()
                .insert(
                    new Entry(
                        turnStartId,
                        session,
                        rootEntryId,
                        TurnStartPayload.execution(
                            TurnStartReason.INPUT, settings, thread, identity),
                        now));
            head = turnStartId;
          }
          tx.threads()
              .insert(
                  new ThreadState(
                      thread,
                      session,
                      null,
                      head,
                      "c".repeat(64),
                      "T" + thread,
                      thread,
                      null,
                      ThreadKind.USER,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      100L,
                      0L,
                      now,
                      now));
          return null;
        });
    insertPlacement(space, session, env, actor, CWD);
    return new RootFixture(session, thread, openTurn ? turnStartId : rootEntryId, control);
  }

  private RootFixture seedRootFixtureWithIds(
      Long session, Long thread, Long space, Long actor, Long env) {
    RootFixture fixture = seedRootFixtureCore(session, thread, space, actor, env);
    insertPlacement(space, session, env, actor, CWD);
    return fixture;
  }

  private RootFixture seedRootFixtureCore(
      Long session, Long thread, Long space, Long actor, Long env) {
    Long rootEntryId = nextId();
    Long agent = agent(actor, env, false);
    BranchSettings settings = new BranchSettings(agent, BuiltinExecution.of(nextId(), null));
    harnessStore.transaction(
        tx -> {
          Instant now = tx.now();
          tx.sessions().insert(new Session(session, "Created", now));
          tx.entries()
              .insert(new Entry(rootEntryId, session, null, new RootPayload(settings), now));
          tx.threads()
              .insert(
                  new ThreadState(
                      thread,
                      session,
                      null,
                      rootEntryId,
                      "e".repeat(64),
                      Names.rootThreadName(),
                      thread,
                      null,
                      ThreadKind.USER,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      100L,
                      0L,
                      now,
                      now));
          return null;
        });
    return new RootFixture(session, thread, rootEntryId, null);
  }

  private void insertPlacement(Long space, Long session, Long env, Long actor, String cwd) {
    jdbc.sql(
            "insert into space_session (space_id, folder_id, position, session_id, environment_id, cwd, workspace_mode, created_by_user_id)"
                + " select :space,null, coalesce(max(position) + 1, 0), :session, :env, :cwd, 'EXISTING', :actor"
                + " from space_session where space_id = :space")
        .param("space", space)
        .param("session", session)
        .param("env", env)
        .param("cwd", cwd)
        .param("actor", actor)
        .update();
  }

  private Long envOwnerOf(Long env) {
    return jdbc.sql("select owner_user_id from environment where id = :id")
        .param("id", env)
        .query(Long.class)
        .single();
  }

  private Long seedSubagent(Source s) {
    Long thread = nextId();
    Long session = nextId();
    Long entryId = nextId();
    harnessStore.transaction(
        tx -> {
          Instant now = tx.now();
          tx.sessions().insert(new Session(session, "SubSession", now));
          tx.entries()
              .insert(
                  new Entry(
                      entryId,
                      session,
                      null,
                      new RootPayload(new BranchSettings(s.agent(), null)),
                      now));
          tx.threads()
              .insert(
                  new ThreadState(
                      thread,
                      session,
                      s.thread(),
                      entryId,
                      null,
                      "sub",
                      s.thread(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      100L,
                      0L,
                      now,
                      now));
          return null;
        });
    return thread;
  }
}
