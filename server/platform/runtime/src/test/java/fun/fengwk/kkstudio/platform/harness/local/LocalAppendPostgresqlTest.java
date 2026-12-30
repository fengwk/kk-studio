package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.*;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.*;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.*;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.*;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.store.EligibilityFixture;
import fun.fengwk.kkstudio.platform.harness.store.HarnessExecutionEligibility;
import fun.fengwk.kkstudio.platform.harness.store.LiveJobThreads;
import fun.fengwk.kkstudio.platform.harness.task.HarnessExecutionEligibilitySweep;
import fun.fengwk.kkstudio.platform.harness.thread.query.UsageCostProjectionService;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

class LocalAppendPostgresqlTest {
  private final HarnessStore store = resetStore();
  private final EnvironmentId environment = EnvironmentId.of(nextTestId());
  private final Long run = nextTestId();
  private final UUID node = UUID.randomUUID();
  private final Route route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
  private Seed seed;
  private PostgresqlLocalTurnJournal journal;
  private final PostgresqlLocalTurnJournal.Preparation preparation =
      mock(PostgresqlLocalTurnJournal.Preparation.class);
  private ClaimedWork claim;
  private int sequence;

  LocalAppendPostgresqlTest() {
    setup(false);
  }

  private void setup(boolean launch) {
    setup(launch, true);
  }

