package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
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
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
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
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper.TurnSubmission;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.http.TurnStartProbe;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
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
    access = new SpaceAccess(relations, users, jdbc, environments, agents);
    placements = new HarnessPlacementQuery(jdbc);
    ledger = new ChatSpaceDelegationLedger(jdbc);
    HarnessStore store =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactionManager, UUID::randomUUID, mock(NotificationBus.class));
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
            agents,
            placements,
            ledger,
            jdbc,
            transactionManager,
            harnessRuntime());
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
      UUID actor,
      UUID space,
      UUID env,
      UUID agent,
      UUID session,
      UUID thread,
      UUID control,
      UUID head,
      Execution execution) {}

  private record RootFixture(UUID session, UUID threadId, UUID head, @Nullable UUID control) {}

  private Source source(boolean allowDelegation) {
    UUID actor = user();
    UUID space = space(actor);
    UUID env = environment(actor);
    UUID agent = agent(actor, env, allowDelegation);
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
            null));
  }

  @Test
  void agentAllowDelegationSqlRequiresExplicitOwnerOptIn() {
    UUID owner = user();
    UUID member = user();
    UUID space = space(owner);
    addMember(space, member);
    UUID env = environment(owner);
    UUID agent = agent(owner, env, false);
    shareAgent(space, owner, agent);

    assertFalse(agents.allowsDelegation(owner, agent));
    jdbc.sql("update agent set allow_delegation = true where id = :id").param("id", agent).update();
    assertTrue(agents.allowsDelegation(owner, agent));
    assertFalse(agents.allowsDelegation(member, agent));

    jdbc.sql("update studio_user set disabled_at = current_timestamp where id = :id")
        .param("id", owner)
        .update();
    assertFalse(agents.allowsDelegation(owner, agent));
  }

  @Test
  void unqualifiedOrCrossSpaceSelfInternalRequestsRollBackTargetWrites() {
    Source denied = source(false);
    RootFixture t1 = targetRoot(denied.space(), denied.actor(), denied.env());
    long before = commandCount(t1.threadId());

    assertForbidden(create.execute(denied.execution(), createArgs(denied, t1)));
    assertForbidden(
        branch.execute(denied.execution(), branchArgs(denied, t1.threadId(), denied.head())));
    assertForbidden(send.execute(denied.execution(), sendArgs(denied, t1.threadId())));
    assertForbidden(
        stop.execute(
            denied.execution(), stopArgs(UUID.randomUUID(), t1.threadId(), UUID.randomUUID())));
    assertEquals(0, ledger.listBySourceControl(denied.control()).size());
    assertEquals(before, commandCount(t1.threadId()), "Business target write must roll back");

    Source s = source(true);
    UUID otherOwner = user();
    UUID foreignSpace = space(otherOwner);
    RootFixture foreign = targetRoot(foreignSpace, otherOwner, environment(otherOwner));
    assertForbidden(send.execute(s.execution(), sendArgs(s, foreign.threadId())));
    assertForbidden(
        branch.execute(s.execution(), branchArgs(s, foreign.threadId(), UUID.randomUUID())));
    UUID subagent = seedSubagent(s);
    assertForbidden(
        send.execute(
            s.execution(),
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--thread",
                subagent.toString(),
                "--message",
                "go",
                "--control",
                UUID.randomUUID().toString())));
    assertForbidden(send.execute(s.execution(), sendArgs(s, s.thread())));
    assertEquals(0, ledger.listBySourceControl(s.control()).size());
    verifyNoInteractions(threadService);
  }

  @Test
  void sessionCreateRequiresExplicitWorkspaceModeAndReplaysExactRequest() throws Exception {
    ChatSpaceSessionCreation creation = mock(ChatSpaceSessionCreation.class);
    ChatSpaceDelegationService svc = buildService(creation);
    ExecutionSessionCreateOperation op = new ExecutionSessionCreateOperation(svc, JSON);
    Source s = source(true);
    UUID targetAgent = agent(s.actor(), s.env(), false);
    UUID key = UUID.randomUUID();
    installSessionCreateAdmissionStub(creation);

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
            "--message",
            "line1\r\nline2\n\tindent",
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
            "NoMode",
            "--message",
            "go");
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        op.execute(s.execution(), missingMode).getErrorCode());
    var first = op.execute(s.execution(), args);
    assertSuccess(first);
    JsonNode body = JSON.readTree(first.getResultJson());
    assertEquals(1L, body.path("commandSequence").asLong());
    assertTrue(body.path("controlId").asString().length() == 36);

    var replay = op.execute(s.execution(), args);
    assertSuccess(replay);
    assertEquals(first.getResultJson(), replay.getResultJson());
    verify(creation, times(1)).create(any(), any(), any(), any(), any(), any());
    assertEquals(1, ledger.listBySourceControl(s.control()).size());
    ChatSpaceDelegationLedger.Entry row = ledger.listBySourceControl(s.control()).getFirst();
    assertEquals(s.control(), row.sourceControlId());
    assertTrue(row.startsControl());

    List<String> differentTitle = new ArrayList<>(args);
    differentTitle.set(differentTitle.indexOf("--title") + 1, "Different title");
    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        op.execute(s.execution(), differentTitle).getErrorCode());
    verify(creation, times(1)).create(any(), any(), any(), any(), any(), any());

    var managed =
        op.execute(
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
                "--message",
                "hi",
                "--workspace-mode",
                "MANAGED"));
    assertSuccess(managed);
    ArgumentCaptor<ChatSpaceSessionCreateDTO> captor =
        ArgumentCaptor.forClass(ChatSpaceSessionCreateDTO.class);
    verify(creation, times(2)).create(any(), any(), any(), captor.capture(), any(), any());
    assertEquals(WorkspaceMode.EXISTING, captor.getAllValues().get(0).workspaceMode());
    assertEquals(WorkspaceMode.MANAGED, captor.getAllValues().get(1).workspaceMode());
    assertEquals(null, captor.getAllValues().get(1).cwd());
    assertEquals(2, ledger.listBySourceControl(s.control()).size());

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
                "--message",
                "m",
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
                "--message",
                "m",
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
                "--message",
                "m",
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
                "--message",
                "m",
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
                "--message",
                "m",
                "--workspace-mode",
                "EXISTING",
                "--cwd",
                ""));
    for (List<String> bad : invalidCwd) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          op.execute(s.execution(), bad).getErrorCode());
    }
    assertEquals(2, ledger.listBySourceControl(s.control()).size());
    verify(creation, times(2)).create(any(), any(), any(), any(), any(), any());
  }

  @Test
  void threadBranchRecordsTargetAndReplaysExactRequestWithoutReopeningBusiness() {
    Source s = source(true);
    RootFixture sourceBranch = targetRoot(s.space(), s.actor(), s.env());
    UUID key = UUID.randomUUID();
    List<String> args =
        List.of(
            "--key",
            key.toString(),
            "--thread",
            sourceBranch.threadId().toString(),
            "--agent",
            s.agent().toString(),
            "--title",
            "Side quest",
            "--message",
            "branch msg",
            "--head",
            sourceBranch.head().toString());
    for (String forbiddenValue : List.of("false", "true")) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          branch
              .execute(
                  s.execution(), concatList(args, List.of("--use-current-files", forbiddenValue)))
              .getErrorCode());
    }
    assertEquals(0, ledger.listBySourceControl(s.control()).size());
    var first = branch.execute(s.execution(), args);
    assertSuccess(first);
    UUID expectedThread =
        ChatSpaceSessionCreation.id(
            "branch-thread", s.actor().toString() + sourceBranch.threadId().toString() + key);
    List<ChatSpaceDelegationLedger.Entry> rows = ledger.listBySourceControl(s.control());
    assertEquals(1, rows.size());
    assertEquals(expectedThread, rows.getFirst().targetThreadId());
    assertTrue(rows.getFirst().startsControl());

    var replay = branch.execute(s.execution(), args);
    assertSuccess(replay);
    assertEquals(first.getResultJson(), replay.getResultJson());
    assertEquals(1, ledger.listBySourceControl(s.control()).size());
    ArgumentCaptor<ChatSpaceBranchCreateDTO> dtoCaptor =
        ArgumentCaptor.forClass(ChatSpaceBranchCreateDTO.class);
    verify(sessionCreation, times(1))
        .branch(any(), any(), any(), any(), dtoCaptor.capture(), any(), any());
    assertFalse(dtoCaptor.getValue().useCurrentFiles());
  }

  @Test
  void concurrentSourceStopAndRevocationAreRecheckedInsideAdmissionAndRollback() throws Exception {
    for (boolean stopSource : List.of(true, false)) {
      Source s = source(true);
      RootFixture target = targetRoot(s.space(), s.actor(), s.env());
      long targetBefore = commandCount(target.threadId());

      doAnswer(
              inv -> {
                UUID actor = inv.getArgument(0);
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
                              "update agent set allow_delegation = false where id = '"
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
                          sub.threadId(),
                          nextSeq(sub.threadId()),
                          sub.key(),
                          UUID.randomUUID(),
                          actor);
                      return new TurnReceipt(
                          target.session(), sub.threadId(), 1L, UUID.randomUUID());
                    });
              })
          .when(turnSubmissions)
          .submit(any(), any(), any(), any());

      assertForbidden(send.execute(s.execution(), sendArgs(s, target.threadId())));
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
      UUID control = UUID.randomUUID();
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
        raceFour(
            targets.stream()
                .map(
                    t ->
                        (Callable<ExecutionResult>)
                            () -> {
                              awaitBarrier();
                              return send.execute(s.execution(), sendArgs(s, t.threadId()));
                            })
                .toList());
    long ok =
        results.stream()
            .filter(r -> r.getErrorCode() == ExecutionErrorCode.EXECUTION_ERROR_CODE_UNSPECIFIED)
            .count();
    assertEquals(1, ok, results.toString());
    assertEquals(4, ledger.listBySourceControl(s.control()).size());

    // Total: 7 rows for source control C1, 4 concurrent admissions compete for the 8th slot.
    Source s2 = source(true);
    for (int i = 0; i < 7; i++) {
      RootFixture idle = targetRoot(s2.space(), s2.actor(), s2.env());
      UUID completedControl = UUID.randomUUID();
      insertCommandInternal(idle.threadId(), 1, UUID.randomUUID(), completedControl, s2.actor());
      jdbc.sql(
              "update harness_thread_command set cancelled_at = now(), stop_request_id = :stop where thread_id = :t")
          .param("stop", UUID.randomUUID())
          .param("t", idle.threadId())
          .update();
      ledger.insert(
          new ChatSpaceDelegationLedger.Entry(
              s2.control(),
              UUID.randomUUID(),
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
    CyclicBarrier raceBarrierHolder = raceBarrier;
    raceBarrier = new CyclicBarrier(4);
    try {
      List<ExecutionResult> totalResults =
          raceFourWithoutReset(
              targets2.stream()
                  .map(
                      t ->
                          (Callable<ExecutionResult>)
                              () -> {
                                raceBarrier.await(10, TimeUnit.SECONDS);
                                return send.execute(s2.execution(), sendArgs(s2, t.threadId()));
                              })
                  .toList());
      long okTotal =
          totalResults.stream()
              .filter(r -> r.getErrorCode() == ExecutionErrorCode.EXECUTION_ERROR_CODE_UNSPECIFIED)
              .count();
      assertEquals(1, okTotal, totalResults.toString());
    } finally {
      raceBarrier = raceBarrierHolder;
    }
    assertEquals(8, ledger.listBySourceControl(s2.control()).size());

    // A new control on the SAME source Thread has a fresh quota (not permanently capped by Thread).
    UUID newControl = switchOpenTurnControl(s2.thread(), s2.thread());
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
            null);
    RootFixture freshTarget = targetRoot(s2.space(), s2.actor(), s2.env());
    assertSuccess(send.execute(newExecution, sendArgsFor(newExecution, freshTarget.threadId())));
  }

  private CyclicBarrier raceBarrier;

  private List<ExecutionResult> raceFourWithoutReset(List<Callable<ExecutionResult>> calls)
      throws Exception {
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
    }
  }

  private List<ExecutionResult> raceFour(List<Callable<ExecutionResult>> calls) throws Exception {
    raceBarrier = new CyclicBarrier(calls.size());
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
    }
  }

  private void awaitBarrier() throws Exception {
    raceBarrier.await(10, TimeUnit.SECONDS);
  }

  private UUID switchOpenTurnControl(UUID thread, UUID ownerThread) {
    UUID newControl = UUID.randomUUID();
    UUID head =
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", thread)
            .query(UUID.class)
            .single();
    jdbc.sql(
            """
        insert into harness_control_authorization
        (control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
         environment_id, environment_owner_id, cwd, delegation_path, authorization_epoch)
        select :c, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
         environment_id, environment_owner_id, cwd, delegation_path, authorization_epoch
        from harness_control_authorization where control_id = cast((select payload ->> 'identity' from harness_entry where id = :head) as uuid)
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
    UUID targetAgent = agent(s.actor(), s.env(), true);
    RootFixture t =
        seedRootFixture(s.space(), s.actor(), s.env(), targetAgent, s.actor(), true, List.of());
    UUID oldControl = t.control();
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
            null);
    RootFixture victim = targetRoot(s.space(), s.actor(), s.env());
    assertForbidden(
        send.execute(
            delegatedControlExecution, sendArgsFor(delegatedControlExecution, victim.threadId())));
    assertEquals(1, ledger.listBySourceControl(s.control()).size());

    // New user execution on the SAME Thread T has a new source control id -> delegation eligibility
    // restored.
    UUID freshControl = switchOpenTurnControl(t.threadId(), t.threadId());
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
            null);
    assertSuccess(send.execute(userExecution, sendArgsFor(userExecution, victim.threadId())));
    assertEquals(1, ledger.listBySourceControl(freshControl).size());
  }

  @Test
  void sourceThreadDeletionPreservesRecursionLineageAndTargetDeletionCascades() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    UUID targetControl = UUID.randomUUID();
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
    UUID foreignControl = activeTarget.control();
    installDefaultSendStub();

    // Append into an active control started by someone else.
    var appended =
        send.execute(
            s.execution(),
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--thread",
                activeTarget.threadId().toString(),
                "--message",
                "steer",
                "--control",
                foreignControl.toString()));
    assertSuccess(appended);
    ChatSpaceDelegationLedger.Entry appendRow =
        ledger.listBySourceControl(s.control()).stream()
            .filter(e -> !e.startsControl())
            .findFirst()
            .orElseThrow();
    assertEquals(foreignControl, appendRow.targetControlId());

    // Appending does NOT authorize stopping the target control.
    assertForbidden(
        stop.execute(
            s.execution(), stopArgs(UUID.randomUUID(), activeTarget.threadId(), foreignControl)));
    verifyNoInteractions(threadService);

    // Pre-existing non-delegation command key cannot be claimed by --key.
    RootFixture t2 = targetRoot(s.space(), s.actor(), s.env());
    UUID existingKey = UUID.randomUUID();
    insertCommandInternal(t2.threadId(), 50L, existingKey, UUID.randomUUID(), s.actor());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        send.execute(s.execution(), sendArgsWithKey(s, t2.threadId(), existingKey)).getErrorCode());
    assertTrue(
        ledger.findByKey(s.control(), existingKey).isEmpty(),
        "Foreign pre-existing key must not be recorded");
    assertForbidden(
        wait.execute(
            s.execution(), List.of("--thread", t2.threadId().toString(), "--sequence", "50")));
  }

  @Test
  void sameKeyUnderDifferentSourceControlsIsTrackedSeparatelyPerControl() {
    Source s = source(true);
    RootFixture target1 = targetRoot(s.space(), s.actor(), s.env());
    UUID key = UUID.randomUUID();
    assertSuccess(send.execute(s.execution(), sendArgsWithKey(s, target1.threadId(), key)));
    verify(turnSubmissions, times(1)).submit(any(), any(), any(), any());

    UUID otherControl = switchOpenTurnControl(s.thread(), s.thread());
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
            null);
    RootFixture target2 = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(send.execute(otherExecution, sendArgsWithKey(s, target2.threadId(), key)));
    assertEquals(1, ledger.listBySourceControl(s.control()).size());
    assertEquals(1, ledger.listBySourceControl(otherControl).size());
  }

  @Test
  void waitChecksAuthorizationMembershipAndSameSpaceVisibilityBeforeReturningData()
      throws Exception {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    UUID key = UUID.randomUUID();
    assertSuccess(send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), key)));
    ChatSpaceDelegationLedger.Entry row = ledger.listBySourceControl(s.control()).getFirst();
    List<String> waitArgs =
        List.of(
            "--thread",
            target.threadId().toString(),
            "--sequence",
            String.valueOf(row.targetSequence()),
            "--timeout",
            "0");

    var ok = wait.execute(s.execution(), waitArgs);
    assertSuccess(ok);
    assertEquals("QUEUED", JSON.readTree(ok.getResultJson()).path("status").asString());

    // authorized == false must forbid and return NO payload.
    var unauthorized =
        wait.execute(s.execution(), waitArgs, "op", UUID.randomUUID(), null, () -> false);
    assertForbidden(unauthorized);
    assertFalse(unauthorized.hasResultJson());

    // Different source_control_id on the same thread cannot track this command.
    UUID otherControl = switchOpenTurnControl(s.thread(), s.thread());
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
            null);
    assertForbidden(wait.execute(otherExec, waitArgs));

    // Removing membership blocks wait even when authorized() is true.
    jdbc.sql("delete from chat_space_member where space_id = :space and user_id = :user")
        .param("space", s.space())
        .param("user", s.actor())
        .update();
    assertForbidden(wait.execute(s.execution(), waitArgs));
    assertFalse(wait.execute(s.execution(), waitArgs).hasResultJson());
  }

  @Test
  void waitRejectsCrossSpaceTargetPlacementChangeWithoutReturningData() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), UUID.randomUUID())));
    ChatSpaceDelegationLedger.Entry row = ledger.listBySourceControl(s.control()).getFirst();
    UUID anotherSpace = space(s.actor()); // Actor is a member, but not the execution's space.
    jdbc.sql("update chat_space_session set space_id = :other where session_id = :session")
        .param("other", anotherSpace)
        .param("session", target.session())
        .update();
    assertForbidden(
        wait.execute(
            s.execution(),
            List.of(
                "--thread",
                target.threadId().toString(),
                "--sequence",
                String.valueOf(row.targetSequence()))));
  }

  @Test
  void waitWithoutHoldingTransactionObservesExternalApply() throws Exception {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), UUID.randomUUID())));
    ChatSpaceDelegationLedger.Entry row = ledger.listBySourceControl(s.control()).getFirst();

    AtomicBoolean sawTransaction = new AtomicBoolean(false);
    HarnessPlacementQuery observing =
        new HarnessPlacementQuery(jdbc) {
          @Override
          public Optional<CommandProgress> commandBySequence(UUID threadId, long sequence) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
              sawTransaction.set(true);
            }
            return super.commandBySequence(threadId, sequence);
          }
        };
    ChatSpaceDelegationService svc =
        new ChatSpaceDelegationService(
            mock(ChatSpaceSessionCreation.class),
            provider(turnSubmissions),
            provider(threadService),
            relations,
            access,
            agents,
            observing,
            ledger,
            jdbc,
            transactionManager,
            harnessRuntime());
    ExecutionThreadWaitOperation op = new ExecutionThreadWaitOperation(svc, JSON);

    List<String> args =
        List.of(
            "--thread",
            target.threadId().toString(),
            "--sequence",
            String.valueOf(row.targetSequence()),
            "--timeout",
            "10");
    CompletableFuture<ExecutionResult> pending =
        CompletableFuture.supplyAsync(() -> op.execute(s.execution(), args));
    Thread.sleep(350);
    UUID appliedEntry =
        applyCommandWithTurnStart(target.threadId(), row.targetSequence(), row.targetControlId());
    ExecutionResult finished = pending.get(5, TimeUnit.SECONDS);
    assertSuccess(finished);
    assertFalse(sawTransaction.get());
    JsonNode body = JSON.readTree(finished.getResultJson());
    assertEquals("APPLIED", body.path("status").asString());
    assertFalse(body.path("timedOut").asBoolean());
    assertEquals(row.targetControlId().toString(), body.path("controlId").asString());
    assertEquals(appliedEntry.toString(), body.path("appliedEntryId").asString());
  }

  @Test
  void stopRequiresExactStartsControlUnderSameSourceControlAndIdempotentReplay() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    UUID targetControl = UUID.randomUUID();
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

    assertSuccess(send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), key)));
    var dto = new HarnessThreadStopResultDTO();
    dto.setStatus(HarnessThreadStopResultDTO.Status.STOPPED);
    when(threadService.stop(any(), any())).thenReturn(dto);
    UUID stopKey = UUID.randomUUID();
    assertSuccess(stop.execute(s.execution(), stopArgs(stopKey, target.threadId(), targetControl)));

    assertForbidden(
        stop.execute(
            s.execution(), stopArgs(UUID.randomUUID(), target.threadId(), UUID.randomUUID())));
    UUID otherControl = switchOpenTurnControl(s.thread(), s.thread());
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
            null);
    assertForbidden(
        stop.execute(otherSource, stopArgs(UUID.randomUUID(), target.threadId(), targetControl)));

    ArgumentCaptor<TurnStopCommand> captor = ArgumentCaptor.forClass(TurnStopCommand.class);
    verify(threadService, times(1))
        .stop(eq(new StudioPrincipal(s.actor(), StudioRole.USER)), captor.capture());
    assertEquals(targetControl, captor.getValue().controlId());
    assertEquals(stopKey, captor.getValue().stopRequestId());
  }

  @Test
  void sourceControlAuthorizationChecksActorAgentDepthAndExactAnchor() {
    Source wrongActor = source(true);
    RootFixture targetA = targetRoot(wrongActor.space(), wrongActor.actor(), wrongActor.env());
    UUID otherUser = user();
    jdbc.sql("update harness_control_authorization set actor_id = :other where control_id = :c")
        .param("other", otherUser)
        .param("c", wrongActor.control())
        .update();
    assertForbidden(send.execute(wrongActor.execution(), sendArgs(wrongActor, targetA.threadId())));

    Source wrongAgent = source(true);
    RootFixture targetB = targetRoot(wrongAgent.space(), wrongAgent.actor(), wrongAgent.env());
    UUID nonDelegateAgent = agent(wrongAgent.actor(), wrongAgent.env(), false);
    jdbc.sql("update harness_control_authorization set agent_id = :agent where control_id = :c")
        .param("agent", nonDelegateAgent)
        .param("c", wrongAgent.control())
        .update();
    assertForbidden(send.execute(wrongAgent.execution(), sendArgs(wrongAgent, targetB.threadId())));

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
            null);
    RootFixture targetC = targetRoot(deepSource.space(), deepSource.actor(), deepSource.env());
    assertForbidden(send.execute(deepExecution, sendArgs(deepSource, targetC.threadId())));

    Source wrongAnchor = source(true);
    UUID sibling = UUID.randomUUID();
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
        send.execute(wrongAnchor.execution(), sendArgs(wrongAnchor, targetD.threadId())));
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

    var first = send.execute(s.execution(), args1);
    var second = send.execute(s.execution(), args2);
    assertSuccess(first);
    assertSuccess(second);
    JsonNode body1 = JSON.readTree(first.getResultJson());
    JsonNode body2 = JSON.readTree(second.getResultJson());
    assertEquals(firstTarget.threadId().toString(), body1.path("threadId").asString());
    assertEquals(secondTarget.threadId().toString(), body2.path("threadId").asString());
    assertEquals(1L, body1.path("commandSequence").asLong());
    assertEquals(1L, body2.path("commandSequence").asLong());
    assertFalse(body1.path("controlId").asString().equals(body2.path("controlId").asString()));

    assertEquals(first.getResultJson(), send.execute(s.execution(), args1).getResultJson());
    assertEquals(second.getResultJson(), send.execute(s.execution(), args2).getResultJson());
    verify(turnSubmissions, times(2)).submit(any(), any(), any(), any());
    assertEquals(1L, commandCount(firstTarget.threadId()));
    assertEquals(1L, commandCount(secondTarget.threadId()));
    List<ChatSpaceDelegationLedger.Entry> rows = ledger.listBySourceControl(s.control());
    assertEquals(2, rows.size());
    assertTrue(rows.stream().allMatch(r -> r.spaceId().equals(s.space())));

    UUID control1 = UUID.fromString(body1.path("controlId").asString());
    UUID appliedEntry = applyCommandWithTurnStart(firstTarget.threadId(), 1L, control1);
    Boolean cleared =
        jdbc.sql(
                "select payload is null from harness_thread_command where thread_id = :t and sequence = 1")
            .param("t", firstTarget.threadId())
            .query(Boolean.class)
            .single();
    assertTrue(cleared);

    var appliedWait =
        wait.execute(
            s.execution(),
            List.of(
                "--thread", firstTarget.threadId().toString(),
                "--sequence", "1",
                "--timeout", "5"));
    assertSuccess(appliedWait);
    JsonNode appliedBody = JSON.readTree(appliedWait.getResultJson());
    assertEquals("APPLIED", appliedBody.path("status").asString());
    assertFalse(appliedBody.path("timedOut").asBoolean());
    assertEquals(control1.toString(), appliedBody.path("controlId").asString());
    assertEquals(appliedEntry.toString(), appliedBody.path("appliedEntryId").asString());

    var queuedWait =
        wait.execute(
            s.execution(),
            List.of(
                "--thread", secondTarget.threadId().toString(),
                "--sequence", "1",
                "--timeout", "0"));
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
    ChatSpaceSessionCreation creation = mock(ChatSpaceSessionCreation.class);
    ChatSpaceDelegationService svc = buildService(creation);
    ExecutionSessionCreateOperation op = new ExecutionSessionCreateOperation(svc, JSON);
    Source s = source(true);
    UUID key = UUID.randomUUID();
    installSessionCreateAdmissionStub(creation);

    List<String> first =
        List.of(
            "--key",
            key.toString(),
            "--agent",
            s.agent().toString(),
            "--environment",
            s.env().toString(),
            "--title",
            "Hash",
            "--message",
            "body",
            "--workspace-mode",
            "EXISTING",
            "--cwd",
            "/dir\nextra");
    List<String> collidingOld =
        List.of(
            "--key",
            key.toString(),
            "--agent",
            s.agent().toString(),
            "--environment",
            s.env().toString(),
            "--title",
            "Hash",
            "--message",
            "extra\nbody",
            "--workspace-mode",
            "EXISTING",
            "--cwd",
            "/dir");
    assertSuccess(op.execute(s.execution(), first));
    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        op.execute(s.execution(), collidingOld).getErrorCode());
    assertEquals(1, ledger.listBySourceControl(s.control()).size());
    verify(creation, times(1)).create(any(), any(), any(), any(), any(), any());

    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), UUID.randomUUID())));
    for (long badTimeout : List.of(-1L, 16L)) {
      DomainException failure =
          assertThrows(
              DomainException.class,
              () ->
                  svc.threadWait(
                      s.execution(),
                      new ChatSpaceDelegationService.Wait(target.threadId(), 1L, badTimeout),
                      () -> true));
      assertEquals("VALIDATION", failure.code().name());
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          wait.execute(
                  s.execution(),
                  List.of(
                      "--thread",
                      target.threadId().toString(),
                      "--sequence",
                      "1",
                      "--timeout",
                      String.valueOf(badTimeout)))
              .getErrorCode());
    }
    assertSuccess(
        wait.execute(
            s.execution(),
            List.of(
                "--thread", target.threadId().toString(), "--sequence", "1", "--timeout", "0")));
  }

  @Test
  void turnGapKeepsConcurrencySlotWhileFinishedOtherControlDoesNot() {
    Source s = source(true);
    List<RootFixture> targets = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      RootFixture t = targetRoot(s.space(), s.actor(), s.env());
      targets.add(t);
      assertSuccess(
          send.execute(s.execution(), sendArgsWithKey(s, t.threadId(), UUID.randomUUID())));
    }
    RootFixture gapTarget = targetRoot(s.space(), s.actor(), s.env());
    assertSuccess(
        send.execute(s.execution(), sendArgsWithKey(s, gapTarget.threadId(), UUID.randomUUID())));
    ChatSpaceDelegationLedger.Entry gapRow =
        ledger.listBySourceControl(s.control()).stream()
            .filter(r -> r.targetThreadId().equals(gapTarget.threadId()))
            .findFirst()
            .orElseThrow();
    UUID turnStart =
        applyCommandWithTurnStart(
            gapTarget.threadId(), gapRow.targetSequence(), gapRow.targetControlId());
    UUID end = appendContinuationEnd(gapTarget.session(), gapTarget.threadId(), turnStart, true);
    assertEquals(
        end,
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", gapTarget.threadId())
            .query(UUID.class)
            .single());
    assertTrue(placements.openTurnRow(gapTarget.threadId()).isEmpty());
    assertEquals(
        ThreadRuntimeStatus.RUNNING,
        harnessRuntime()
            .getThreadStatuses(List.of(gapTarget.threadId()))
            .getFirst()
            .runtimeStatus());

    RootFixture fifth = targetRoot(s.space(), s.actor(), s.env());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        send.execute(s.execution(), sendArgs(s, fifth.threadId())).getErrorCode());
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
      UUID oldControl = UUID.randomUUID();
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
    assertSuccess(send.execute(fresh.execution(), sendArgs(fresh, fifthFresh.threadId())));
  }

  private UUID appendContinuationEnd(
      UUID session, UUID thread, UUID turnStartId, boolean continueModel) {
    UUID endId = UUID.randomUUID();
    UUID parent =
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", thread)
            .query(UUID.class)
            .single();
    harnessStore.transaction(
        tx -> {
          UUID input = tx.nextId();
          UUID answer = tx.nextId();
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
            agents,
            placements,
            ledger,
            jdbc,
            transactionManager,
            harnessRuntime());
    ExecutionThreadSendOperation sendOp = new ExecutionThreadSendOperation(svc, JSON);
    UUID key = UUID.randomUUID();
    List<String> appendArgs =
        List.of(
            "--key",
            key.toString(),
            "--thread",
            active.threadId().toString(),
            "--message",
            "steer",
            "--control",
            active.control().toString());

    UUID opId = UUID.randomUUID();
    operations.acquire(
        s.actor(),
        s.space(),
        opId,
        ChatSpaceThreadOperations.KIND_WORKSPACE_REBUILD,
        List.of(active.threadId()));
    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        sendOp.execute(s.execution(), appendArgs).getErrorCode());
    assertEquals(0, ledger.listBySourceControl(s.control()).size());
    assertEquals(0, commandCount(active.threadId()));

    operations.release(opId);
    var accepted = sendOp.execute(s.execution(), appendArgs);
    assertSuccess(accepted);
    assertEquals(1, commandCount(active.threadId()));

    UUID opId2 = UUID.randomUUID();
    operations.acquire(
        s.actor(),
        s.space(),
        opId2,
        ChatSpaceThreadOperations.KIND_WORKSPACE_REBUILD,
        List.of(active.threadId()));
    var replayed = sendOp.execute(s.execution(), appendArgs);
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
      UUID targetAgent = agent(s.actor(), s.env(), false);
      UUID key = UUID.randomUUID();

      ChatSpaceService spaces =
          new ChatSpaceService(
              jdbc,
              new StudioUserLock(jdbc),
              relations,
              access,
              mock(ChatSpaceRevocations.class),
              mock(NotificationBus.class));
      SessionCwdProbe probe = mock(SessionCwdProbe.class);
      HostStamp stamp = new HostStamp(new EnvironmentId(s.env()), UUID.randomUUID());
      when(probe.probe(eq(new EnvironmentId(s.env())), any())).thenReturn(stamp);
      ThreadWorkspaces workspaces = new ChatSpaceThreadWorkspaces(jdbc, placements);
      HarnessTurnAuthorization authorization =
          new HarnessTurnAuthorization(placements, relations, access, workspaces);
      AgentRuntimeReader agentRuntimes = mock(AgentRuntimeReader.class);
      when(agentRuntimes.resolve(eq(targetAgent), isNull()))
          .thenAnswer(inv -> runtimeAgent(targetAgent));
      TurnPreparation preparation = mock(TurnPreparation.class);
      TurnPreparation.Selection selection = mock(TurnPreparation.Selection.class);
      when(preparation.select(any(), any(), any(), any(), any(), any())).thenReturn(selection);
      TurnPreparation.Prepared prepared = mock(TurnPreparation.Prepared.class);
      when(preparation.prepare(eq(selection), any()))
          .thenAnswer(
              inv -> {
                if (revoke) {
                  try (Connection c =
                          DriverManager.getConnection(
                              POSTGRES.getJdbcUrl(),
                              POSTGRES.getUsername(),
                              POSTGRES.getPassword());
                      Statement st = c.createStatement()) {
                    st.executeUpdate(
                        "update agent set allow_delegation = false where id = '" + s.agent() + "'");
                  } catch (SQLException e) {
                    throw new IllegalStateException(e);
                  }
                }
                return prepared;
              });
      when(preparation.freeze(eq(prepared), eq(selection))).thenReturn("{}");
      ModelImageCountLimitResolver limits = mock(ModelImageCountLimitResolver.class);
      HarnessCommandAcceptanceOrchestrator acceptance =
          mock(HarnessCommandAcceptanceOrchestrator.class);
      UUID targetControl = UUID.randomUUID();
      doAnswer(
              inv -> {
                UUID sid = inv.getArgument(0);
                UUID tid = inv.getArgument(1);
                @SuppressWarnings("unchecked")
                Consumer<UUID> placement = inv.getArgument(5);
                seedRootFixtureCore(sid, tid, s.space(), s.actor(), s.env());
                placement.accept(sid);
                insertCommandInternal(tid, 1L, key, targetControl, s.actor());
                return Optional.of(new TurnReceipt(sid, tid, 1L, targetControl));
              })
          .when(acceptance)
          .createSession(any(), any(), any(), any(), any(), any(), any(), any());

      ChatSpaceSessionCreation realCreation =
          new ChatSpaceSessionCreation(
              spaces,
              probe,
              access,
              authorization,
              agentRuntimes,
              preparation,
              acceptance,
              harnessRuntime(),
              limits,
              jdbc,
              transactionManager,
              mock(EnvironmentHostQueries.class),
              provider(mock(HostWorkspace.class)),
              mock(WorkspaceVersions.class),
              workspaces,
              new ThreadOperationAdmission(jdbc, new ChatSpaceThreadOperations(jdbc)));
      ChatSpaceDelegationService svc =
          new ChatSpaceDelegationService(
              realCreation,
              provider(turnSubmissions),
              provider(threadService),
              relations,
              access,
              agents,
              placements,
              ledger,
              jdbc,
              transactionManager,
              harnessRuntime());
      var result =
          new ExecutionSessionCreateOperation(svc, JSON)
              .execute(
                  s.execution(),
                  List.of(
                      "--key",
                      key.toString(),
                      "--agent",
                      targetAgent.toString(),
                      "--environment",
                      s.env().toString(),
                      "--title",
                      "Real",
                      "--message",
                      "hello",
                      "--workspace-mode",
                      "EXISTING",
                      "--cwd",
                      "/real/dir"));
      if (revoke) {
        assertForbidden(result);
        assertEquals(0, ledger.listBySourceControl(s.control()).size());
        Long placementsCount =
            jdbc.sql("select count(*) from chat_space_session where cwd = '/real/dir'")
                .query(Long.class)
                .single();
        // Placement for this session must have rolled back with inner admission tx.
        Long ownPlaced =
            jdbc.sql(
                    "select count(*) from chat_space_session where environment_id = :env and cwd = '/real/dir'")
                .param("env", s.env())
                .query(Long.class)
                .single();
        assertEquals(0L, ownPlaced, placementsCount + " placements must be rolled back");
      } else {
        assertSuccess(result);
        assertEquals(1, ledger.listBySourceControl(s.control()).size());
        Long ownPlaced =
            jdbc.sql(
                    "select count(*) from chat_space_session where environment_id = :env and cwd = '/real/dir'")
                .param("env", s.env())
                .query(Long.class)
                .single();
        assertEquals(1L, ownPlaced);
      }
    }
  }

  private static HarnessRuntime harnessRuntime() {
    return new HarnessRuntime(harnessStore, driverRegistry, () -> new CompactionConfig(20_000));
  }

  private AgentRuntime runtimeAgent(UUID agentId) {
    UUID owner =
        jdbc.sql("select owner_user_id from agent where id = :id")
            .param("id", agentId)
            .query(UUID.class)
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
        agents,
        placements,
        ledger,
        jdbc,
        transactionManager,
        harnessRuntime());
  }

  private void installDefaultSessionCreationStubs(ChatSpaceSessionCreation creation) {
    doAnswer(
            inv -> {
              UUID actor = inv.getArgument(0);
              UUID space = inv.getArgument(1);
              UUID key = inv.getArgument(2);
              ChatSpaceSessionCreateDTO dto = inv.getArgument(3);
              UUID sid = ChatSpaceSessionCreation.id("session", actor.toString() + space + key);
              UUID tid = ChatSpaceSessionCreation.id("thread", actor.toString() + space + key);
              return Objects.requireNonNull(
                  admissionTx.execute(
                      st -> {
                        inv.<Runnable>getArgument(4).run();
                        if (placements.threadControlRow(tid).isEmpty()) {
                          seedRootFixtureWithIds(sid, tid, space, actor, dto.environmentId());
                        }
                        insertCommandInternal(tid, nextSeq(tid), key, UUID.randomUUID(), actor);
                        inv.<Runnable>getArgument(5).run();
                        return new ChatSpaceSessionCreatedDTO(sid, tid, "1", key);
                      }));
            })
        .when(creation)
        .create(any(), any(), any(), any(), any(), any());
    doAnswer(
            inv -> {
              UUID actor = inv.getArgument(0);
              UUID space = inv.getArgument(1);
              UUID sourceThread = inv.getArgument(2);
              UUID key = inv.getArgument(3);
              UUID tid =
                  ChatSpaceSessionCreation.id(
                      "branch-thread", actor.toString() + sourceThread.toString() + key);
              UUID branchSession = UUID.randomUUID();
              UUID env =
                  jdbc.sql(
                          "select environment_id from chat_space_session where space_id = :s limit 1")
                      .param("s", space)
                      .query(UUID.class)
                      .single();
              return Objects.requireNonNull(
                  admissionTx.execute(
                      st -> {
                        inv.<Runnable>getArgument(5).run();
                        if (placements.threadControlRow(tid).isEmpty()) {
                          seedRootFixtureWithIds(branchSession, tid, space, actor, env);
                        }
                        insertCommandInternal(tid, nextSeq(tid), key, UUID.randomUUID(), actor);
                        inv.<Runnable>getArgument(6).run();
                        return new TurnReceipt(branchSession, tid, 1L, UUID.randomUUID());
                      }));
            })
        .when(creation)
        .branch(any(), any(), any(), any(), any(), any(), any());
  }

  private void installDefaultSendStub() {
    doAnswer(inv -> invokeDefaultSend(inv))
        .when(turnSubmissions)
        .submit(any(), any(), any(), any());
  }

  private Object invokeDefaultSend(InvocationOnMock inv) {
    UUID actor = inv.getArgument(0);
    TurnSubmission sub = inv.getArgument(1);
    Runnable before = inv.getArgument(2);
    Runnable after = inv.getArgument(3);
    return Objects.requireNonNull(
        admissionTx.execute(
            st -> {
              before.run();
              long seq = nextSeq(sub.threadId());
              UUID targetControl = sub.controlId() != null ? sub.controlId() : UUID.randomUUID();
              insertCommandInternal(sub.threadId(), seq, sub.key(), targetControl, actor);
              after.run();
              return new TurnReceipt(
                  placements.threadControlRow(sub.threadId()).orElseThrow().sessionId(),
                  sub.threadId(),
                  seq,
                  targetControl);
            }));
  }

  private void installSessionCreateAdmissionStub(ChatSpaceSessionCreation creation) {
    doAnswer(
            inv -> {
              UUID actor = inv.getArgument(0);
              UUID space = inv.getArgument(1);
              UUID key = inv.getArgument(2);
              ChatSpaceSessionCreateDTO dto = inv.getArgument(3);
              Runnable before = inv.getArgument(4);
              Runnable after = inv.getArgument(5);
              UUID sid = ChatSpaceSessionCreation.id("session", actor.toString() + space + key);
              UUID tid = ChatSpaceSessionCreation.id("thread", actor.toString() + space + key);
              return admissionTx.execute(
                  st -> {
                    before.run();
                    if (placements.threadControlRow(tid).isEmpty()) {
                      seedRootFixtureWithIds(sid, tid, space, actor, dto.environmentId());
                    }
                    insertCommandInternal(tid, nextSeq(tid), key, UUID.randomUUID(), actor);
                    after.run();
                    return new ChatSpaceSessionCreatedDTO(sid, tid, "1", key);
                  });
            })
        .when(creation)
        .create(any(), any(), any(), any(), any(), any());
    doAnswer(
            inv -> {
              UUID actor = inv.getArgument(0);
              UUID space = inv.getArgument(1);
              UUID sourceThread = inv.getArgument(2);
              UUID key = inv.getArgument(3);
              UUID tid =
                  ChatSpaceSessionCreation.id(
                      "branch-thread", actor.toString() + sourceThread.toString() + key);
              UUID branchSession = UUID.randomUUID();
              UUID env =
                  jdbc.sql(
                          "select environment_id from chat_space_session where space_id = :s limit 1")
                      .param("s", space)
                      .query(UUID.class)
                      .single();
              return Objects.requireNonNull(
                  admissionTx.execute(
                      st -> {
                        inv.<Runnable>getArgument(5).run();
                        if (placements.threadControlRow(tid).isEmpty()) {
                          seedRootFixtureWithIds(branchSession, tid, space, actor, env);
                        }
                        insertCommandInternal(tid, nextSeq(tid), key, UUID.randomUUID(), actor);
                        inv.<Runnable>getArgument(6).run();
                        return new TurnReceipt(branchSession, tid, 1L, UUID.randomUUID());
                      }));
            })
        .when(creation)
        .branch(any(), any(), any(), any(), any(), any(), any());
  }

  private long nextSeq(UUID thread) {
    return jdbc.sql(
            "select coalesce(max(sequence), 0) + 1 from harness_thread_command where thread_id = :t")
        .param("t", thread)
        .query(Long.class)
        .single();
  }

  private TurnIdentity controlIdentity(UUID thread, UUID controlId, UUID actor) {
    UUID session = placements.threadControlRow(thread).orElseThrow().sessionId();
    UUID space = relations.placement(session).map(SpaceRelations.Placement::spaceId).orElse(null);
    return jdbc.sql(
            "select actor_id, space_id, agent_id, agent_owner_id, driver_id, environment_id,"
                + " environment_owner_id, cwd, delegation_path, authorization_epoch"
                + " from harness_control_authorization where control_id = :c")
        .param("c", controlId)
        .query(
            (rs, row) -> {
              UUID env = rs.getObject("environment_id", UUID.class);
              Object[] path = (Object[]) rs.getArray("delegation_path").getArray();
              List<UUID> delegation = Arrays.stream(path).map(value -> (UUID) value).toList();
              return new TurnIdentity(
                  controlId,
                  rs.getObject("actor_id", UUID.class),
                  rs.getObject("space_id", UUID.class),
                  new TurnIdentity.AgentRef(
                      rs.getObject("agent_id", UUID.class),
                      rs.getObject("agent_owner_id", UUID.class),
                      rs.getString("driver_id")),
                  env == null
                      ? null
                      : new TurnIdentity.Placement(
                          env,
                          rs.getObject("environment_owner_id", UUID.class),
                          rs.getString("cwd")),
                  delegation,
                  rs.getLong("authorization_epoch"));
            })
        .optional()
        .orElseGet(
            () ->
                new TurnIdentity(
                    controlId,
                    actor,
                    space,
                    new TurnIdentity.AgentRef(UUID.randomUUID(), actor, "builtin"),
                    null,
                    List.of(),
                    currentEpoch()));
  }

  private void insertCommandInternal(UUID thread, long seq, UUID key, UUID controlId, UUID actor) {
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

  private UUID applyCommandWithTurnStart(UUID thread, long sequence, UUID controlId) {
    UUID session = placements.threadControlRow(thread).orElseThrow().sessionId();
    UUID parent =
        jdbc.sql("select head_entry_id from harness_thread where id = :t")
            .param("t", thread)
            .query(UUID.class)
            .single();
    UUID actor =
        jdbc.sql("select actor_id from harness_control_authorization where control_id = :c")
            .param("c", controlId)
            .query(UUID.class)
            .single();
    TurnIdentity identity = controlIdentity(thread, controlId, actor);
    BranchSettings settings = new BranchSettings(identity.agent().agentId(), null);
    UUID entry = UUID.randomUUID();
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

  private static String extractText(ChatSpaceSessionCreateDTO dto) {
    return JSON.readTree(JSON.writeValueAsString(dto.contents().getFirst()))
        .path("text")
        .asString();
  }

  private static void assertSuccess(ExecutionResult result) {
    assertEquals(
        ExecutionErrorCode.EXECUTION_ERROR_CODE_UNSPECIFIED,
        result.getErrorCode(),
        result.getResultJson());
    assertTrue(result.hasResultJson());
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
        "--message",
        "go",
        "--workspace-mode",
        "EXISTING",
        "--cwd",
        "/workspace/project");
  }

  private List<String> branchArgs(Source s, UUID thread, UUID head) {
    return List.of(
        "--key",
        UUID.randomUUID().toString(),
        "--thread",
        thread.toString(),
        "--agent",
        s.agent().toString(),
        "--title",
        "Branch",
        "--message",
        "go",
        "--head",
        head.toString());
  }

  private List<String> sendArgs(Source s, UUID targetThread) {
    return sendArgsWithKey(s, targetThread, UUID.randomUUID());
  }

  private List<String> sendArgsWithKey(Source s, UUID targetThread, UUID key) {
    return List.of(
        "--key",
        key.toString(),
        "--thread",
        targetThread.toString(),
        "--message",
        "go",
        "--head",
        UUID.randomUUID().toString(),
        "--agent",
        s.agent().toString());
  }

  private static List<String> stopArgs(UUID key, UUID thread, UUID control) {
    return List.of(
        "--key", key.toString(), "--thread", thread.toString(), "--control", control.toString());
  }

  private List<String> sendArgsFor(Execution execution, UUID targetThread) {
    UUID agent =
        jdbc.sql("select id from agent where owner_user_id = :o and allow_delegation limit 1")
            .param("o", execution.actor())
            .query(UUID.class)
            .optional()
            .orElseGet(() -> UUID.randomUUID());
    return List.of(
        "--key",
        UUID.randomUUID().toString(),
        "--thread",
        targetThread.toString(),
        "--message",
        "go",
        "--head",
        UUID.randomUUID().toString(),
        "--agent",
        agent.toString());
  }

  private long commandCount(UUID thread) {
    return jdbc.sql("select count(*) from harness_thread_command where thread_id = :t")
        .param("t", thread)
        .query(Long.class)
        .single();
  }

  private long currentEpoch() {
    return jdbc.sql("select coalesce(pg_sequence_last_value('studio_authorization_epoch'), 1)")
        .query(Long.class)
        .single();
  }

  private UUID user() {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role) values (:id,:name,'x','USER')")
        .param("id", id)
        .param("name", "u" + id.toString().replace("-", "").substring(0, 24))
        .update();
    return id;
  }

  private UUID space(UUID owner) {
    UUID id = UUID.randomUUID();
    jdbc.sql("insert into chat_space(id,title) values (:id,'Space')").param("id", id).update();
    jdbc.sql("insert into chat_space_member(space_id,user_id,role) values (:space,:user,'OWNER')")
        .param("space", id)
        .param("user", owner)
        .update();
    return id;
  }

  private void addMember(UUID space, UUID user) {
    jdbc.sql("insert into chat_space_member(space_id,user_id,role) values (:space,:user,'MEMBER')")
        .param("space", space)
        .param("user", user)
        .update();
  }

  private void shareAgent(UUID space, UUID owner, UUID agent) {
    jdbc.sql(
            "insert into chat_space_agent(space_id,agent_id,shared_by_user_id) values (:space,:agent,:owner)")
        .param("space", space)
        .param("agent", agent)
        .param("owner", owner)
        .update();
  }

  private UUID environment(UUID owner) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config) values (:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", owner)
        .param("name", "env-" + id.toString().substring(0, 8))
        .update();
    return id;
  }

  private UUID agent(UUID owner, UUID env, boolean allowDelegation) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,runtime,allow_delegation)"
                + " values (:id,:owner,:name,'local',:env,'claude',:allow)")
        .param("id", id)
        .param("owner", owner)
        .param("name", "ag-" + id.toString().substring(0, 8))
        .param("env", env)
        .param("allow", allowDelegation)
        .update();
    return id;
  }

  private RootFixture targetRoot(UUID space, UUID owner, UUID env) {
    return seedRootFixture(space, owner, env, agent(owner, env, false), owner, false, List.of());
  }

  private RootFixture seedRootFixture(
      UUID space,
      UUID actor,
      UUID env,
      UUID agent,
      UUID agentOwner,
      boolean openTurn,
      List<UUID> delegationPath) {
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID control = openTurn ? UUID.randomUUID() : null;
    UUID rootEntryId = UUID.randomUUID();
    UUID turnStartId = UUID.randomUUID();
    BranchSettings settings =
        new BranchSettings(agent, BuiltinExecution.of(UUID.randomUUID(), null));
    TurnIdentity identity =
        openTurn
            ? new TurnIdentity(
                control,
                actor,
                space,
                new TurnIdentity.AgentRef(agent, agentOwner, "builtin"),
                new TurnIdentity.Placement(env, envOwnerOf(env), CWD),
                delegationPath,
                currentEpoch())
            : null;
    harnessStore.transaction(
        tx -> {
          Instant now = tx.now();
          tx.sessions().insert(new Session(session, "Session", now));
          tx.entries()
              .insert(new Entry(rootEntryId, session, null, new RootPayload(settings), now));
          UUID head = rootEntryId;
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
                      "T" + thread.toString().substring(0, 8),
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
      UUID session, UUID thread, UUID space, UUID actor, UUID env) {
    RootFixture fixture = seedRootFixtureCore(session, thread, space, actor, env);
    insertPlacement(space, session, env, actor, CWD);
    return fixture;
  }

  private RootFixture seedRootFixtureCore(
      UUID session, UUID thread, UUID space, UUID actor, UUID env) {
    UUID rootEntryId = UUID.randomUUID();
    UUID agent = agent(actor, env, false);
    BranchSettings settings =
        new BranchSettings(agent, BuiltinExecution.of(UUID.randomUUID(), null));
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

  private void insertPlacement(UUID space, UUID session, UUID env, UUID actor, String cwd) {
    jdbc.sql(
            "insert into chat_space_session (space_id, position, session_id, environment_id, cwd, workspace_mode, created_by_user_id)"
                + " select :space, coalesce(max(position) + 1, 0), :session, :env, :cwd, 'EXISTING', :actor"
                + " from chat_space_session where space_id = :space")
        .param("space", space)
        .param("session", session)
        .param("env", env)
        .param("cwd", cwd)
        .param("actor", actor)
        .update();
  }

  private UUID envOwnerOf(UUID env) {
    return jdbc.sql("select owner_user_id from environment where id = :id")
        .param("id", env)
        .query(UUID.class)
        .single();
  }

  private UUID seedSubagent(Source s) {
    UUID thread = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    UUID entryId = UUID.randomUUID();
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
