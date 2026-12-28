package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.Names;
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
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.CommandProgress;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper.TurnSubmission;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
  private static JdbcClient jdbc;
  private static HarnessStore harnessStore;
  private static HarnessRuntime harness;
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
    jdbc = JdbcClient.create(dataSource);
    agents = new AgentAccessQuery(jdbc);
    EnvironmentAccessQuery environments = new EnvironmentAccessQuery(jdbc);
    relations = new ChatSpaceJdbcRelations(jdbc);
    StudioUserLock users = new StudioUserLock(jdbc);
    access = new SpaceAccess(relations, users, jdbc, environments, agents);
    placements = new HarnessPlacementQuery(jdbc);
    ledger = new ChatSpaceDelegationLedger(jdbc);
    harnessStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactionManager, UUID::randomUUID, mock(NotificationBus.class));
    harness =
        new HarnessRuntime(
            harnessStore,
            new DriverRegistry(
                new BuiltinAgentDriver(
                    (threadId, sessionId, path, preparation, preparationJson) -> null,
                    mock(ModelProcessor.class))),
            () -> new CompactionConfig(20_000));
  }

  @BeforeEach
  void freshMocks() {
    sessionCreation = mock(ChatSpaceSessionCreation.class);
    turnSubmissions = mock(HarnessTurnSubmissionService.class);
    threadService = mock(HarnessThreadService.class);
    service = buildService(placements);
    create = new ExecutionSessionCreateOperation(service, JSON);
    branch = new ExecutionThreadBranchOperation(service, JSON);
    send = new ExecutionThreadSendOperation(service, JSON);
    stop = new ExecutionThreadStopOperation(service, JSON);
    wait = new ExecutionThreadWaitOperation(service, JSON);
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

  private ChatSpaceDelegationService buildService(HarnessPlacementQuery query) {
    return new ChatSpaceDelegationService(
        sessionCreation,
        provider(turnSubmissions),
        provider(threadService),
        harness,
        relations,
        access,
        agents,
        query,
        ledger,
        jdbc,
        transactionManager);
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
        new Execution(root.control(), actor, root.session(), root.threadId(), space, env, CWD));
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
    assertFalse(agents.allowsDelegation(UUID.randomUUID(), agent));

    jdbc.sql("update studio_user set disabled_at = current_timestamp where id = :id")
        .param("id", owner)
        .update();
    assertFalse(agents.allowsDelegation(owner, agent));
    jdbc.sql("update studio_user set disabled_at = null where id = :id")
        .param("id", owner)
        .update();
    jdbc.sql("update agent set deleted_at = current_timestamp where id = :id")
        .param("id", agent)
        .update();
    assertFalse(agents.allowsDelegation(owner, agent));
  }

  @Test
  void writeOperationsRequireExplicitDelegationPermissionBeforeBusinessServices() {
    Source denied = source(false);
    RootFixture target = targetRoot(denied.space(), denied.actor(), denied.env());

    assertForbidden(
        create.execute(
            denied.execution(), createArgs(denied, denied.agent(), "/workspace/project")));
    assertForbidden(
        branch.execute(denied.execution(), branchArgs(denied, target.threadId(), denied.head())));
    assertForbidden(send.execute(denied.execution(), sendArgs(denied, target.threadId())));
    assertForbidden(
        stop.execute(
            denied.execution(), stopArgs(UUID.randomUUID(), target.threadId(), UUID.randomUUID())));

    verifyNoInteractions(sessionCreation, turnSubmissions, threadService);
    assertEquals(0, ledger.listBySource(denied.thread()).size());
  }

  @Test
  void crossSpaceInternalSelfAndRevokedMembershipAreDenied() {
    Source s = source(true);
    UUID otherOwner = user();
    UUID foreignSpace = space(otherOwner);
    UUID foreignEnv = environment(otherOwner);
    RootFixture foreign = targetRoot(foreignSpace, otherOwner, foreignEnv);

    assertForbidden(
        branch.execute(s.execution(), branchArgs(s, foreign.threadId(), UUID.randomUUID())));
    assertForbidden(send.execute(s.execution(), sendArgs(s, foreign.threadId())));
    assertForbidden(
        stop.execute(
            s.execution(), stopArgs(UUID.randomUUID(), foreign.threadId(), UUID.randomUUID())));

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
    assertForbidden(
        wait.execute(s.execution(), List.of("--thread", subagent.toString(), "--sequence", "1")));

    assertForbidden(send.execute(s.execution(), sendArgs(s, s.thread())));
    assertForbidden(
        stop.execute(s.execution(), stopArgs(UUID.randomUUID(), s.thread(), s.control())));
    verifyNoInteractions(sessionCreation, turnSubmissions, threadService);

    jdbc.sql("delete from chat_space_member where space_id = :space and user_id = :user")
        .param("space", s.space())
        .param("user", s.actor())
        .update();
    RootFixture sameSpaceTarget = targetRoot(s.space(), s.actor(), s.env());
    assertForbidden(send.execute(s.execution(), sendArgs(s, sameSpaceTarget.threadId())));
    verifyNoInteractions(turnSubmissions);
  }

  @Test
  void stoppedStaleOrInternalDelegationSourceCannotDispatch() {
    Source stale = source(true);
    Execution wrongControl =
        new Execution(
            UUID.randomUUID(),
            stale.actor(),
            stale.session(),
            stale.thread(),
            stale.space(),
            stale.env(),
            CWD);
    assertForbidden(
        send.execute(
            wrongControl,
            sendArgsFor(
                targetRoot(stale.space(), stale.actor(), stale.env()).threadId(), stale.agent())));

    Source stopped = source(true);
    jdbc.sql("update harness_thread set execution_control = 'STOPPED' where id = :id")
        .param("id", stopped.thread())
        .update();
    assertForbidden(
        send.execute(
            stopped.execution(),
            sendArgs(
                stopped, targetRoot(stopped.space(), stopped.actor(), stopped.env()).threadId())));

    // A non-empty delegationPath marks an internal subagent execution, never an outward
    // coordinator.
    UUID actor = user();
    UUID space = space(actor);
    UUID env = environment(actor);
    UUID agent = agent(actor, env, true);
    RootFixture internal =
        seedRootFixture(space, actor, env, agent, actor, true, List.of(UUID.randomUUID()));
    Execution internalExecution =
        new Execution(
            internal.control(), actor, internal.session(), internal.threadId(), space, env, CWD);
    RootFixture internalTarget = targetRoot(space, actor, env);
    assertForbidden(send.execute(internalExecution, sendArgsFor(internalTarget.threadId(), agent)));
    verifyNoInteractions(turnSubmissions);
  }

  @Test
  void sessionCreateExistingDirectoryRecordsAndReplaysWithoutSilentManagedFallback()
      throws Exception {
    Source s = source(true);
    UUID targetAgent = agent(s.actor(), s.env(), false);
    UUID key = UUID.randomUUID();
    UUID targetSession = UUID.randomUUID();
    UUID targetThread = UUID.randomUUID();
    UUID targetControl = UUID.randomUUID();
    AtomicBoolean seeded = new AtomicBoolean();

    when(sessionCreation.create(eq(s.actor()), eq(s.space()), eq(key), any()))
        .thenAnswer(
            inv -> {
              ChatSpaceSessionCreateDTO dto = inv.getArgument(3);
              assertEquals("/existing/dir", dto.cwd());
              assertEquals("line1\r\nline2\n\tindent", extractText(dto));
              if (Boolean.FALSE.equals(seeded.getAndSet(true))) {
                seedRootFixtureWithIds(targetSession, targetThread, s.space(), s.actor(), s.env());
              }
              insertTargetSessionAndCommand(
                  targetSession,
                  targetThread,
                  s.space(),
                  s.env(),
                  s.actor(),
                  1L,
                  key,
                  targetControl);
              return new ChatSpaceSessionCreatedDTO(targetSession, targetThread, "1", key);
            });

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
            "--cwd",
            "/existing/dir");
    var first = create.execute(s.execution(), args);
    assertSuccess(first);
    JsonNode body = JSON.readTree(first.getResultJson());
    assertEquals(1L, body.path("commandSequence").asLong());
    assertEquals(targetControl.toString(), body.path("controlId").asString());
    assertEquals(targetThread.toString(), body.path("threadId").asString());

    List<ChatSpaceDelegationLedger.Entry> rows = ledger.listBySource(s.thread());
    assertEquals(1, rows.size());
    ChatSpaceDelegationLedger.Entry row = rows.getFirst();
    assertEquals(s.control(), row.sourceControlId());
    assertEquals(key, row.commandKey());
    assertEquals(targetThread, row.targetThreadId());
    assertEquals(1L, row.targetSequence());
    assertEquals(targetControl, row.targetControlId());

    var replay = create.execute(s.execution(), args);
    assertSuccess(replay);
    assertEquals(first.getResultJson(), replay.getResultJson());
    assertEquals(1, ledger.listBySource(s.thread()).size());

    int beforeManaged = invocationsOf(sessionCreation, "create");
    var managed =
        create.execute(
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
                "hi"));
    assertEquals(ExecutionErrorCode.EXECUTION_UNAVAILABLE, managed.getErrorCode());
    assertEquals(beforeManaged, invocationsOf(sessionCreation, "create"));
    assertEquals(1, ledger.listBySource(s.thread()).size());
  }

  @Test
  void realSessionCreationAdmissionParticipatesInOuterDelegationTransaction() {
    Source s = source(true);
    UUID targetAgent = agent(s.actor(), s.env(), false);

    ChatSpaceService spaces =
        new ChatSpaceService(
            jdbc,
            new StudioUserLock(jdbc),
            relations,
            access,
            mock(ChatSpaceRevocations.class),
            mock(NotificationBus.class));
    SessionCwdProbe probe = mock(SessionCwdProbe.class);
    when(probe.probe(eq(new EnvironmentId(s.env())), eq("/real/dir")))
        .thenReturn(new HostStamp(new EnvironmentId(s.env()), UUID.randomUUID()));
    HarnessTurnAuthorization authorization =
        new HarnessTurnAuthorization(placements, relations, access);
    AgentRuntimeReader agentRuntimes = mock(AgentRuntimeReader.class);
    when(agentRuntimes.resolve(eq(targetAgent), isNull()))
        .thenAnswer(inv -> runtimeAgent(targetAgent));
    TurnPreparation preparation = mock(TurnPreparation.class);
    TurnPreparation.Selection selection = mock(TurnPreparation.Selection.class);
    when(preparation.select(any(), any(), any(), any(), any(), any())).thenReturn(selection);
    TurnPreparation.Prepared prepared = mock(TurnPreparation.Prepared.class);
    when(preparation.prepare(eq(selection), any())).thenReturn(prepared);
    when(preparation.freeze(eq(prepared), eq(selection))).thenReturn("{}");
    ModelImageCountLimitResolver limits = mock(ModelImageCountLimitResolver.class);
    HarnessCommandAcceptanceOrchestrator acceptance =
        mock(HarnessCommandAcceptanceOrchestrator.class);

    UUID key = UUID.randomUUID();
    UUID targetControl = UUID.randomUUID();
    when(acceptance.createSession(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              UUID sid = inv.getArgument(0);
              UUID tid = inv.getArgument(1);
              @SuppressWarnings("unchecked")
              Consumer<UUID> placement = inv.getArgument(5);
              AgentRuntime runtime = runtimeAgent(targetAgent);
              seedCreatedHarnessRootAndCommand(
                  sid, tid, key, targetControl, AgentRuntimeAdapter.ref(runtime));
              placement.accept(sid);
              return Optional.of(new TurnReceipt(sid, tid, 1L, targetControl));
            });

    ChatSpaceSessionCreation realCreation =
        new ChatSpaceSessionCreation(
            spaces,
            probe,
            access,
            authorization,
            agentRuntimes,
            preparation,
            acceptance,
            harness,
            limits,
            jdbc,
            transactionManager);
    ChatSpaceDelegationService realService =
        new ChatSpaceDelegationService(
            realCreation,
            provider(turnSubmissions),
            provider(threadService),
            harness,
            relations,
            access,
            agents,
            placements,
            ledger,
            jdbc,
            transactionManager);

    var result =
        new ExecutionSessionCreateOperation(realService, JSON)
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
                    "Real create",
                    "--message",
                    "hello real",
                    "--cwd",
                    "/real/dir"));
    assertSuccess(result);
    assertEquals(1, ledger.listBySource(s.thread()).size());
    UUID newSession =
        UUID.fromString(JSON.readTree(result.getResultJson()).path("sessionId").asString());
    Long placed =
        jdbc.sql(
                "select count(*) from chat_space_session where session_id = :s and space_id = :space and cwd = '/real/dir'")
            .param("s", newSession)
            .param("space", s.space())
            .query(Long.class)
            .single();
    assertEquals(1L, placed);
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

  private void seedCreatedHarnessRootAndCommand(
      UUID session, UUID thread, UUID key, UUID controlId, TurnIdentity.AgentRef agentRef) {
    UUID rootEntry = UUID.randomUUID();
    BranchSettings settings =
        new BranchSettings(agentRef.agentId(), BuiltinExecution.of(UUID.randomUUID(), null));
    harnessStore.transaction(
        tx -> {
          Instant now = tx.now();
          tx.sessions().insert(new Session(session, "Real create", now));
          tx.entries().insert(new Entry(rootEntry, session, null, new RootPayload(settings), now));
          tx.threads()
              .insert(
                  new ThreadState(
                      thread,
                      session,
                      null,
                      rootEntry,
                      "f".repeat(64),
                      Names.rootThreadName(),
                      thread,
                      null,
                      ThreadKind.USER,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      2L,
                      0L,
                      now,
                      now));
          tx.threads().lock(thread);
          UserMessageCommandPayload payload =
              new UserMessageCommandPayload(
                  new AgentMessage(
                      AgentMessageRole.USER, List.of(new TextMessageContent("hello real"))),
                  new TurnIdentity(
                      controlId,
                      agentRef.ownerId(),
                      UUID.randomUUID(),
                      agentRef,
                      null,
                      List.of(),
                      rootEntry,
                      currentEpoch()),
                  null,
                  settings,
                  null);
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          thread,
                          1L,
                          payload,
                          key,
                          "a".repeat(64),
                          null,
                          null,
                          null,
                          now,
                          agentRef.ownerId())));
          return null;
        });
  }

  @Test
  void threadBranchAndSendLinkSourceControlToTargetCommandAndControl() throws Exception {
    Source s = source(true);
    RootFixture branchSource = targetRoot(s.space(), s.actor(), s.env());
    RootFixture branchTargetRoot = targetRoot(s.space(), s.actor(), s.env());
    UUID branchThread = branchTargetRoot.threadId();
    UUID branchControl = UUID.randomUUID();
    UUID branchKey = UUID.randomUUID();
    when(sessionCreation.branch(
            eq(s.actor()), eq(s.space()), eq(branchSource.threadId()), eq(branchKey), any()))
        .thenReturn(new TurnReceipt(branchSource.session(), branchThread, 3L, branchControl));

    var branched =
        branch.execute(
            s.execution(),
            List.of(
                "--key",
                branchKey.toString(),
                "--thread",
                branchSource.threadId().toString(),
                "--agent",
                s.agent().toString(),
                "--title",
                "Alt",
                "--message",
                "try alt",
                "--head",
                s.head().toString()));
    assertSuccess(branched);
    assertEquals(
        branchThread.toString(),
        JSON.readTree(branched.getResultJson()).path("threadId").asString());

    RootFixture sendTarget = targetRoot(s.space(), s.actor(), s.env());
    UUID sendControl = UUID.randomUUID();
    UUID sendKey = UUID.randomUUID();
    when(turnSubmissions.submit(eq(s.actor()), any()))
        .thenReturn(new TurnReceipt(sendTarget.session(), sendTarget.threadId(), 9L, sendControl));
    var sent = send.execute(s.execution(), sendArgsWithKey(s, sendTarget.threadId(), sendKey));
    assertSuccess(sent);

    List<ChatSpaceDelegationLedger.Entry> rows = ledger.listBySource(s.thread());
    assertEquals(2, rows.size());
    for (ChatSpaceDelegationLedger.Entry entry : rows) {
      assertEquals(s.control(), entry.sourceControlId());
      assertEquals(s.thread(), entry.sourceThreadId());
    }
  }

  @Test
  void ledgerConflictRollsBackTargetWriteInSameAdmissionTransaction() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    UUID key = UUID.randomUUID();
    when(turnSubmissions.submit(eq(s.actor()), any()))
        .thenReturn(new TurnReceipt(target.session(), target.threadId(), 5L, UUID.randomUUID()))
        .thenAnswer(
            inv -> {
              insertCommand(target.threadId(), 6L, UUID.randomUUID(), UUID.randomUUID(), s.actor());
              return new TurnReceipt(target.session(), target.threadId(), 6L, UUID.randomUUID());
            });

    assertSuccess(send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), key)));
    long commandsBefore =
        jdbc.sql("select count(*) from harness_thread_command where thread_id = :t")
            .param("t", target.threadId())
            .query(Long.class)
            .single();

    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), key)).getErrorCode());
    assertEquals(1, ledger.listBySource(s.thread()).size());
    assertEquals(5L, ledger.listBySource(s.thread()).getFirst().targetSequence());
    assertEquals(
        commandsBefore,
        jdbc.sql("select count(*) from harness_thread_command where thread_id = :t")
            .param("t", target.threadId())
            .query(Long.class)
            .single(),
        "Inner target command insert must roll back with the outer admission transaction");
  }

  @Test
  void delegatedControlTargetCannotDispatchOutward() {
    Source coordinator = source(true);
    RootFixture delegatedTarget =
        seedRootFixture(
            coordinator.space(),
            coordinator.actor(),
            coordinator.env(),
            agent(coordinator.actor(), coordinator.env(), true),
            coordinator.actor(),
            true,
            List.of());
    ledger.insert(
        new ChatSpaceDelegationLedger.Entry(
            coordinator.thread(),
            UUID.randomUUID(),
            coordinator.control(),
            coordinator.actor(),
            coordinator.space(),
            delegatedTarget.threadId(),
            1L,
            delegatedTarget.control()));
    Execution delegatedExecution =
        new Execution(
            delegatedTarget.control(),
            coordinator.actor(),
            delegatedTarget.session(),
            delegatedTarget.threadId(),
            coordinator.space(),
            coordinator.env(),
            CWD);
    RootFixture victim = targetRoot(coordinator.space(), coordinator.actor(), coordinator.env());

    assertForbidden(
        create.execute(
            delegatedExecution,
            createArgsFor(coordinator.env(), coordinator.agent(), "/workspace/project")));
    assertForbidden(
        send.execute(delegatedExecution, sendArgsFor(victim.threadId(), coordinator.agent())));
    assertForbidden(
        branch.execute(
            delegatedExecution,
            List.of(
                "--key",
                UUID.randomUUID().toString(),
                "--thread",
                victim.threadId().toString(),
                "--agent",
                coordinator.agent().toString(),
                "--title",
                "rec",
                "--message",
                "m",
                "--head",
                victim.head().toString())));
    verifyNoInteractions(sessionCreation, turnSubmissions);
  }

  @Test
  void enforcesFourConcurrentDispatchesPerSource() {
    Source s = source(true);
    RootFixture[] targets = new RootFixture[4];
    for (int i = 0; i < 4; i++) {
      targets[i] = targetRoot(s.space(), s.actor(), s.env());
      UUID cmdKey = UUID.randomUUID();
      insertCommand(targets[i].threadId(), 1L, cmdKey, UUID.randomUUID(), s.actor());
      ledger.insert(
          new ChatSpaceDelegationLedger.Entry(
              s.thread(),
              cmdKey,
              s.control(),
              s.actor(),
              s.space(),
              targets[i].threadId(),
              1L,
              UUID.randomUUID()));
    }

    RootFixture fifth = targetRoot(s.space(), s.actor(), s.env());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        send.execute(s.execution(), sendArgs(s, fifth.threadId())).getErrorCode());
    verifyNoInteractions(turnSubmissions);

    // Applying one command frees a slot even when 3 others are still QUEUED.
    jdbc.sql(
            "update harness_thread_command set applied_entry_id = :entry, payload = null where thread_id = :t")
        .param("entry", s.head())
        .param("t", targets[0].threadId())
        .update();
    when(turnSubmissions.submit(eq(s.actor()), any()))
        .thenAnswer(
            inv -> {
              TurnSubmission sub = inv.getArgument(1);
              return new TurnReceipt(fifth.session(), sub.threadId(), 2L, UUID.randomUUID());
            });
    assertSuccess(send.execute(s.execution(), sendArgs(s, fifth.threadId())));
  }

  @Test
  void enforcesEightTotalDispatchesPerSourceButAllowsExactReplay() {
    Source s = source(true);
    for (int i = 0; i < 8; i++) {
      RootFixture t = targetRoot(s.space(), s.actor(), s.env());
      ledger.insert(
          new ChatSpaceDelegationLedger.Entry(
              s.thread(),
              UUID.randomUUID(),
              s.control(),
              s.actor(),
              s.space(),
              t.threadId(),
              1L,
              UUID.randomUUID()));
    }
    assertEquals(
        ExecutionErrorCode.EXECUTION_FAILED,
        send.execute(
                s.execution(), sendArgs(s, targetRoot(s.space(), s.actor(), s.env()).threadId()))
            .getErrorCode());
    verifyNoInteractions(turnSubmissions);

    ChatSpaceDelegationLedger.Entry existing = ledger.listBySource(s.thread()).getFirst();
    when(turnSubmissions.submit(eq(s.actor()), any()))
        .thenReturn(
            new TurnReceipt(
                s.session(),
                existing.targetThreadId(),
                existing.targetSequence(),
                existing.targetControlId()));
    assertSuccess(
        send.execute(
            s.execution(), sendArgsWithKey(s, existing.targetThreadId(), existing.commandKey())));
  }

  @Test
  void waitTracksOnlyOwnCommandsWithTimeoutZeroAndWithoutHoldingTransactions() throws Exception {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    UUID key = UUID.randomUUID();
    UUID targetControl = UUID.randomUUID();
    when(turnSubmissions.submit(eq(s.actor()), any()))
        .thenAnswer(
            inv -> {
              insertCommand(target.threadId(), 7L, key, targetControl, s.actor());
              return new TurnReceipt(target.session(), target.threadId(), 7L, targetControl);
            });
    assertSuccess(send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), key)));

    long start = System.nanoTime();
    var zeroWait =
        wait.execute(
            s.execution(),
            List.of("--thread", target.threadId().toString(), "--sequence", "7", "--timeout", "0"));
    long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
    assertSuccess(zeroWait);
    JsonNode zeroBody = JSON.readTree(zeroWait.getResultJson());
    assertEquals("QUEUED", zeroBody.path("status").asString());
    assertTrue(zeroBody.path("timedOut").asBoolean());
    assertTrue(elapsedMs < 3000);

    RootFixture otherRoot = targetRoot(s.space(), s.actor(), s.env());
    Execution otherExecution =
        new Execution(
            s.control(),
            s.actor(),
            otherRoot.session(),
            otherRoot.threadId(),
            s.space(),
            s.env(),
            CWD);
    assertForbidden(
        wait.execute(
            otherExecution, List.of("--thread", target.threadId().toString(), "--sequence", "7")));

    AtomicBoolean sawOpenTransaction = new AtomicBoolean(false);
    HarnessPlacementQuery observingPlacements =
        new HarnessPlacementQuery(jdbc) {
          @Override
          public Optional<CommandProgress> commandBySequence(UUID threadId, long sequence) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
              sawOpenTransaction.set(true);
            }
            return super.commandBySequence(threadId, sequence);
          }
        };
    ExecutionThreadWaitOperation observingWait =
        new ExecutionThreadWaitOperation(buildService(observingPlacements), JSON);

    CompletableFuture<ExecutionResult> pending =
        CompletableFuture.supplyAsync(
            () ->
                observingWait.execute(
                    s.execution(),
                    List.of(
                        "--thread",
                        target.threadId().toString(),
                        "--sequence",
                        "7",
                        "--timeout",
                        "10")));
    Thread.sleep(350);
    jdbc.sql(
            "update harness_thread_command set applied_entry_id = :entry, payload = null where thread_id = :t and sequence = 7")
        .param("entry", s.head())
        .param("t", target.threadId())
        .update();
    ExecutionResult finished = pending.get(5, TimeUnit.SECONDS);
    assertSuccess(finished);
    assertFalse(sawOpenTransaction.get());
    JsonNode done = JSON.readTree(finished.getResultJson());
    assertEquals("APPLIED", done.path("status").asString());
    assertFalse(done.path("timedOut").asBoolean());
    assertEquals(targetControl.toString(), done.path("controlId").asString());
  }

  @Test
  void stopOnlyStopsTheExactOwnDispatchedControl() {
    Source s = source(true);
    RootFixture target = targetRoot(s.space(), s.actor(), s.env());
    UUID targetControl = UUID.randomUUID();
    UUID key = UUID.randomUUID();
    when(turnSubmissions.submit(eq(s.actor()), any()))
        .thenReturn(new TurnReceipt(target.session(), target.threadId(), 4L, targetControl));
    assertSuccess(send.execute(s.execution(), sendArgsWithKey(s, target.threadId(), key)));

    assertForbidden(
        stop.execute(
            s.execution(), stopArgs(UUID.randomUUID(), target.threadId(), UUID.randomUUID())));
    RootFixture other = targetRoot(s.space(), s.actor(), s.env());
    Execution otherSource =
        new Execution(
            s.control(), s.actor(), other.session(), other.threadId(), s.space(), s.env(), CWD);
    assertForbidden(
        stop.execute(otherSource, stopArgs(UUID.randomUUID(), target.threadId(), targetControl)));
    verifyNoInteractions(threadService);

    var resultDto = new HarnessThreadStopResultDTO();
    resultDto.setStatus(HarnessThreadStopResultDTO.Status.STOPPED);
    when(threadService.stop(any(), any())).thenReturn(resultDto);
    UUID stopKey = UUID.randomUUID();
    var stopped = stop.execute(s.execution(), stopArgs(stopKey, target.threadId(), targetControl));
    assertSuccess(stopped);

    ArgumentCaptor<TurnStopCommand> captor = ArgumentCaptor.forClass(TurnStopCommand.class);
    verify(threadService)
        .stop(eq(new StudioPrincipal(s.actor(), StudioRole.USER)), captor.capture());
    TurnStopCommand command = captor.getValue();
    assertEquals(target.threadId(), command.threadId());
    assertEquals(targetControl, command.turnId());
    assertEquals(s.actor(), command.actorId());
    assertEquals(stopKey, command.stopRequestId());
  }

  private static String extractText(ChatSpaceSessionCreateDTO dto) {
    return JSON.readTree(JSON.writeValueAsString(dto.contents().getFirst()))
        .path("text")
        .asString();
  }

  private static int invocationsOf(Object mock, String method) {
    return mockingDetails(mock).getInvocations().stream()
        .filter(inv -> inv.getMethod().getName().equals(method))
        .toList()
        .size();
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

  private static List<String> createArgs(Source s, UUID targetAgent, String cwd) {
    return createArgsFor(s.env(), targetAgent, cwd);
  }

  private static List<String> createArgsFor(UUID env, UUID agent, String cwd) {
    return List.of(
        "--key",
        UUID.randomUUID().toString(),
        "--agent",
        agent.toString(),
        "--environment",
        env.toString(),
        "--title",
        "New",
        "--message",
        "go",
        "--cwd",
        cwd);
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

  private List<String> sendArgsFor(UUID targetThread, UUID agent) {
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
    UUID agent = agent(owner, env, false);
    return seedRootFixture(space, owner, env, agent, owner, false, List.of());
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
                rootEntryId,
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
                            TurnStartReason.INPUT, settings, thread, null, identity),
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
    jdbc.sql(
            "insert into chat_space_session (space_id, position, session_id, environment_id, cwd, created_by_user_id)"
                + " select :space, coalesce(max(position) + 1, 0), :session, :env, :cwd, :actor"
                + " from chat_space_session where space_id = :space")
        .param("space", space)
        .param("session", session)
        .param("env", env)
        .param("cwd", CWD)
        .param("actor", actor)
        .update();
    return new RootFixture(session, thread, openTurn ? turnStartId : rootEntryId, control);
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

  private void insertTargetSessionAndCommand(
      UUID session,
      UUID thread,
      UUID space,
      UUID env,
      UUID actor,
      long sequence,
      UUID key,
      UUID control) {
    jdbc.sql(
            "insert into chat_space_session (space_id, position, session_id, environment_id, cwd, created_by_user_id)"
                + " values (:space, 999, :session, :env, :cwd, :actor) on conflict (session_id) do nothing")
        .param("space", space)
        .param("session", session)
        .param("env", env)
        .param("cwd", "/existing/dir")
        .param("actor", actor)
        .update();
    insertCommandIfAbsent(thread, sequence, key, control, actor);
  }

  private RootFixture seedRootFixtureWithIds(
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
                      "created",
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

  private void insertCommand(UUID thread, long sequence, UUID key, UUID controlId, UUID actor) {
    insertCommandIfAbsent(thread, sequence, key, controlId, actor);
  }

  private void insertCommandIfAbsent(
      UUID thread, long sequence, UUID key, UUID controlId, UUID actor) {
    Long existing =
        jdbc.sql(
                "select count(*) from harness_thread_command where thread_id = :t and sequence = :seq")
            .param("t", thread)
            .param("seq", sequence)
            .query(Long.class)
            .single();
    if (existing > 0) {
      return;
    }
    UUID session = harness.findThreadSessionId(thread).orElseThrow();
    UUID space =
        relations.placement(session).map(p -> p.spaceId()).orElseGet(() -> UUID.randomUUID());
    UUID agent = UUID.randomUUID();
    TurnIdentity identity =
        new TurnIdentity(
            controlId,
            actor,
            space,
            new TurnIdentity.AgentRef(agent, actor, "builtin"),
            null,
            List.of(),
            thread,
            currentEpoch());
    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("task"))),
            identity,
            null,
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
                          sequence,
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

  private long currentEpoch() {
    return jdbc.sql("select coalesce(pg_sequence_last_value('studio_authorization_epoch'), 1)")
        .query(Long.class)
        .single();
  }
}