  private void setup(boolean launch, boolean prepare) {
    resetStore();
    reset(preparation);
    seedEnvironment(environment.value());
    sequence = 0;
    String preparationJson = localPreparation(environment);
    seed =
        launch
            ? seedLocalLaunch(store, environment, run)
            : seedLocalTurn(
                store,
                environment,
                run,
                preparationJson,
                nextTestId(),
                LocalAgentDriver.configHash(
                    preparationJson, new ExecutionSelection("local", "{\"runtime\":\"claude\"}")));
    connectEnvironment(environment, node, route.instance(), route.generation());
    when(preparation.prepare(any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                new PostgresqlLocalTurnJournal.Prepared<>(
                    new PreparedPlan(
                        call.getArgument(1), new Input("fixture", List.of()), null, List.of()),
                    List.of()));
    when(preparation.authorizedReferences(any(), any())).thenReturn(true);
    when(preparation.input(any(), any()))
        .thenAnswer(
            call -> {
              List<LocalTurnPlan.Input> parts = call.getArgument(1);
              return new PostgresqlLocalTurnJournal.Prepared<>(
                  new Input(parts.getFirst().value(), List.of()), List.of());
            });
    journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            preparation,
            () -> new DriverRegistry(new FakeAgentDriver("local")));
    claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                    .orElseThrow());
    if (!prepare) {
      return;
    }
    journal.prepare(claim, route);
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          privateStore(tx).lock(run).orElseThrow();
          privateStore(tx).authorize(run, route.instance(), route.generation());
          return null;
        });
    frames(
        "\"type\":\"session\",\"nativeSessionId\":\"native-append\",\"capabilities\":{\"steer\":true,\"answer\":false,\"approve\":false,\"stopJob\":false}");
  }

  private void frames(String... bodies) {
    List<Event> events = new ArrayList<>();
    for (String body : bodies) {
      sequence++;
      String json = "{\"streamEpoch\":\"append\",\"seq\":" + sequence + "," + body + "}";
      events.add(
          new Event(
              run,
              "append",
              sequence,
              body.contains("\"ended\"") ? EventKind.TERMINAL : EventKind.RECORD,
              json,
              false));
    }
    journal.commitEvents(claim, route, events);
  }

  private void append(int number) {
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(seed.threadId()).orElseThrow();
          TurnIdentity identity =
              ((IdentityPayload) tx.entries().find(seed.start()).orElseThrow().payload())
                  .identity();
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          thread.id(),
                          number,
                          new UserMessageCommandPayload(
                              new AgentMessage(
                                  AgentMessageRole.USER,
                                  List.of(new TextMessageContent("append-" + number))),
                              identity,
                              null,
                              null),
                          UUID.randomUUID(),
                          "0".repeat(64),
                          null,
                          null,
                          null,
                          tx.now())));
          return null;
        });
  }

  private Snapshot snapshot(String receipt) {
    return new Snapshot(
        State.RUNNING,
        History.COMPLETE,
        "append",
        0,
        sequence,
        "",
        receipt,
        "",
        null,
        false,
        NoStart.UNSPECIFIED);
  }

  private LocalTurnWorker.Steer deliver(int number) {
    var steer = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(steer);
    assertEquals("steer:" + number, steer.requestId());
    assertEquals("append-" + number, steer.input().text());
    assertTrue(journal.recordSteer(claim, route, steer, snapshot("{\"kind\":\"accepted\"}")));
    return steer;
  }

  @Test
  void archiveBeforeRegistrationRejectsLaunchWithoutExitFact() {
    setup(true, false);
    useStoredAuthorization();
    archive(true);

    assertNull(journal.prepare(claim, route));
    assertTrue(store.<Boolean>readSnapshot(tx -> tx.exits().find(run).isEmpty()));
    assertRejection("SPACE_ARCHIVED");
    verify(preparation, never()).prepare(any(), any(), any(), any(), any());
  }

  @Test
  void archiveAfterRegistrationStillAllowsAttachButNotFirstStart() {
    setup(true, false);
    useStoredAuthorization();
    assertNotNull(journal.prepare(claim, route));
    archive(true);

    assertNotNull(journal.prepare(claim, route));
    assertThrows(ClaimLostSignal.class, () -> journal.beforeStart(claim, route));
    assertRejection("SPACE_ARCHIVED");
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.readSnapshot(tx -> tx.exits().find(run).orElseThrow().state()));
  }

  @Test
  void archivedRunningTurnReconcilesOfferedSteerAndCommitsTerminalHistory() {
    useStoredAuthorization();
    archive(true);
    clearInvocations(preparation);
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    verify(preparation, never()).lockAuthorization(any(), any());
    append(1);
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    verify(preparation, never()).input(any(), any());

    archive(false);
    var offered = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(offered);
    archive(true);
    clearInvocations(preparation);

    var receipt = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(receipt);
    assertTrue(receipt.offered());
    assertEquals(offered.requestId(), receipt.requestId());
    verify(preparation, never()).lockAuthorization(any(), any());
    assertTrue(
        journal.recordSteer(
            claim, route, receipt, snapshot("{\"kind\":\"rejected\",\"code\":\"not_active\"}")));

    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"done\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    assertTrue(
        journal.observe(
            claim,
            route,
            new Snapshot(
                State.EXITED,
                History.COMPLETE,
                "append",
                sequence,
                sequence,
                "",
                "",
                "",
                null,
                true,
                NoStart.UNSPECIFIED)));
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.readSnapshot(tx -> tx.exits().find(run).orElseThrow().state()));
  }

  @Test
  void rejoiningAfterPreparationDoesNotRestoreTheGrantOrStartAProcess() {
    setup(true, false);
    useStoredAuthorization();
    assertNotNull(journal.prepare(claim, route));
    revokeMembership();
    jdbc()
        .update(
            "insert into chat_space_member (space_id, user_id, role) values (?, ?, 'MEMBER')",
            identity().spaceId(),
            seed.actor());

    assertNotNull(journal.prepare(claim, route));
    assertThrows(ClaimLostSignal.class, () -> journal.beforeStart(claim, route));
    assertRejection("TURN_AUTHORIZATION_CHANGED");
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.readSnapshot(tx -> tx.exits().find(run).orElseThrow().state()));
  }

  @Test
  void losingMembershipDuringSteerPreparationDoesNotBlockReconciliation() {
    useStoredAuthorization();
    append(1);
    doAnswer(
            call -> {
              revokeMembership();
              return new PostgresqlLocalTurnJournal.Prepared<>(
                  new Input("append-1", List.of()), List.of());
            })
        .when(preparation)
        .input(any(), any());

    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    verify(preparation).input(any(), any());
    assertTrue(turnJournal().path("pendingSteer").isMissingNode());
    assertFalse(journal.prepare(claim, route).accepted());
    assertTrue(journal.observe(claim, route, snapshot("")));
    assertTrue(journal.prepare(claim, route).accepted());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void archivedOrRevokedTurnBlocksFreshControlsButSettlesAnOfferedAnswer(boolean revoke) {
    useStoredAuthorization();
    var offeredAnswer = seedControls();
    journal.beforeControl(claim, route, offeredAnswer);
    var nextAnswer = seedControls();
    if (revoke) {
      revokeMembership();
    } else {
      archive(true);
    }

    assertNull(journal.reserveJobStop(claim, route));
    assertNull(journal.nextDecision(claim, route));
    assertThrows(ClaimLostSignal.class, () -> journal.beforeControl(claim, route, nextAnswer));
    assertEquals("PENDING", turnJournal().path("jobStops").path("native/a").asString());
    assertEquals(
        revoke ? "TURN_AUTHORIZATION_CHANGED" : "SPACE_ARCHIVED",
        turnJournal().at("/answerAttempts/" + nextAnswer.requestId() + "/resultCode").asString());
    assertTrue(
        journal.recordAnswer(claim, route, offeredAnswer, snapshot("{\"kind\":\"answered\"}")));
  }

  @Test
  void stoppedTurnOnlyAllowsAbortAndReleasedClaimCannotWriteExitEvidence() {
    var answer = seedControls();
    localRuntime().stopRoot(seed.threadId());
    assertNull(journal.nextDecision(claim, route));
    assertNull(journal.reserveJobStop(claim, route));
    assertThrows(ClaimLostSignal.class, () -> journal.beforeControl(claim, route, answer));
    journal.beforeControl(claim, route, null);
    store.transaction(tx -> tx.work().release(claim));

    var stopped = turnJournal();
    var exit = new Event(run, "append", sequence + 1, EventKind.EXIT, null, true);
    assertThrows(ClaimLostSignal.class, () -> journal.commitEvents(claim, route, List.of(exit)));
    assertEquals(stopped, turnJournal());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(run).orElseThrow().state()));
  }

  @Test
  void idleObservationDoesNotRewriteJournal() {
    var running = snapshot("");
    journal.observe(claim, route, running);
    String xmin = journalVersion();
    assertFalse(journal.observe(claim, route, running));
    assertEquals(xmin, journalVersion());
  }

  private String journalVersion() {
    return jdbc()
        .queryForObject("select xmin::text from local_execution where id = ?", String.class, run);
  }

  private LocalTurnWorker.Answer seedControls() {
    return store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var local = privateStore(tx);
          var data =
              (ObjectNode)
                  HarnessJson.STRICT_DECIMAL.readTree(local.lock(run).orElseThrow().journal());
          data.withObjectProperty("jobStops").put("native/a", "PENDING");
          var approval = data.withObjectProperty("approvals").putObject("approval-1");
          LocalApprovalJournal.decide(approval, UUID.randomUUID(), true, null);
          var answers = new LocalAnswerJournal(data);
          var request = UUID.randomUUID();
          var question = request.toString();
          data.putObject("question").put("requestId", question);
          answers.admit(request, question, "fixture", "null");
          local.journal(run, data.toString());
          return answers.delivery(false);
        });
  }

  private void archive(boolean archived) {
    jdbc()
        .update(
            "update chat_space set archived_at = "
                + (archived ? "statement_timestamp()" : "null")
                + " where id = ?",
            identity().spaceId());
  }

  private void revokeMembership() {
    jdbc()
        .update(
            "delete from chat_space_member where space_id = ? and user_id = ?",
            identity().spaceId(),
            seed.actor());
  }

  private void useStoredAuthorization() {
    var id = identity();
    var space = id.spaceId();
    var actor = id.actorId();
    var owner = id.placement().environmentOwnerId();
    var session =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().sessionId());
    jdbc().update("insert into chat_space (id, title) values (?, 'fixture')", space);
    jdbc()
        .update(
            "insert into chat_space_member (space_id, user_id, role, authorization_epoch) values (?, ?, 'MEMBER', 0), (?, ?, 'OWNER', 0)",
            space,
            actor,
            space,
            owner);
    jdbc()
        .update(
            "insert into chat_space_environment (space_id, environment_id, shared_by_user_id, authorization_epoch) values (?, ?, ?, 0)",
            space,
            environment.value(),
            owner);
    // ChatSpace owns these relations in the application module. Adapt the fixture's real rows
    // here instead of substituting a grant decision for the platform authorization code.
    var relations = mock(SpaceRelations.class);
    var jdbc = JdbcClient.create(jdbc());
    when(relations.membership(space, actor))
        .thenAnswer(
            call ->
                jdbc.sql("select role from chat_space_member where space_id = ? and user_id = ?")
                    .params(space, actor)
                    .query(SpaceRelations.Role.class)
                    .optional());
    when(relations.isActive(space))
        .thenAnswer(
            call ->
                jdbc.sql("select archived_at is null from chat_space where id = ?")
                    .param(space)
                    .query(Boolean.class)
                    .single());
    when(relations.lockMembership(space, actor, false))
        .thenAnswer(
            call ->
                jdbc.sql(
                        """
        select m.role, s.archived_at is not null from chat_space s join chat_space_member m on m.space_id = s.id
        where s.id = ? and m.user_id = ? for share of s, m
        """)
                    .params(space, actor)
                    .query(
                        (rs, row) ->
                            new SpaceRelations.Membership(
                                SpaceRelations.Role.valueOf(rs.getString(1)), rs.getBoolean(2)))
                    .optional());
    when(relations.lockShare(
            space, SpaceRelations.AssetKind.ENVIRONMENT, environment.value(), owner))
        .thenAnswer(
            call ->
                jdbc.sql(
                        "select 1 from chat_space_environment where space_id = ? and environment_id = ? and shared_by_user_id = ? for share")
                    .params(space, environment.value(), owner)
                    .query(Integer.class)
                    .optional()
                    .isPresent());
    when(relations.grantEpochs(anySet()))
        .thenAnswer(
            call -> {
              Set<SpaceRelations.GrantKey> keys = call.getArgument(0);
              var epochs = new HashMap<SpaceRelations.GrantKey, Long>();
              for (var key : keys) {
                var epoch =
                    switch (key.kind()) {
                      case MEMBER -> jdbc.sql(
                              "select authorization_epoch from chat_space_member where space_id = ? and user_id = ?")
                          .params(key.space(), key.subject())
                          .query(Long.class)
                          .optional();
                      case ENVIRONMENT -> jdbc.sql(
                              "select authorization_epoch from chat_space_environment where space_id = ? and environment_id = ?")
                          .params(key.space(), key.subject())
                          .query(Long.class)
                          .optional();
                      default -> throw new AssertionError("unexpected grant " + key.kind());
                    };
                epoch.ifPresent(value -> epochs.put(key, value));
              }
              return epochs;
            });
    var placement =
        Optional.of(new SpaceRelations.Placement(space, environment.value(), "/fixture"));
    when(relations.placement(session)).thenReturn(placement);
    when(relations.lockPlacement(space, session)).thenReturn(placement);
    ThreadWorkspaces workspaces =
        root ->
            root.equals(seed.threadId())
                ? Optional.of(
                    new ThreadWorkspaces.Directory(
                        session, environment.value(), WorkspaceMode.EXISTING, "/fixture"))
                : Optional.empty();
    var authorization =
        new HarnessTurnAuthorization(
            new HarnessPlacementQuery(jdbc),
            relations,
            new SpaceAccess(
                relations,
                new StudioUserLock(jdbc),
                jdbc,
                new EnvironmentAccessQuery(jdbc),
                new AgentAccessQuery(jdbc)),
            workspaces);
    var proxy = new ProxyFactory(authorization);
    proxy.addAdvice(
        new TransactionInterceptor(
            new DataSourceTransactionManager(jdbc().getDataSource()),
            new AnnotationTransactionAttributeSource()));
    var launch =
        new LocalLaunchPreparation((HarnessTurnAuthorization) proxy.getProxy(), null, null);
    when(preparation.lockAuthorization(any(), any()))
        .thenAnswer(call -> launch.lockAuthorization(call.getArgument(0), call.getArgument(1)));
  }

  private void assertRejection(String code) {
    assertTrue(
        history().stream()
            .anyMatch(
                entry ->
                    entry.payload() instanceof NativeTerminalPayload terminal
                        && terminal.error() != null
                        && terminal.error().code().equals(code)));
  }

  /** Daemon 重连先锁环境再写连接行；回合事务须在授权锁之后才锁连接行，否则两者互相等待。 */
  @Test
  void daemonReconnectDuringAuthorizationDoesNotDeadlock() throws Exception {
    append(1);
    String token = "reconnect-token";
    jdbc()
        .update(
            "update environment set registration_token_hash = ? where id = ?",
            RegistrationTokens.hash(token),
            environment.value());
    var registry = registry(UUID.randomUUID());
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reconnect = new AtomicReference<Future<LeaseBindResult>>();
      doAnswer(
              call -> {
                var pending =
                    executor.submit(
                        () ->
                            registry.tryAcquire(
                                environment,
                                token,
                                UUID.randomUUID(),
                                new byte[32],
                                route.generation(),
                                Duration.ofMinutes(1)));
                reconnect.set(pending);
                awaitDoneOrWaitingForLock(pending);
                jdbc()
                    .queryForList(
                        "select id from environment where id = ? for share", environment.value());
                return false;
              })
          .when(preparation)
          .lockAuthorization(any(), any());

      assertEquals("append-1", journal.reserveSteer(claim, route, snapshot("")).input().text());
      assertInstanceOf(LeaseBindResult.RetryLater.class, reconnect.get().get(10, TimeUnit.SECONDS));
    }
  }

  /** 连接行最后加锁：回合事务等待执行树锁期间，Daemon 仍能续租。 */
  @Test
  void waitingForExecutionTreeDoesNotBlockDaemonHeartbeat() throws Exception {
    append(1);
    var registry = registry(node);
    var waiter = new CompletableFuture<Integer>();
    var observed = mock(HarnessStore.class, AdditionalAnswers.delegatesTo(store));
    doAnswer(
            call -> {
              Function<HarnessStore.Transaction, Object> action = call.getArgument(0);
              return store.transaction(
                  tx -> {
                    waiter.complete(
                        jdbc().queryForObject("select pg_backend_pid()", Integer.class));
                    return action.apply(tx);
                  });
            })
        .when(observed)
        .transaction(any());
    var appender =
        new PostgresqlLocalTurnJournal(
            observed,
            node,
            ignored -> {},
            preparation,
            () -> new DriverRegistry(new FakeAgentDriver("local")));
    UUID lease =
        jdbc()
            .queryForObject(
                "select lease_token from environment_connection where environment_id = ?",
                UUID.class,
                environment.value());
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var steer =
          store.transaction(
              tx -> {
                tx.threads().lockTree(seed.threadId());
                var pending =
                    executor.submit(() -> appender.reserveSteer(claim, route, snapshot("")));
                long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                int pid = assertDoesNotThrow(() -> waiter.get(10, TimeUnit.SECONDS));
                while (!jdbc()
                    .queryForObject(
                        "select pg_backend_pid() = any(pg_blocking_pids(?))", Boolean.class, pid)) {
                  assertFalse(pending.isDone());
                  assertTrue(System.nanoTime() < deadline, "append not blocked by tree holder");
                }
                assertFalse(pending.isDone(), "the turn must wait for the execution tree");
                var heartbeat =
                    executor.submit(
                        () -> registry.heartbeat(environment, lease, Duration.ofMinutes(1)));
                assertTrue(assertDoesNotThrow(() -> heartbeat.get(10, TimeUnit.SECONDS)));
                return pending;
              });
      assertEquals("append-1", steer.get(10, TimeUnit.SECONDS).input().text());
    }
  }

  private static EnvironmentRegistry registry(UUID nodeId) {
    return new EnvironmentRegistry(
        JdbcClient.create(jdbc()),
        nodeId,
        Clock.systemUTC(),
        new DataSourceTransactionManager(jdbc().getDataSource()),
        mock(EnvironmentChangeNotifier.class),
        new StudioUserLock(JdbcClient.create(jdbc())));
  }

  private static void awaitDoneOrWaitingForLock(Future<?> pending) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!pending.isDone() && !waitingForLock()) {
      assertTrue(System.nanoTime() < deadline, "operation neither finished nor waited for a lock");
      Thread.sleep(10);
    }
  }

  private static boolean waitingForLock() {
    return Boolean.TRUE.equals(
        jdbc()
            .queryForObject(
                "select exists (select 1 from pg_locks where not granted)", Boolean.class));
  }

  private List<Entry> history() {
    return store.readSnapshot(
        tx ->
            tx.entries()
                .loadPath(tx.threads().find(seed.threadId()).orElseThrow().headEntryId())
                .entries());
  }

  private void applied(int command, int step) {
    store.readSnapshot(
        tx -> {
          var starts =
              historyStarts(
                  tx.entries()
                      .loadPath(tx.threads().find(seed.threadId()).orElseThrow().headEntryId())
                      .entries());
          assertEquals(
              starts.get(step - 1),
              tx.commands().find(seed.threadId(), command).orElseThrow().appliedEntryId());
          return null;
        });
    assertEquals(
        1,
        history().stream()
            .filter(
                e ->
                    e.payload() instanceof MessagePayload m
                        && m.message()
                            .contents()
                            .contains(new TextMessageContent("append-" + command)))
            .count());
  }

  private List<Long> historyStarts(List<Entry> entries) {
    return entries.stream()
        .filter(e -> e.payload() instanceof TurnStartPayload)
        .map(Entry::id)
        .toList();
  }

  @Test
  void twoAppendsAreSentInOrderAndAppliedToTheirOwnSteps() throws Exception {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    append(2);
    var connection = mock(Connection.class);
    when(connection.route()).thenReturn(route);
    when(connection.subscribe(any(), any(), any(), anyLong()))
        .thenReturn(mock(LocalTurnGateway.Stream.class));
    var sent = new ArrayList<String>();
    when(connection.exchange(any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              if (call.getArgument(3) instanceof Steer steer) {
                sent.add(call.getArgument(1));
                assertEquals("append-" + sent.size(), steer.input().text());
                return snapshot("{\"kind\":\"accepted\"}");
              }
              return snapshot("");
            });
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      var worker =
          new LocalTurnWorker(
              store,
              ignored -> Optional.of(connection),
              journal,
              () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
              scheduler,
              Runnable::run);
      for (int index = 0; index < 2; index++) {
        worker.accept(claim);
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              tx.work().request(new WorkTarget(LocalTurnWorker.TYPE, run), environment);
              return null;
            });
        claim =
            store.transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                        .orElseThrow());
      }
    } finally {
      scheduler.shutdownNow();
    }
    assertEquals(List.of("steer:1", "steer:2"), sent);
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:1\"",
        "\"type\":\"text\",\"step\":2,\"text\":\"second\"",
        "\"type\":\"step\",\"step\":2,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:2\"",
        "\"type\":\"text\",\"step\":3,\"text\":\"third\"",
        "\"type\":\"step\",\"step\":3,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    applied(1, 2);
    applied(2, 3);
  }

  @Test
  void waitingAppendOpensNextStepWithTheMessage() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"before wait\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"waiting\",\"jobs\":0");
    append(1);
    deliver(1);
    frames(
        "\"type\":\"input\",\"requestId\":\"steer:1\"",
        "\"type\":\"resumed\"",
        "\"type\":\"text\",\"step\":2,\"text\":\"after wait\"",
        "\"type\":\"step\",\"step\":2,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    applied(1, 2);
  }

  @Test
  void uncertainDeliveryIsReconciledByReceiptOnlyAndMaterializedOnceAtEnd() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"before\"");
    append(1);
    var steer = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(steer);
    assertFalse(journal.recordSteer(claim, route, steer, snapshot("")));
    for (int i = 0; i < 3; i++) {
      var reconcile = journal.reserveSteer(claim, route, snapshot(""));
      assertNotNull(reconcile);
      assertTrue(reconcile.offered());
      assertEquals(steer.requestId(), reconcile.requestId());
      assertEquals(steer.input(), reconcile.input());
      assertFalse(journal.recordSteer(claim, route, reconcile, snapshot("")));
    }
    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    applied(1, 2);
    assertEquals(
        1,
        history().stream()
            .filter(
                e ->
                    e.payload() instanceof AssistantErrorPayload error
                        && error.error().code().equals("LOCAL_INPUT_UNCERTAIN"))
            .count());
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
  }

  private Snapshot errorSnapshot(String code) {
    return new Snapshot(
        State.RUNNING,
        History.COMPLETE,
        "append",
        0,
        sequence,
        code,
        "",
        "",
        null,
        false,
        NoStart.UNSPECIFIED);
  }

  private JsonNode turnJournal() {
    return store.readSnapshot(
        tx ->
            HarnessJson.STRICT_DECIMAL.readTree(
                privateStore(tx).find(run).orElseThrow().journal()));
  }

  private List<String> launchTexts(Long launchEntryId) {
    return store.readSnapshot(
        tx ->
            ((NativeLaunchPayload) tx.entries().find(launchEntryId).orElseThrow().payload())
                .input().stream()
                    .flatMap(message -> message.contents().stream())
                    .filter(TextMessageContent.class::isInstance)
                    .map(content -> ((TextMessageContent) content).text())
                    .toList());
  }

  private List<String> appliedTexts() {
    return history().stream()
        .map(Entry::payload)
        .filter(MessagePayload.class::isInstance)
        .map(MessagePayload.class::cast)
        .filter(message -> message.message().role() == AgentMessageRole.USER)
        .flatMap(message -> message.message().contents().stream())
        .filter(TextMessageContent.class::isInstance)
        .map(TextMessageContent.class::cast)
        .map(TextMessageContent::text)
        .filter(text -> text.startsWith("append-"))
        .toList();
  }

  @Test
  void queuedSteerBlocksLaterSteerUntilNextTurnBoundary() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    append(2);
    var steer = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(steer);
    assertTrue(journal.recordSteer(claim, route, steer, errorSnapshot("INVALID_INPUT")));
    assertEquals("QUEUED", turnJournal().path("steerReceipts").path("steer:1").asString());
    for (int i = 0; i < 3; i++) {
      assertNull(journal.reserveSteer(claim, route, snapshot("")));
    }
    verify(preparation, times(1)).input(any(), any());
    assertFalse(turnJournal().path("steerReceipts").has("steer:2"));

    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    exit();
    assertEquals(List.of(), appliedTexts());
    var next = advanceThread();
    assertEquals(
        List.of("append-1", "append-2"),
        LocalAgentDriver.decodePlan(next.plan()).inputs().stream()
            .filter(input -> input.type() == LocalTurnPlan.InputType.TEXT)
            .map(LocalTurnPlan.Input::value)
            .toList());
    assertEquals(List.of("append-1", "append-2"), launchTexts(next.launchEntryId()));
    store.readSnapshot(
        tx -> {
          for (int i = 1; i <= 2; i++) {
            assertEquals(
                next.launchEntryId(),
                tx.commands().find(seed.threadId(), i).orElseThrow().appliedEntryId());
          }
          return null;
        });
  }

  @Test
  void oversizedPreparedSteerQueuesLocallyAndBlocksLaterSteer() {
    doAnswer(
            call ->
                new PostgresqlLocalTurnJournal.Prepared<>(
                    new Input("x".repeat(16 * 1024 + 1), List.of()), List.of()))
        .when(preparation)
        .input(any(), any());
    append(1);
    append(2);
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    verify(preparation, times(1)).input(any(), any());
    assertEquals("QUEUED", turnJournal().path("steerReceipts").path("steer:1").asString());
    assertFalse(turnJournal().path("steerReceipts").has("steer:2"));
  }

  @Test
  void deliveredSteerIsFollowedWithoutWaitingForAnswerAndAppliedInOrder() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    append(2);
    deliver(1);
    var second = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(second);
    assertFalse(second.offered());
    assertEquals("steer:2", second.requestId());
    assertTrue(journal.recordSteer(claim, route, second, snapshot("{\"kind\":\"accepted\"}")));
    assertNull(journal.reserveSteer(claim, route, snapshot("")));

    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:1\"",
        "\"type\":\"text\",\"step\":2,\"text\":\"second\"",
        "\"type\":\"step\",\"step\":2,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:2\"",
        "\"type\":\"text\",\"step\":3,\"text\":\"third\"",
        "\"type\":\"step\",\"step\":3,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    applied(1, 2);
    applied(2, 3);
    assertEquals(List.of("append-1", "append-2"), appliedTexts());
  }

  @Test
  void lostSteerReplyBlocksLaterCommandsAndReconcilesByReceiptOnlyUntilConfirmed() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    append(2);
    var original = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(original);

    var reconcile = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(reconcile);
    assertTrue(reconcile.offered());
    assertEquals(original.requestId(), reconcile.requestId());
    assertEquals(original.input(), reconcile.input());
    assertFalse(journal.recordSteer(claim, route, reconcile, errorSnapshot("DELIVERY_UNKNOWN")));
    assertEquals(
        "DELIVERY_UNKNOWN", turnJournal().path("steerReceipts").path("steer:1").asString());

    var again = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(again);
    assertTrue(again.offered());
    assertEquals(original.requestId(), again.requestId());
    assertEquals(original.input(), again.input());
    verify(preparation, times(1)).input(any(), any());

    assertTrue(journal.recordSteer(claim, route, again, snapshot("{\"kind\":\"accepted\"}")));
    assertTrue(turnJournal().path("pendingSteer").isMissingNode());
    deliver(2);
    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:1\"",
        "\"type\":\"text\",\"step\":2,\"text\":\"second\"",
        "\"type\":\"step\",\"step\":2,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:2\"",
        "\"type\":\"text\",\"step\":3,\"text\":\"third\"",
        "\"type\":\"step\",\"step\":3,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    applied(1, 2);
    applied(2, 3);
    assertEquals(List.of("append-1", "append-2"), appliedTexts());
  }

  @Test
  void receiptOnlyRejectionSettlesOriginalAsQueuedWithoutRedelivery() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    append(2);
    var original = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(original);
    assertFalse(journal.recordSteer(claim, route, original, snapshot("")));

    var reconcile = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(reconcile);
    assertTrue(reconcile.offered());
    assertFalse(journal.recordSteer(claim, route, reconcile, errorSnapshot("NOT_ACTIVE")));
    var retry = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(retry);
    assertTrue(retry.offered());
    assertTrue(
        journal.recordSteer(
            claim, route, retry, snapshot("{\"kind\":\"rejected\",\"code\":\"not_active\"}")));
    assertEquals("QUEUED", turnJournal().path("steerReceipts").path("steer:1").asString());
    assertTrue(turnJournal().path("pendingSteer").isMissingNode());
    assertNull(journal.reserveSteer(claim, route, snapshot("")));

    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    assertEquals(List.of(), appliedTexts());
    exit();
    var next = advanceThread();
    assertEquals(List.of("append-1", "append-2"), launchTexts(next.launchEntryId()));
    assertEquals(
        next.launchEntryId(),
        store.readSnapshot(
            tx -> tx.commands().find(seed.threadId(), 1).orElseThrow().appliedEntryId()));
  }

  @Test
  void inputEventBeforeReceiptConfirmsPendingSteerWithoutHostQuery() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    append(2);
    var original = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(original);
    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:1\"");

    var next = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(next);
    assertFalse(next.offered());
    assertEquals("steer:2", next.requestId());
    assertEquals("DELIVERED", turnJournal().path("steerReceipts").path("steer:1").asString());
    assertFalse(journal.recordSteer(claim, route, original, snapshot("{\"kind\":\"accepted\"}")));
    assertTrue(journal.recordSteer(claim, route, next, snapshot("{\"kind\":\"accepted\"}")));

    frames(
        "\"type\":\"text\",\"step\":2,\"text\":\"second\"",
        "\"type\":\"step\",\"step\":2,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:2\"",
        "\"type\":\"text\",\"step\":3,\"text\":\"third\"",
        "\"type\":\"step\",\"step\":3,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    applied(1, 2);
    applied(2, 3);
    assertEquals(List.of("append-1", "append-2"), appliedTexts());
  }

  @Test
  void stopWithPendingSteerPreservesOnceAndIgnoresLateReceiptAndFrames() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"before\"");
    append(1);
    var original = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(original);
    assertNotEquals(run, identity().controlId());
    var runtime = localRuntime();
    long version =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
    runtime.stopTurn(
        new TurnStopCommand(
            seed.threadId(), seed.actor(), identity().controlId(), UUID.randomUUID(), version));

    assertEquals(List.of("append-1"), appliedTexts());
    assertTrue(turnJournal().path("pendingSteer").isMissingNode());
    assertNotNull(
        store.readSnapshot(
            tx -> tx.commands().find(seed.threadId(), 1).orElseThrow().appliedEntryId()));
    assertEquals(
        "CANCELLED",
        store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow().terminalStatus()));
    var stopped = history();
    var stoppedJournal = turnJournal();

    assertFalse(journal.recordSteer(claim, route, original, snapshot("{\"kind\":\"accepted\"}")));
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    assertEquals(stoppedJournal, turnJournal());
    sequence++;
    journal.commitEvents(
        claim,
        route,
        List.of(
            new Event(
                run,
                "append",
                sequence,
                EventKind.RECORD,
                "{\"type\":\"input\",\"streamEpoch\":\"append\",\"seq\":"
                    + sequence
                    + ",\"requestId\":\"steer:1\"}",
                false)));
    sequence++;
    journal.commitEvents(
        claim, route, List.of(new Event(run, "append", sequence, EventKind.EXIT, null, true)));
    assertEquals(stopped, history());
    assertEquals(List.of("append-1"), appliedTexts());
  }

  @Test
  void pendingOnlySteerWithoutReceiptMaterializesOnceAtTurnEnd() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    assertNotNull(journal.reserveSteer(claim, route, snapshot("")));
    assertTrue(turnJournal().path("steerReceipts").isMissingNode());

    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    applied(1, 2);
    assertEquals(List.of("append-1"), appliedTexts());
    assertEquals(
        1,
        history().stream()
            .filter(
                e ->
                    e.payload() instanceof AssistantErrorPayload error
                        && error.error().code().equals("LOCAL_INPUT_UNCERTAIN"))
            .count());
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
    assertEquals(
        0L,
        jdbc()
            .queryForObject(
                "select count(*) from harness_thread_command where thread_id = ? and applied_entry_id is null and cancelled_at is null",
                Long.class,
                seed.threadId()));
  }

  @Test
  void stoppingDeliveredAppendPreservesContentAndLateFramesOnlyAdvanceExit() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"generated before stop\"",
        "\"type\":\"tool\",\"step\":1,\"callId\":\"tool-1\",\"tool\":\"shell\",\"state\":\"started\",\"action\":{\"kind\":\"other\"}");
    append(1);
    deliver(1);
    var runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))),
            () -> new CompactionConfig(1024));
    var identity =
        store.readSnapshot(
            tx ->
                ((TurnStartPayload) tx.entries().find(seed.start()).orElseThrow().payload())
                    .identity());
    var version =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
    runtime.stopTurn(
        new TurnStopCommand(
            seed.threadId(), seed.actor(), identity.controlId(), UUID.randomUUID(), version));
    var stopped = history();
    assertTrue(
        stopped.stream()
            .anyMatch(
                e ->
                    e.payload() instanceof MessagePayload m
                        && m.message().contents().stream()
                            .anyMatch(ToolCallMessageContent.class::isInstance)));
    assertTrue(
        stopped.stream()
            .anyMatch(
                e ->
                    e.payload() instanceof MessagePayload m
                        && m.toolResultMetadata() != null
                        && m.toolResultMetadata().status() == ToolResultStatus.CANCELLED));
    assertTrue(
        stopped.stream()
            .anyMatch(
                e ->
                    e.payload() instanceof MessagePayload m
                        && m.message()
                            .contents()
                            .contains(new TextMessageContent("generated before stop"))));
    assertTrue(
        stopped.stream()
            .anyMatch(
                e ->
                    e.payload() instanceof MessagePayload m
                        && m.message().contents().contains(new TextMessageContent("append-1"))));
    assertTrue(
        stopped.stream()
            .anyMatch(
                e ->
                    e.payload() instanceof TurnEndPayload end
                        && end.outcome() == TurnEndOutcome.STOPPED));
    assertEquals(
        ThreadRuntimeStatus.EXIT_PENDING,
        runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
    JsonNode checkpoint =
        store.readSnapshot(
            tx ->
                HarnessJson.STRICT_DECIMAL
                    .readTree(privateStore(tx).find(run).orElseThrow().journal())
                    .path("checkpoint")
                    .deepCopy());
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"must not appear\"",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"aborted\"}");
    sequence++;
    journal.commitEvents(
        claim, route, List.of(new Event(run, "append", sequence, EventKind.EXIT, null, true)));
    assertEquals(stopped, history());
    assertEquals(
        checkpoint,
        store.readSnapshot(
            tx ->
                HarnessJson.STRICT_DECIMAL
                    .readTree(privateStore(tx).find(run).orElseThrow().journal())
                    .path("checkpoint")));
    assertEquals(
        (long) sequence,
        store.<Long>readSnapshot(tx -> privateStore(tx).find(run).orElseThrow().cursor()));
    assertEquals(
        ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void stoppingAnExecutionWithBackgroundJobsWritesOneStopBoundary(boolean waiting) {
    // 等待期间停止时没有打开的步骤，只有任务取消回执；停止仍须写出自己的边界并返回成功。
    frames("\"type\":\"text\",\"step\":1,\"text\":\"started a job\"");
    if (waiting) {
      frames("\"type\":\"step\",\"step\":1,\"continues\":false", "\"type\":\"waiting\",\"jobs\":1");
    }
    frames(
        "\"type\":\"job\",\"job\":{\"jobId\":\"live-job\",\"kind\":\"SHELL\",\"status\":\"RUNNING\",\"title\":\"live\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":true}");
    var runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))),
            () -> new CompactionConfig(1024));
    var before = runtime.getThreadSnapshot(seed.threadId());
    assertEquals(
        waiting ? ThreadRuntimeStatus.WAITING : ThreadRuntimeStatus.RUNNING,
        before.runtimeStatus());
    UUID stopRequestId = UUID.randomUUID();

    var result =
        runtime.stopTurn(
            new TurnStopCommand(
                seed.threadId(),
                seed.actor(),
                before.activeIdentity().controlId(),
                stopRequestId,
                before.thread().version()));

    var stopped = history();
    Long boundaryId = result.stoppedThreads().getFirst().stopBoundaryEntryId();
    var boundaries =
        stopped.stream()
            .filter(
                e ->
                    e.id().equals(boundaryId)
                        && (e.payload() instanceof StopPayload
                            || e.payload() instanceof TurnEndPayload end
                                && end.outcome() == TurnEndOutcome.STOPPED))
            .toList();
    assertEquals(1, boundaries.size());
    assertEquals(
        1,
        stopped.stream()
            .filter(
                e ->
                    e.payload() instanceof NotificationPayload notification
                        && notification.job() != null
                        && notification.job().status() == JobStatus.CANCELLED)
            .count());
    assertTrue(runtime.getThreadSnapshot(seed.threadId()).jobs().isEmpty());
    sequence++;
    journal.commitEvents(
        claim, route, List.of(new Event(run, "append", sequence, EventKind.EXIT, null, true)));
    assertEquals(
        ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
  }

  @Test
  void accountSweepStopsWaitingNativeExecutionThroughProductionStopEntry() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"waiting output\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"waiting\",\"jobs\":0");
    var runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))),
            () -> new CompactionConfig(1024));
    assertEquals(
        ThreadRuntimeStatus.WAITING, runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
    frames(
        "\"type\":\"job\",\"job\":{\"jobId\":\"waiting-job\",\"kind\":\"SHELL\",\"status\":\"RUNNING\",\"title\":\"live\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":true}");
    append(1);
    deliver(1);
    Long childRun = nextTestId();
    var child = seedLocalTurn(store, environment, childRun);
    jdbc()
        .update(
            "update harness_thread set kind = 'SUBAGENT', request_hash = null, parent_thread_id = ?, root_thread_id = ? where id = ?",
            seed.threadId(),
            seed.threadId(),
            child.threadId());
    var childClaim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                    .orElseThrow());
    journal.prepare(childClaim, route);
    store.transaction(
        tx -> {
          tx.threads().lock(child.threadId()).orElseThrow();
          privateStore(tx).lock(childRun).orElseThrow();
          privateStore(tx).authorize(childRun, route.instance(), route.generation());
          return null;
        });
    journal.commitEvents(
        childClaim,
        route,
        List.of(
            new Event(
                childRun,
                "child",
                1,
                EventKind.RECORD,
                "{\"type\":\"session\",\"streamEpoch\":\"child\",\"seq\":1,\"nativeSessionId\":\"child-native\",\"capabilities\":{\"answer\":false,\"approve\":false,\"steer\":false,\"stopJob\":false}}",
                false),
            new Event(
                childRun,
                "child",
                2,
                EventKind.RECORD,
                "{\"type\":\"text\",\"streamEpoch\":\"child\",\"seq\":2,\"step\":1,\"text\":\"child running\"}",
                false)));
    var client = JdbcClient.create(jdbc());
    var drivers = List.of(new BuiltinActiveRoots(client), new LocalActiveRoots(client));
    var eligibility =
        new HarnessExecutionEligibility(
            client,
            EligibilityFixture.access(client, new AgentAccessQuery(client)),
            drivers,
            new LiveJobThreads(drivers));
    var page = eligibility.pageAfter(Long.valueOf(0), 100);
    assertTrue(page.roots().contains(seed.threadId()));
    assertFalse(page.suspects().contains(seed.threadId()));
    jdbc()
        .update(
            "update studio_user set disabled_at = current_timestamp where id = ?", seed.actor());
    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
    assertEquals(
        "CANCELLED",
        store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow().terminalStatus()));
    assertTrue(
        store.<Boolean>readSnapshot(
            tx -> tx.threads().find(seed.threadId()).orElseThrow().executionControl().isStopped()));
    assertEquals(
        ThreadRuntimeStatus.EXIT_PENDING,
        runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
    assertEquals(
        "CANCELLED",
        store.readSnapshot(tx -> privateStore(tx).find(childRun).orElseThrow().terminalStatus()));
    assertTrue(
        history().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof TurnEndPayload end
                        && end.reason() == TurnEndReason.ACCESS_REVOKED));
    assertTrue(
        history().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof NotificationPayload notification
                        && notification.job() != null
                        && notification.job().status() == JobStatus.CANCELLED));
    var childEnd =
        store.readSnapshot(
            tx ->
                tx.entries()
                    .find(privateStore(tx).find(childRun).orElseThrow().terminalEntryId())
                    .orElseThrow()
                    .payload());
    assertEquals(TurnEndReason.ACCESS_REVOKED, ((TurnEndPayload) childEnd).reason());
    journal.commitEvents(
        childClaim, route, List.of(new Event(childRun, "child", 3, EventKind.EXIT, null, true)));
    assertEquals(
        ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(child.threadId()).runtimeStatus());
    sequence++;
    journal.commitEvents(
        claim, route, List.of(new Event(run, "append", sequence, EventKind.EXIT, null, true)));
    assertEquals(
        ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
  }

  private void exit() {
    sequence++;
    journal.commitEvents(
        claim, route, List.of(new Event(run, "append", sequence, EventKind.EXIT, null, true)));
  }

  private LocalExecutionStore.Execution advanceThread() {
    var driver = new LocalAgentDriver(mock(LocalTurnWorker.class));
    var registry = new DriverRegistry(driver);
    var nextClaim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofMinutes(2), node)
                    .orElseThrow());
    new ThreadProcessor(
            store,
            registry,
            new ThreadProcessorConfig(() -> Duration.ofMillis(1), () -> new CompactionConfig(1024)))
        .process(nextClaim);
    return store.readSnapshot(tx -> privateStore(tx).openExecutions(seed.threadId()).getFirst());
  }

  @Test
  void rejectedAppendStaysQueuedUntilExitThenStartsNewRunWithSameTurnIdentity() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    var steer = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(steer);
    assertTrue(
        journal.recordSteer(
            claim, route, steer, snapshot("{\"kind\":\"rejected\",\"code\":\"not_active\"}")));
    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    assertNull(
        store.readSnapshot(
            tx -> tx.commands().find(seed.threadId(), 1).orElseThrow().appliedEntryId()));
    exit();
    var next = advanceThread();
    assertNotEquals(run, next.id());
    store.readSnapshot(
        tx -> {
          var original = (TurnStartPayload) tx.entries().find(seed.start()).orElseThrow().payload();
          var restarted =
              (IdentityPayload) tx.entries().find(next.launchEntryId()).orElseThrow().payload();
          assertEquals(original.identity().controlId(), restarted.identity().controlId());
          assertEquals(
              next.launchEntryId(),
              tx.commands().find(seed.threadId(), 1).orElseThrow().appliedEntryId());
          return null;
        });
    assertTrue(
        LocalAgentDriver.decodePlan(next.plan())
            .inputs()
            .contains(
                new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, null, "append-1")));
  }

  @Test
  void unchangedConfigurationAfterCompletedTurnAllowsIdleCompactionAndSameNativeSession() {
    completeTurn();
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(run)).isPresent());
    journal.yield(claim, true, true);
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(run)).isEmpty());
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, run)).isEmpty()));
    var binding = binding();
    assertEquals("native-append", binding.nativeSessionId());
    var runtime = localRuntime();
    var result = runtime.compactThread(idleCompaction(head(), binding.preparation(), identity()));
    assertNull(result.childThreadId());
    var compactionTurn =
        store.readSnapshot(
            tx ->
                privateStore(tx).openExecutions(seed.threadId()).stream()
                    .filter(turn -> LocalAgentDriver.decodePlan(turn.plan()).compact())
                    .findFirst()
                    .orElseThrow());
    var plan = LocalAgentDriver.decodePlan(compactionTurn.plan());
    assertTrue(plan.compact());
    assertEquals("native-append", plan.nativeSessionId());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stoppingLocalNativeCompactionClosesTurnOnceWithStopBoundary(boolean withNativeResult) {
    completeTurn();
    journal.yield(claim, true, true);
    var binding = binding();
    var runtime = localRuntime();
    runtime.compactThread(idleCompaction(head(), binding.preparation(), identity()));
    Long headBeforeCompact = head();
    int turnCountBeforeCompact =
        store.readSnapshot(tx -> tx.entries().loadPathMetrics(headBeforeCompact).turnCount());
    Long compactionStartId =
        store.readSnapshot(
            tx -> {
              Long currentHead = tx.threads().find(seed.threadId()).orElseThrow().headEntryId();
              return tx.entries().loadPath(currentHead).openCompactionStart().orElseThrow().id();
            });
    if (withNativeResult) {
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(seed.threadId()).orElseThrow();
            var compactionRun =
                privateStore(tx).openExecutions(seed.threadId()).stream()
                    .filter(turn -> LocalAgentDriver.decodePlan(turn.plan()).compact())
                    .findFirst()
                    .orElseThrow();
            new LocalHistoryWriter()
                .write(
                    tx,
                    privateStore(tx).lock(compactionRun.id()).orElseThrow(),
                    thread,
                    List.of(
                        new LocalStepAction.WriteCompaction(
                            new LocalStepFrame.Compaction("epoch", 1, "manual", 100L, 50L, 10L))),
                    ignored -> {
                      throw new AssertionError();
                    },
                    null,
                    null,
                    HarnessJson.STRICT_DECIMAL.createObjectNode());
            return null;
          });
    }
    UUID stopRequestId = UUID.randomUUID();
    var start =
        store.readSnapshot(
            tx ->
                (CompactionStartPayload)
                    tx.entries().find(compactionStartId).orElseThrow().payload());
    long version =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
    var stopped =
        runtime.stopTurn(
            new TurnStopCommand(
                seed.threadId(),
                start.identity().actorId(),
                start.identity().controlId(),
                stopRequestId,
                version));
    var path =
        store.readSnapshot(
            tx -> {
              Long head = tx.threads().find(seed.threadId()).orElseThrow().headEntryId();
              return tx.entries().loadPath(head);
            });
    assertEquals(ThreadExecutionControl.STOPPED, stopped.thread().executionControl());
    assertTrue(path.openTurnStart().isEmpty());
    assertTrue(path.openCompactionStart().isEmpty());
    assertInstanceOf(StopPayload.class, path.head().payload());
    CompactionEndPayload compactionEnd =
        path.entries().stream()
            .filter(
                e ->
                    e.payload() instanceof CompactionEndPayload end
                        && compactionStartId.equals(end.compactionStartEntryId()))
            .map(e -> (CompactionEndPayload) e.payload())
            .findFirst()
            .orElseThrow();
    assertEquals(TurnEndOutcome.STOPPED, compactionEnd.outcome());
    assertEquals(TurnEndReason.USER_STOP, compactionEnd.reason());
    assertEquals(
        turnCountBeforeCompact,
        store
            .readSnapshot(tx -> tx.entries().loadPathMetrics(path.head().id()).turnCount())
            .intValue());
    assertEquals(
        path.head().id(),
        stopped.stoppedThreads().stream()
            .filter(r -> r.threadId().equals(seed.threadId()))
            .findFirst()
            .orElseThrow()
            .stopBoundaryEntryId());
  }

  @Test
  void changedAgentPreparationConflictsCompactionAndNextTurnStartsNewNativeSession() {
    completeTurn();
    var binding = binding();
    assertEquals("native-append", binding.nativeSessionId());
    Long oldHead = head();
    String changed = changedPreparation();
    var runtime = localRuntime();
    DomainException conflict =
        assertThrows(
            DomainException.class,
            () -> runtime.compactThread(idleCompaction(oldHead, changed, identity())));
    assertEquals("MANUAL_COMPACTION_UNAVAILABLE", conflict.reason());
    assertEquals(oldHead, head());

    submitStart(1, changed);
    var next = advanceThread();
    var plan = LocalAgentDriver.decodePlan(next.plan());
    assertTrue(plan.nativeSessionId().isEmpty());
    assertTrue(plan.appendSystemPrompt().contains("changed reminder"));
    assertTrue(
        plan.inputs()
            .contains(
                new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, null, "append-1")));
  }

  @Test
  void startPreparationCutsHistoryBeforeLaunchEvenAfterHeadAdvances() {
    completeTurn();
    Long oldHead = head();
    submitStart(2, binding().preparation());
    var next = advanceThread();
    assertEquals(List.of("append-2"), launchTexts(next.launchEntryId()));
    var prepared =
        store.transaction(
            tx -> {
              var thread = tx.threads().lock(seed.threadId()).orElseThrow();
              var local = privateStore(tx);
              var turn = local.lock(next.id()).orElseThrow();
              var opened =
                  new LocalHistoryWriter()
                      .write(
                          tx,
                          turn,
                          thread,
                          List.of(
                              new LocalStepAction.OpenStep(
                                  new LocalStepAction.Opening.InitialInput())),
                          ignored -> {
                            throw new AssertionError();
                          },
                          null,
                          null,
                          HarnessJson.STRICT_DECIMAL.createObjectNode())
                      .thread();
              var injected =
                  new Entry(
                      nextTestId(),
                      opened.sessionId(),
                      opened.headEntryId(),
                      new CustomMessagePayload(AgentMessage.user("private reminder")),
                      tx.now());
              tx.entries().insert(injected);
              var advanced = opened.advanceHead(injected.id(), tx.now());
              tx.threads().update(advanced);
              return new LocalTurnWork(
                      tx,
                      store,
                      local,
                      turn,
                      advanced,
                      List.of(),
                      () -> new DriverRegistry(new FakeAgentDriver("local")))
                  .startPreparation(LocalAgentDriver.decodePlan(turn.plan()));
            });
    assertEquals(oldHead, prepared.cut());
    assertTrue(prepared.summary().contains("done"));
    assertFalse(prepared.summary().contains("append-2"));
    assertFalse(prepared.summary().contains("private reminder"));
  }

  @Test
  void changedHistoryHeadRejectsIdleCompaction() {
    completeTurn();
    var binding = binding();
    Long oldHead = head();
    submitStart(2, binding.preparation());
    var next = advanceThread();
    assertNotEquals(oldHead, head());
    assertTrue(
        LocalAgentDriver.decodePlan(next.plan())
            .inputs()
            .contains(
                new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, null, "append-2")));

    var runtime = localRuntime();
    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.compactThread(idleCompaction(oldHead, binding.preparation(), identity())));
    assertEquals("TURN_HEAD_CHANGED", conflict.reason());
  }

  @Test
  void failedFirstTurnBeforeNativeSessionStillRunsAppendWithBindingPreparation() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"partial\"",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"failed\",\"code\":\"EXIT\",\"message\":\"failed\"}");
    exit();
    var binding = binding();
    assertNull(binding.nativeSessionId());
    append(1);
    var next = advanceThread();
    var plan = LocalAgentDriver.decodePlan(next.plan());
    assertTrue(plan.nativeSessionId().isEmpty());
    assertTrue(plan.appendSystemPrompt().contains("fixture reminder"));
    assertTrue(
        plan.inputs()
            .contains(
                new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, null, "append-1")));
  }

  private void completeTurn() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"done\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    exit();
  }

  private HarnessRuntime localRuntime() {
    return new HarnessRuntime(
        store,
        new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))),
        () -> new CompactionConfig(1024));
  }

  private LocalExecutionStore.Binding binding() {
    return store.readSnapshot(tx -> privateStore(tx).binding(seed.threadId()).orElseThrow());
  }

  private Long head() {
    return store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().headEntryId());
  }

  private TurnIdentity identity() {
    return store.readSnapshot(
        tx ->
            ((HistoryStartPayload) tx.entries().find(seed.start()).orElseThrow().payload())
                .identity());
  }

  private CompactThreadCommand.Idle idleCompaction(
      Long expectedHead, String preparationJson, TurnIdentity identity) {
    return new CompactThreadCommand.Idle(
        seed.threadId(),
        identity.actorId(),
        expectedHead,
        identity.agent(),
        identity.placement(),
        identity.spaceId(),
        preparationJson);
  }

  private String changedPreparation() {
    return canonicalPreparation(
        localPreparation(environment).replace("fixture reminder", "changed reminder"));
  }

  private static String canonicalPreparation(String json) {
    try {
      return HarnessJson.STRICT_DECIMAL.writeValueAsString(
          HarnessJson.canonicalTree(HarnessJson.STRICT_DECIMAL.readTree(json)));
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("invalid preparation", error);
    }
  }

  private void submitStart(int number, String preparationJson) {
    String canonical = canonicalPreparation(preparationJson);
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(seed.threadId()).orElseThrow();
          var start = (TurnStartPayload) tx.entries().find(seed.start()).orElseThrow().payload();
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          thread.id(),
                          number,
                          new UserMessageCommandPayload(
                              new AgentMessage(
                                  AgentMessageRole.USER,
                                  List.of(new TextMessageContent("append-" + number))),
                              start.identity(),
                              start.settings(),
                              canonical),
                          UUID.randomUUID(),
                          "0".repeat(64),
                          null,
                          null,
                          null,
                          tx.now())));
          return null;
        });
  }

  @Test
  void finalJobReceiptDoesNotInvalidateNativeSessionBindingForNextRun() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"first\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"job\",\"job\":{\"jobId\":\"native-job\",\"kind\":\"SHELL\",\"status\":\"COMPLETED\",\"title\":\"done\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":false}",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    assertTrue(history().stream().anyMatch(e -> e.payload() instanceof NotificationPayload));
    exit();
    var binding = store.readSnapshot(tx -> privateStore(tx).binding(seed.threadId()).orElseThrow());
    assertEquals("native-append", binding.nativeSessionId());
    assertEquals(
        store.readSnapshot(
            tx ->
                tx.entries()
                    .loadPath(tx.threads().find(seed.threadId()).orElseThrow().headEntryId())
                    .headIgnoringTrailingControlEntries()
                    .id()),
        binding.head());
    append(1);
    var next = advanceThread();
    assertEquals("native-append", LocalAgentDriver.decodePlan(next.plan()).nativeSessionId());
  }

  @Test
  void nativeCompactionRequiresMatchingIdentityAndReusableSession() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"done\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    exit();
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(seed.threadId()).orElseThrow();
          var path = tx.entries().loadPath(thread.headEntryId());
          var identity =
              ((TurnStartPayload) tx.entries().find(seed.start()).orElseThrow().payload())
                  .identity();
          var driver = new LocalAgentDriver(mock(LocalTurnWorker.class));
          var target =
              new CompactThreadCommand.Idle(
                  thread.id(),
                  identity.actorId(),
                  thread.headEntryId(),
                  identity.agent(),
                  identity.placement(),
                  identity.spaceId(),
                  null);
          assertTrue(
              driver
                  .nativeCompactionAvailability(
                      target, thread, path, DriverCommits.storageOf(tx, "local"))
                  .available());
          var wrongActor =
              new CompactThreadCommand.Idle(
                  thread.id(),
                  nextTestId(),
                  thread.headEntryId(),
                  identity.agent(),
                  identity.placement(),
                  identity.spaceId(),
                  null);
          assertFalse(
              driver
                  .nativeCompactionAvailability(
                      wrongActor, thread, path, DriverCommits.storageOf(tx, "local"))
                  .available());
          privateStore(tx).unbind(thread.id());
          assertFalse(
              driver
                  .nativeCompactionAvailability(
                      target, thread, path, DriverCommits.storageOf(tx, "local"))
                  .available());
          return null;
        });
  }

  @Test
  void unreplayableTerminalSnapshotClosesHistoryAndConfirmsExit() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"partial\"");
    assertTrue(
        journal.observe(
            claim,
            route,
            new Snapshot(
                State.RUNNING,
                History.COMPLETE,
                "append",
                0,
                sequence,
                "",
                "",
                "",
                null,
                true,
                NoStart.UNSPECIFIED)));
    assertEquals(
        "FAILED",
        store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow().terminalStatus()));
    assertTrue(
        history().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof AssistantErrorPayload error
                        && error.error().code().equals("HISTORY_GAP")));
    assertTrue(
        store.<Boolean>readSnapshot(tx -> tx.exits().find(run).orElseThrow().state().confirmed()));
  }

  @Test
  void explicitSnapshotRejectionPreservesItsCodeWithoutClaimingRemoteExit() {
    setup(true);
    assertTrue(
        journal.observe(
            claim,
            route,
            new Snapshot(
                State.RUNNING,
                History.COMPLETE,
                "append",
                0,
                sequence,
                "INVALID_PLAN",
                "",
                "",
                null,
                false,
                NoStart.UNSPECIFIED)));
    var lastEntry = history().getLast().payload();
    assertInstanceOf(NativeTerminalPayload.class, lastEntry);
    assertEquals("INVALID_PLAN", ((NativeTerminalPayload) lastEntry).error().code());
    assertFalse(
        store.<Boolean>readSnapshot(tx -> tx.exits().find(run).orElseThrow().state().confirmed()));
  }

  @Test
  void settledSessionDeletionCleansNativeBindingAndRunRowsThroughDriverLifecycle() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"done\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    exit();
    Long session =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().sessionId());
    var runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))),
            () -> new CompactionConfig(1024));
    runtime.deleteSessions(List.of(session), ignored -> {}, ignored -> {});
    assertTrue(store.<Boolean>readSnapshot(tx -> tx.sessions().find(session).isEmpty()));
    assertTrue(store.<Boolean>readSnapshot(tx -> privateStore(tx).find(run).isEmpty()));
    assertTrue(
        store.<Boolean>readSnapshot(tx -> privateStore(tx).binding(seed.threadId()).isEmpty()));
  }

  @Test
  void nulInQuestionFrameIsReplacedInStoredJournalQuestionAndCheckpoint() {
    frames(
        "\"type\":\"question\",\"requestId\":\"q-1\",\"question\":{\"questions\":[{\"id\":\"name\",\"question\":\"Q\\u0000?\",\"allowOther\":true,\"multiSelect\":false,\"secret\":false}]}");
    var stored = store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow());
    var journal = HarnessJson.STRICT_DECIMAL.readTree(stored.journal());
    assertEquals(
        "Q\uFFFD?",
        journal
            .path("question")
            .path("question")
            .path("questions")
            .get(0)
            .path("question")
            .asString());
    var checkpoint = LocalStepCheckpoint.fromJournal(journal, false, stored.nativeSessionId());
    assertEquals(
        "Q\uFFFD?",
        HarnessJson.STRICT_DECIMAL
            .readTree(checkpoint.question().questionJson())
            .path("questions")
            .get(0)
            .path("question")
            .asString());
  }

  @Test
  void nulInFrameTextIsReplacedBeforeJournalAndHistoryWrite() {
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"a\\u0000b\"",
        "\"type\":\"step\",\"step\":1,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    var assistantTexts =
        history().stream()
            .map(Entry::payload)
            .filter(MessagePayload.class::isInstance)
            .map(MessagePayload.class::cast)
            .filter(message -> message.message().role() == AgentMessageRole.ASSISTANT)
            .flatMap(message -> message.message().contents().stream())
            .filter(TextMessageContent.class::isInstance)
            .map(content -> ((TextMessageContent) content).text())
            .toList();
    assertEquals(List.of("a\uFFFDb"), assistantTexts);
  }

  @Test
  void projectorFailureEndsTurnWithProtocolErrorAndAbortsNative() {
    setup(true);
    var logger = (Logger) LoggerFactory.getLogger(LocalTurnEventWriter.class);
    var logs = new ListAppender<ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try {
      frames(
          "\"type\":\"step\",\"step\":1,\"continues\":true,\"cost\":{\"amount\":\"1e99999999999999999\",\"currency\":\"USD\"}");
      var stored = store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow());
      var journal = HarnessJson.STRICT_DECIMAL.readTree(stored.journal());
      assertTrue(journal.path("abortNative").asBoolean());
      assertTrue(
          LocalStepCheckpoint.fromJournal(
                  journal, stored.terminalStatus() != null, stored.nativeSessionId())
              .ended());
      assertEquals(1, logs.list.size());
      var event = logs.list.getFirst();
      assertEquals(Level.ERROR, event.getLevel());
      assertTrue(event.getFormattedMessage().contains("step"));
      assertFalse(event.getFormattedMessage().contains("99999999999999999"));
      assertNotNull(event.getThrowableProxy());
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  @Test
  void invalidSteerReceiptQueuesTheCommandAndStopsResending() {
    append(1);
    var steer = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(steer);
    var reply =
        new Snapshot(
            State.RUNNING,
            History.COMPLETE,
            "append",
            0,
            sequence,
            "INVALID_INPUT",
            "",
            "",
            null,
            false,
            NoStart.UNSPECIFIED);
    assertTrue(journal.recordSteer(claim, route, steer, reply));
    assertEquals(
        "QUEUED",
        store.readSnapshot(
            tx ->
                HarnessJson.STRICT_DECIMAL
                    .readTree(privateStore(tx).find(run).orElseThrow().journal())
                    .path("steerReceipts")
                    .path("steer:1")
                    .asString()));
    assertNull(journal.reserveSteer(claim, route, snapshot("")));
  }

  /** 本地运行时自行中止（如 Daemon 关闭桥接进程）没有停止请求；回合记为取消并保留已产生的内容。 */
  @ParameterizedTest
  @ValueSource(strings = {"open step", "final step", "unanswered input"})
  void nativeAbortWithoutAStopRequestCancelsTheTurn(String position) {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"partial\"");
    if (!position.equals("open step")) {
      frames("\"type\":\"step\",\"step\":1,\"continues\":false");
    }
    if (position.equals("unanswered input")) {
      append(1);
      deliver(1);
    }
    frames("\"type\":\"ended\",\"outcome\":{\"kind\":\"aborted\"}");

    assertEquals(
        "CANCELLED",
        store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow().terminalStatus()));
    var entries = history();
    assertTrue(
        entries.stream()
            .anyMatch(
                e ->
                    e.payload() instanceof MessagePayload m
                        && m.message().contents().contains(new TextMessageContent("partial"))));
    var end = (TurnEndPayload) entries.getLast().payload();
    assertEquals(TurnEndOutcome.CANCELLED, end.outcome());
    assertEquals(TurnEndReason.CANCELLED, end.reason());
    if (position.equals("unanswered input")) {
      applied(1, 2);
    }
    exit();
    assertEquals(
        ThreadRuntimeStatus.IDLE,
        localRuntime().getThreadSnapshot(seed.threadId()).runtimeStatus());
  }

  /** 历史按请求标识查找插话；原生确认了不存在或已写入的插话时以协议错误结束回合。 */
  @ParameterizedTest
  @ValueSource(strings = {"steer:9", "steer:1"})
  void unexpectedInputAcknowledgementEndsTheTurn(String requestId) {
    append(1);
    deliver(1);
    frames(
        "\"type\":\"text\",\"step\":1,\"text\":\"first\"",
        "\"type\":\"step\",\"step\":1,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:1\"",
        "\"type\":\"input\",\"requestId\":\"" + requestId + "\"");
    assertEquals(
        "FAILED",
        store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow().terminalStatus()));
    applied(1, 2);
  }

  /** 协议接受的帧必须能写进历史并读回；拒绝的帧以协议错误结束回合。两者都不能让同一批事件反复失败。 */
  @RepeatedTest(24)
  void everyFrameSequenceEndsTheTurnWithReadableHistory(RepetitionInfo repetition) {
    setup(true);
    var random = new Random(repetition.getCurrentRepetition());
    if (random.nextBoolean()) {
      append(1);
      deliver(1);
    }
    var runtime = localRuntime();
    var bodies = LocalFrameSamples.sequence(random);
    for (int offset = 0; offset < bodies.size(); ) {
      int end = Math.min(bodies.size(), offset + 1 + random.nextInt(4));
      frames(bodies.subList(offset, end).toArray(String[]::new));
      runtime.getThreadSnapshot(seed.threadId());
      offset = end;
    }
    assertNotNull(
        store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow().terminalStatus()));
    var entries = history();
    assertTrue(
        entries.getLast().payload() instanceof TurnEndPayload
            || entries.getLast().payload() instanceof NativeTerminalPayload);
    var costs =
        new UsageCostProjectionService(
                mock(ModelRepository.class), mock(ModelRuntimeConfigParser.class))
            .project(
                new EntrySlice(null, entries),
                store.readSnapshot(tx -> tx.entries().loadCurrent(entries.getLast().id())));
    for (var entry : entries) {
      HarnessRuntimeResponseMapper.toEntryDto(
          entry, costs.get(entry.id()), HarnessResponseCatalog.Lookup.empty());
    }
    exit();
    assertEquals(
        ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
  }

  @Test
  void inputBeforeReceiptAndTerminalInSameBatchNeverDuplicatesHistory() {
    frames("\"type\":\"text\",\"step\":1,\"text\":\"first\"");
    append(1);
    var steer = journal.reserveSteer(claim, route, snapshot(""));
    assertNotNull(steer);
    frames(
        "\"type\":\"step\",\"step\":1,\"continues\":true",
        "\"type\":\"input\",\"requestId\":\"steer:1\"",
        "\"type\":\"text\",\"step\":2,\"text\":\"last\"",
        "\"type\":\"step\",\"step\":2,\"continues\":false",
        "\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}");
    var before = history();
    assertTrue(journal.recordSteer(claim, route, steer, snapshot("{\"kind\":\"accepted\"}")));
    assertEquals(before, history());
    applied(1, 2);
    assertEquals(
        "DELIVERED",
        store.readSnapshot(
            tx ->
                HarnessJson.STRICT_DECIMAL
                    .readTree(privateStore(tx).find(run).orElseThrow().journal())
                    .path("steerReceipts")
                    .path("steer:1")
                    .asString()));
  }
}
