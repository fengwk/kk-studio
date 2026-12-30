package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.connectEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.localPreparation;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.privateStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalLaunch;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.EventKind;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.NoStart;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreCallProbe;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal.Prepared;
import fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.Seed;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** Confirms that Local execution rows and Work disappear only after a real confirmed exit. */
class LocalTurnCleanupPostgresqlTest {
  private static final String EPOCH = "cleanup-epoch";

  private static final PostgresqlLocalTurnJournal.Preparation PREPARATION =
      new PostgresqlLocalTurnJournal.Preparation() {
        @Override
        public Prepared<PreparedPlan> prepare(
            Execution execution,
            LocalTurnPlan plan,
            Long cut,
            String summary,
            List<LocalTurnPlan.Input> history) {
          return new Prepared<>(
              new PreparedPlan(plan, input(execution, plan.inputs()).value(), null, List.of()),
              List.of());
        }

        @Override
        public Prepared<Input> input(Execution execution, List<LocalTurnPlan.Input> inputs) {
          String text =
              String.join(
                  "\n\n",
                  inputs.stream()
                      .filter(input -> input.type() == LocalTurnPlan.InputType.TEXT)
                      .map(LocalTurnPlan.Input::value)
                      .toList());
          return new Prepared<>(new Input(text, List.of()), List.of());
        }
      };

  @ParameterizedTest
  @ValueSource(strings = {"completed", "failed"})
  void completedAndFailedTurnsKeepRowsUntilConfirmedExitThenDelete(String outcome) {
    Fixture fixture = prepareTurn(true);
    commit(fixture, EventKind.RECORD, sessionFrame(), false);
    commit(fixture, EventKind.RECORD, textFrame(), false);
    commit(fixture, EventKind.RECORD, stepFrame(), false);
    String terminal =
        outcome.equals("completed")
            ? "{\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}}"
            : "{\"type\":\"ended\",\"outcome\":{\"kind\":\"failed\",\"code\":\"EXIT\",\"message\":\"boom\"}}";
    commit(fixture, EventKind.TERMINAL, terminal, false);

    var ended = privateTurn(fixture.store, fixture.runId);
    assertEquals(outcome.equals("completed") ? "SUCCEEDED" : "FAILED", ended.terminalStatus());
    assertNotNull(ended.terminalEntryId());
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));
    assertEquals(ExecutionExitState.UNCONFIRMED, exitState(fixture));

    commit(fixture, EventKind.EXIT, null, true);
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, exitState(fixture));
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    fixture.journal.yield(fixture.claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertEquals(
        outcome.equals("completed") ? TurnEndOutcome.COMPLETED : TurnEndOutcome.FAILED,
        lastTurnEndOutcome(fixture));
  }

  @Test
  void stoppedTurnDeletesAfterConfirmedExitAndRepeatedStopReplays() {
    Fixture fixture = prepareTurn(true);
    commit(fixture, EventKind.RECORD, sessionFrame(), false);
    var runtime = runtime(fixture.store);
    UUID stopRequestId = UUID.randomUUID();
    long version =
        fixture.store.readSnapshot(
            tx -> tx.threads().find(fixture.seed.threadId()).orElseThrow().version());
    var stopCommand =
        new TurnStopCommand(
            fixture.seed.threadId(),
            fixture.seed.actor(),
            fixture.seed.controlId(),
            stopRequestId,
            version);
    assertNotEquals(fixture.seed.controlId(), fixture.runId);
    DomainException wrongControl =
        assertThrows(
            DomainException.class,
            () ->
                runtime.stopTurn(
                    new TurnStopCommand(
                        fixture.seed.threadId(),
                        fixture.seed.actor(),
                        fixture.runId,
                        UUID.randomUUID(),
                        version)));
    assertEquals("TURN_TARGET_INACTIVE", wrongControl.reason());
    assertNull(privateTurn(fixture.store, fixture.runId).terminalStatus());
    assertNotNull(runtime.stopTurn(stopCommand));
    assertEquals("CANCELLED", privateTurn(fixture.store, fixture.runId).terminalStatus());
    assertEquals(ExecutionExitState.UNCONFIRMED, exitState(fixture));
    assertTrue(
        fixture.store.readSnapshot(tx -> tx.exits().find(fixture.seed.controlId())).isEmpty());
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    assertNotNull(runtime.stopTurn(stopCommand));
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    commit(fixture, EventKind.EXIT, null, true);
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, exitState(fixture));
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    fixture.journal.yield(fixture.claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertNotNull(runtime.stopTurn(stopCommand));
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertEquals(TurnEndOutcome.STOPPED, lastTurnEndOutcome(fixture));
  }

  @Test
  void abandonedTurnSurvivesYieldUntilRealExitThenDeletes() {
    Fixture fixture = prepareTurn(true);
    commit(fixture, EventKind.RECORD, sessionFrame(), false);
    var runtime = runtime(fixture.store);
    long version =
        fixture.store.readSnapshot(
            tx -> tx.threads().find(fixture.seed.threadId()).orElseThrow().version());
    runtime.stopTurn(
        new TurnStopCommand(
            fixture.seed.threadId(),
            fixture.seed.actor(),
            fixture.seed.controlId(),
            UUID.randomUUID(),
            version));
    var target =
        runtime
            .findExecutionAbandonmentTarget(fixture.seed.threadId(), fixture.runId)
            .orElseThrow();
    assertTrue(
        runtime
            .findExecutionAbandonmentTarget(fixture.seed.threadId(), fixture.seed.controlId())
            .isEmpty());
    long stopped = runtime.getThreadSnapshot(fixture.seed.threadId()).thread().version();
    runtime.abandonExecution(
        fixture.seed.threadId(), fixture.runId, fixture.seed.actor(), target, stopped);
    var abandoned = exitFact(fixture);
    assertEquals(ExecutionExitState.ABANDONED, abandoned.state());
    assertNull(abandoned.confirmedAt());
    assertNotNull(abandoned.abandonedAt());
    assertTrue(localRowPresent(fixture));

    fixture.journal.yield(fixture.claim, true, true);
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    jdbc()
        .update(
            "update durable_work set available_at = statement_timestamp() where target_kind = 'LOCAL_EXECUTION' and target_id = ?",
            fixture.runId);
    ClaimedWork claim = claim(fixture.store, fixture.node);
    commit(fixture, EventKind.EXIT, null, true, claim);
    var confirmed = exitFact(fixture);
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, confirmed.state());
    assertEquals(abandoned.abandonedAt(), confirmed.abandonedAt());
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    fixture.journal.yield(claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, exitFact(fixture).state());
  }

  @Test
  void exitEventBeforeTerminalClosesRuntimeExitedThenDeletes() {
    Fixture fixture = prepareLaunch(true);
    commit(fixture, EventKind.RECORD, sessionFrame(), false);

    commit(fixture, EventKind.EXIT, null, true);

    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, exitState(fixture));
    assertEquals("FAILED", privateTurn(fixture.store, fixture.runId).terminalStatus());
    assertEquals("FAILED", terminalFactField(fixture, "{status}"));
    assertEquals("RUNTIME_EXITED", terminalFactField(fixture, "{error,code}"));
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    fixture.journal.yield(fixture.claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
  }

  @Test
  void confirmedExitTakesDeletionPrecedenceOverIncompatiblePlan() {
    Fixture fixture = prepareLaunch(true);
    jdbc()
        .update(
            "update local_execution set plan = jsonb_build_object('protocolPlan', 'CgZjbGF1ZGU=') where id = ?",
            fixture.runId);
    assertNull(fixture.journal.prepare(fixture.claim, fixture.route));
    assertEquals("FAILED", privateTurn(fixture.store, fixture.runId).terminalStatus());
    assertEquals(ExecutionExitState.UNCONFIRMED, exitState(fixture));
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    fixture.store.transaction(
        tx -> {
          ExecutionExitLedger.lockAncestorChain(tx, fixture.seed.threadId());
          var fact = tx.exits().find(fixture.runId).orElseThrow();
          ExecutionExitLedger.confirm(tx, fact, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now());
          return null;
        });
    fixture.journal.yield(fixture.claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, exitState(fixture));
    assertEquals("FAILED", terminalFactField(fixture, "{status}"));
  }

  @Test
  void neverStartedTurnDeletesAfterConfirmedNoStart() {
    Fixture fixture = prepareLaunch(false);
    assertEquals(ExecutionExitState.UNCONFIRMED, exitState(fixture));
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    assertTrue(
        fixture.journal.observe(
            fixture.claim,
            fixture.route,
            new Snapshot(
                State.NOT_STARTED,
                History.UNAVAILABLE,
                "",
                0,
                0,
                "",
                "",
                "",
                null,
                false,
                NoStart.PRE_PROCESS_FAILURE)));
    assertEquals(ExecutionExitState.NOT_STARTED, exitState(fixture));
    assertEquals("FAILED", privateTurn(fixture.store, fixture.runId).terminalStatus());
    assertTrue(localRowPresent(fixture));
    assertTrue(localWorkPresent(fixture));

    fixture.journal.yield(fixture.claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertEquals(ExecutionExitState.NOT_STARTED, exitFact(fixture).state());
  }

  /** Daemon 对超大计划返回 INVALID_PLAN 与确定未启动凭据时，服务端按确定拒绝结束并确认本地未启动退出。 */
  @Test
  void daemonInvalidPlanNoStartRejectsTurnWithNotStartedExit() {
    Fixture fixture = prepareLaunch(false);

    assertTrue(
        fixture.journal.observe(
            fixture.claim,
            fixture.route,
            new Snapshot(
                State.NOT_STARTED,
                History.UNAVAILABLE,
                "",
                0,
                0,
                "INVALID_PLAN",
                "",
                "",
                null,
                false,
                NoStart.DEFINITIVE_REJECTION)));
    assertEquals(ExecutionExitState.NOT_STARTED, exitState(fixture));
    assertEquals("FAILED", privateTurn(fixture.store, fixture.runId).terminalStatus());
    assertEquals("FAILED", terminalFactField(fixture, "{status}"));
    assertEquals("INVALID_PLAN", terminalFactField(fixture, "{error,code}"));
  }

  @Test
  void completedTurnDeletionRejectsLateAnswerAndIgnoresLateDaemonEvent() throws Exception {
    Fixture fixture = prepareTurn(true);
    commit(fixture, EventKind.RECORD, sessionFrame(), false);
    commit(fixture, EventKind.RECORD, textFrame(), false);
    commit(fixture, EventKind.RECORD, stepFrame(), false);
    commit(
        fixture,
        EventKind.TERMINAL,
        "{\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}}",
        false);
    commit(fixture, EventKind.EXIT, null, true);
    fixture.journal.yield(fixture.claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));

    var questionService =
        new LocalInteractionService(
            mock(HarnessRuntime.class),
            fixture.store,
            mock(HarnessTurnAuthorization.class),
            new DataSourceTransactionManager(jdbc().getDataSource()));
    var error =
        assertThrows(
            DomainException.class,
            () ->
                questionService.answer(
                    new StudioPrincipal(fixture.seed.actor(), StudioRole.USER),
                    fixture.seed.threadId(),
                    fixture.runId,
                    UUID.randomUUID(),
                    "q-1",
                    HarnessJson.STRICT_DECIMAL.readTree("{\"kind\":\"declined\"}")));
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals("LOCAL_QUESTION_NOT_ACTIVE", error.reason());

    var connection = mock(LocalTurnGateway.Connection.class);
    when(connection.route()).thenReturn(fixture.route);
    LocalTurnGateway gateway = ignored -> Optional.of(connection);
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      LocalTurnWorker worker =
          new LocalTurnWorker(
              fixture.store,
              gateway,
              fixture.journal,
              () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
              scheduler,
              Runnable::run);
      worker.accept(fixture.claim);
    } finally {
      scheduler.shutdownNow();
    }
    verify(connection, never()).exchange(any(), any(), any(), any());
    verify(connection, never()).subscribe(any(), any(), any(), anyLong());
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, exitFact(fixture).state());
  }

  @Test
  void stopAndConfirmedExitTransactionsOverlapWithoutDeadlockOrResidue() throws Exception {
    Fixture fixture = prepareTurn(true);
    commit(fixture, EventKind.RECORD, sessionFrame(), false);
    long version =
        fixture.store.readSnapshot(
            tx -> tx.threads().find(fixture.seed.threadId()).orElseThrow().version());
    CountDownLatch stopTreeLocked = new CountDownLatch(1);
    CountDownLatch releaseStop = new CountDownLatch(1);
    CountDownLatch exitStarted = new CountDownLatch(1);
    HarnessStore stopStore =
        transactionProxy(
            fixture.store,
            tx ->
                StoreCallProbe.wrap(
                    tx,
                    (call, next) -> {
                      Object result = next.invoke();
                      if ("threads.lockTree".equals(call.operation())
                          && fixture.seed.threadId().equals(call.argument(0))) {
                        stopTreeLocked.countDown();
                        try {
                          if (!releaseStop.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                "timed out holding the Local stop tree lock");
                          }
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(interrupted);
                        }
                      }
                      return result;
                    }));
    HarnessStore exitStore =
        transactionProxy(
            fixture.store,
            tx -> {
              exitStarted.countDown();
              return tx;
            });
    HarnessRuntime stopRuntime = runtime(stopStore);
    PostgresqlLocalTurnJournal exitJournal = journal(exitStore, fixture.node);
    UUID stopRequestId = UUID.randomUUID();
    long exitCursor = fixture.cursor + 1;
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<?> stopFuture =
          executor.submit(
              () ->
                  stopRuntime.stopTurn(
                      new TurnStopCommand(
                          fixture.seed.threadId(),
                          fixture.seed.actor(),
                          fixture.seed.controlId(),
                          stopRequestId,
                          version)));
      assertTrue(stopTreeLocked.await(10, TimeUnit.SECONDS));
      Future<?> exitFuture =
          executor.submit(
              () -> {
                exitJournal.commitEvents(
                    fixture.claim,
                    fixture.route,
                    List.of(event(fixture.runId, EPOCH, exitCursor, EventKind.EXIT, null, true)));
                return null;
              });
      assertTrue(exitStarted.await(10, TimeUnit.SECONDS));
      assertThrows(TimeoutException.class, () -> exitFuture.get(150, TimeUnit.MILLISECONDS));
      releaseStop.countDown();
      stopFuture.get(10, TimeUnit.SECONDS);
      exitFuture.get(10, TimeUnit.SECONDS);
    }
    fixture.cursor++;
    fixture.journal.yield(fixture.claim, true, true);
    assertFalse(localRowPresent(fixture));
    assertFalse(localWorkPresent(fixture));
    assertTrue(
        fixture.store.<Boolean>transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, fixture.seed.threadId()))
                    .isEmpty()));
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, exitFact(fixture).state());
  }

  private static HarnessStore transactionProxy(
      HarnessStore delegate, Function<HarnessStore.Transaction, HarnessStore.Transaction> wrapper) {
    return (HarnessStore)
        Proxy.newProxyInstance(
            HarnessStore.class.getClassLoader(),
            new Class<?>[] {HarnessStore.class},
            (proxy, method, args) -> {
              if (!method.getName().equals("transaction")) {
                try {
                  return method.invoke(delegate, args);
                } catch (InvocationTargetException failure) {
                  throw failure.getCause();
                }
              }
              @SuppressWarnings("unchecked")
              Function<HarnessStore.Transaction, Object> callback =
                  (Function<HarnessStore.Transaction, Object>) args[0];
              return delegate.transaction(tx -> callback.apply(wrapper.apply(tx)));
            });
  }

  private static void commit(Fixture fixture, EventKind kind, String json, boolean exited) {
    commit(fixture, kind, json, exited, fixture.claim);
  }

  private static void commit(
      Fixture fixture, EventKind kind, String json, boolean exited, ClaimedWork claim) {
    fixture.cursor++;
    fixture.journal.commitEvents(
        claim,
        fixture.route,
        List.of(event(fixture.runId, EPOCH, fixture.cursor, kind, json, exited)));
  }

  private static Fixture prepareLaunch(boolean offered) {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(nextTestId());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    Long turnId = nextTestId();
    var seed = seedLocalLaunch(store, env, turnId);
    PostgresqlLocalTurnJournal journal = journal(store, node);
    ClaimedWork claim = claim(store, node);
    assertNotNull(journal.prepare(claim, route));
    if (offered) {
      journal.beforeStart(claim, route);
    }
    return new Fixture(store, node, route, seed, turnId, journal, claim);
  }

  private static String terminalFactField(Fixture fixture, String path) {
    return jdbc()
        .queryForObject(
            "select terminal.payload #>> '"
                + path
                + "' from harness_entry terminal where terminal.kind = 'NATIVE_TERMINAL' and terminal.payload ->> 'ownerThreadId' = ? order by terminal.sequence desc limit 1",
            String.class,
            fixture.seed.threadId().toString());
  }

  private static Fixture prepareTurn(boolean offered) {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(nextTestId());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    Long runId = nextTestId();
    var seed = seedLocalTurn(store, env, runId, localPreparation(env));
    PostgresqlLocalTurnJournal journal = journal(store, node);
    ClaimedWork claim = claim(store, node);
    assertNotNull(journal.prepare(claim, route));
    if (offered) {
      journal.beforeStart(claim, route);
    }
    return new Fixture(store, node, route, seed, runId, journal, claim);
  }

  private static PostgresqlLocalTurnJournal journal(HarnessStore store, UUID node) {
    return new PostgresqlLocalTurnJournal(
        store, node, ignored -> {}, PREPARATION, () -> registry());
  }

  private static HarnessRuntime runtime(HarnessStore store) {
    return new HarnessRuntime(store, registry(), () -> new CompactionConfig(1024));
  }

  private static DriverRegistry registry() {
    return new DriverRegistry(
        new LocalAgentDriver(mock(LocalTurnWorker.class)), new FakeAgentDriver("builtin"));
  }

  private static ClaimedWork claim(HarnessStore store, UUID node) {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                .orElseThrow());
  }

  private static boolean localRowPresent(Fixture fixture) {
    return fixture.store.readSnapshot(tx -> privateStore(tx).find(fixture.runId)).isPresent();
  }

  private static boolean localWorkPresent(Fixture fixture) {
    return fixture.store.<Boolean>transaction(
        tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, fixture.runId)).isPresent());
  }

  private static LocalExecutionStore.Execution privateTurn(HarnessStore store, Long runId) {
    return store.readSnapshot(tx -> privateStore(tx).find(runId).orElseThrow());
  }

  private static ExecutionExitState exitState(Fixture fixture) {
    return exitFact(fixture).state();
  }

  private static ExecutionExitFact exitFact(Fixture fixture) {
    return fixture.store.readSnapshot(tx -> tx.exits().find(fixture.runId).orElseThrow());
  }

  private static TurnEndOutcome lastTurnEndOutcome(Fixture fixture) {
    return fixture.store.readSnapshot(
        tx -> {
          var thread = tx.threads().find(fixture.seed.threadId()).orElseThrow();
          return tx.entries().loadPath(thread.headEntryId()).entries().stream()
              .map(entry -> entry.payload())
              .filter(TurnEndPayload.class::isInstance)
              .map(TurnEndPayload.class::cast)
              .map(TurnEndPayload::outcome)
              .reduce((first, second) -> second)
              .orElseThrow();
        });
  }

  private static String sessionFrame() {
    return "{\"type\":\"session\",\"nativeSessionId\":\"fixture\",\"capabilities\":{\"answer\":true,\"approve\":false,\"steer\":true,\"stopJob\":true}}";
  }

  private static String textFrame() {
    return "{\"type\":\"text\",\"step\":1,\"text\":\"result\"}";
  }

  private static String stepFrame() {
    return "{\"type\":\"step\",\"step\":1,\"continues\":false}";
  }

  private static Event event(
      Long turn, String epoch, long cursor, EventKind kind, String json, boolean exited) {
    if (json != null) {
      var frame = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(json);
      frame.put("streamEpoch", epoch);
      frame.put("seq", cursor);
      json = frame.toString();
    }
    return new Event(turn, epoch, cursor, kind, json, exited);
  }

  private static final class Fixture {
    final HarnessStore store;
    final UUID node;
    final Route route;
    final Seed seed;
    final Long runId;
    final PostgresqlLocalTurnJournal journal;
    final ClaimedWork claim;
    long cursor;

    Fixture(
        HarnessStore store,
        UUID node,
        Route route,
        Seed seed,
        Long runId,
        PostgresqlLocalTurnJournal journal,
        ClaimedWork claim) {
      this.store = store;
      this.node = node;
      this.route = route;
      this.seed = seed;
      this.runId = runId;
      this.journal = journal;
      this.claim = claim;
    }
  }
}
