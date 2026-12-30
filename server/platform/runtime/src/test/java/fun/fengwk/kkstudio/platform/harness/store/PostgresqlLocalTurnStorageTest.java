package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.createStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.localPreparation;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.privateStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalLaunch;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.IdentityPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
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
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker.Answer;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.runtime.ActiveExecutionQuery;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.LocalQuestion.AnswerStatus;
import fun.fengwk.kkstudio.platform.harness.local.LocalAnswerReceiptDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalAnswerReceiptDTO.Status;
import fun.fengwk.kkstudio.platform.harness.local.LocalInteractionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal.Prepared;

import javax.sql.DataSource;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class PostgresqlLocalTurnStorageTest {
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

  @Test
  void openTurnQueriesOnlyReturnTurnsWithoutAnEndEntry() {
    var store = resetStore();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    Long environmentId = nextFixtureId();
    UUID daemon = UUID.randomUUID();
    UUID node = UUID.randomUUID();
    UUID route = UUID.randomUUID();
    seedRoute(jdbc, EnvironmentId.of(environmentId), node, daemon, route);

    Long openTurnId = nextFixtureId();
    Long closedTurnId = nextFixtureId();
    var open = seedLocalTurn(store, EnvironmentId.of(environmentId), openTurnId);
    var closed = seedLocalTurn(store, EnvironmentId.of(environmentId), closedTurnId);
    store.transaction(
        tx -> {
          privateStore(tx).lock(closedTurnId).orElseThrow();
          privateStore(tx).end(closedTurnId, closed.input(), "SUCCEEDED");
          return null;
        });

    String plan = store.readSnapshot(tx -> privateStore(tx).find(openTurnId).orElseThrow().plan());
    store.transaction(
        tx -> {
          privateStore(tx).lock(openTurnId).orElseThrow();
          privateStore(tx).journal(openTurnId, "{\"stop\":true}");
          return null;
        });
    var persisted = store.readSnapshot(tx -> privateStore(tx).find(openTurnId).orElseThrow());
    assertEquals(plan, persisted.plan());
    assertTrue(HarnessJson.STRICT_DECIMAL.readTree(persisted.journal()).path("stop").asBoolean());

    assertEquals(
        List.of(openTurnId),
        store.readSnapshot(
            tx ->
                privateStore(tx).openExecutions(open.threadId()).stream()
                    .map(LocalExecutionStore.Execution::id)
                    .toList()));
    assertTrue(
        store.<Boolean>readSnapshot(
            tx -> privateStore(tx).openExecutions(closed.threadId()).isEmpty()));
  }

  @Test
  void localTurnAndJoinOpenQueriesHaveEligiblePartialIndexPlans() {
    PostgresqlHarnessStoreFixture.reset();
    DataSource target = PostgresqlHarnessStoreFixture.dataSource();
    var seedStore = createStore(target);
    var jdbc = new JdbcTemplate(target);
    Long environmentId = nextFixtureId();
    seedRoute(
        jdbc,
        EnvironmentId.of(environmentId),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID());
    var open = seedLocalTurn(seedStore, EnvironmentId.of(environmentId), nextFixtureId());
    Long parentId = nextFixtureId();
    seedFinishedJoins(jdbc, parentId, 5_000);

    AtomicReference<String> queryPlan = new AtomicReference<>();
    DataSource countDataSource =
        PostgresqlEntrySliceProbe.probingDataSource(target, queryPlan, "select count(*)", 1);
    HarnessStore countStore = createStore(countDataSource);
    countStore.transaction(
        tx -> {
          new JdbcTemplate(countDataSource).execute("set local enable_seqscan = off");
          assertEquals(0, tx.joins().countIncompleteChildren(parentId));
          return null;
        });
    assertPlanUsesIndex(queryPlan, "idx_harness_thread_join_parent_pending");

    queryPlan.set(null);
    DataSource ownerDataSource =
        PostgresqlEntrySliceProbe.probingDataSource(target, queryPlan, "select exists(", 1);
    HarnessStore ownerStore = createStore(ownerDataSource);
    ownerStore.transaction(
        tx -> {
          new JdbcTemplate(ownerDataSource).execute("set local enable_seqscan = off");
          assertFalse(tx.joins().hasIncompleteOwnerChild(parentId));
          return null;
        });
    assertPlanUsesIndex(queryPlan, "idx_harness_thread_join_parent_pending");

    queryPlan.set(null);
    DataSource turnDataSource =
        PostgresqlEntrySliceProbe.probingDataSource(
            target,
            queryPlan,
            "select * from local_execution where thread_id = ? and terminal_status is null",
            1);
    HarnessStore turnStore = createStore(turnDataSource);
    turnStore.transaction(
        tx -> {
          new JdbcTemplate(turnDataSource).execute("set local enable_seqscan = off");
          assertEquals(1, privateStore(tx).openExecutions(open.threadId()).size());
          return null;
        });
    assertPlanUsesIndex(queryPlan, "idx_local_execution_thread_open");
  }

  @Test
  void replacementResumesAtCommittedCursorAndOnlyConfirmedExitClearsBusy() {
    var store = resetStore();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var realtime = new ArrayList<RealtimeEvent>();
    Long runId = nextFixtureId();
    UUID node1 = UUID.randomUUID();
    UUID node2 = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    String epoch = "OPAQUEHOSTEPOCH";
    var env = EnvironmentId.of(nextFixtureId());
    seedRoute(jdbc, env, node1, daemon, generation);
    var route1 = new Route(env.value(), daemon, generation);
    var baseline = seedLocalTurn(store, env, runId);
    var target = new WorkTarget(LocalTurnWorker.TYPE, runId);
    Long input = baseline.input();
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(target.type(), UUID.randomUUID(), Duration.ofMinutes(2), node2))
            .isEmpty());
    ClaimedWork stale = claim(store, target, node1);
    var first =
        new PostgresqlLocalTurnJournal(
            store,
            node1,
            realtime::add,
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    var authorization = first.prepare(stale, route1).authorization();
    first.beforeStart(stale, route1);
    first.commitEvents(
        stale,
        route1,
        List.of(
            event(runId, epoch, 1, EventKind.RECORD, sessionFrame(), false),
            event(
                runId,
                epoch,
                2,
                EventKind.RECORD,
                """
            {"type":"text","step":1,"text":"fixture result"}
            """,
                false)));
    assertEquals(2, realtime.size());
    var delta = (RealtimeEvent.ModelDelta) realtime.getFirst();
    assertEquals(runId, delta.modelInvocationId());
    assertEquals(new ProviderStreamEvent.TextDelta("fixture result"), delta.delta());
    var output = runtime(store, node1).getThreadSnapshot(baseline.threadId()).generation();
    assertEquals(delta.sequence(), output.sequence());
    assertEquals(List.of(new TextMessageContent("fixture result")), output.outputContents());
    UUID route2Generation = UUID.randomUUID();
    jdbc.update(
        "update environment_connection set cluster_node_id = ?, route_generation = ? where environment_id = ?",
        node2,
        route2Generation,
        env.value());
    var terminal =
        event(
            runId,
            epoch,
            4,
            EventKind.TERMINAL,
            """
            {"type":"ended","outcome":{"kind":"completed"}}
            """,
            false);
    assertThrows(
        ClaimLostSignal.class,
        () ->
            first.commitEvents(
                stale,
                route1,
                List.of(
                    event(
                        runId,
                        epoch,
                        3,
                        EventKind.TERMINAL,
                        "{\"type\":\"ended\",\"outcome\":{\"kind\":\"failed\"}}",
                        false))));
    jdbc.update(
        "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_id = ?",
        runId);
    var route2 = new Route(env.value(), daemon, route2Generation);
    ClaimedWork replacement = claim(store, target, node2);
    var second =
        new PostgresqlLocalTurnJournal(
            store,
            node2,
            realtime::add,
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    var resumed = second.prepare(replacement, route2);
    assertEquals(authorization, resumed.authorization());
    assertEquals(epoch, resumed.epoch());
    assertEquals(2L, resumed.cursor());

    // Run the mutation with a stale token on the valid route to exercise rollback at the final Work
    // fence.
    assertThrows(
        ClaimLostSignal.class,
        () ->
            second.commitEvents(
                stale,
                route2,
                List.of(
                    event(
                        runId,
                        epoch,
                        3,
                        EventKind.TERMINAL,
                        "{\"type\":\"ended\",\"outcome\":{\"kind\":\"failed\"}}",
                        false))));
    var staleDelta =
        event(
            runId,
            epoch,
            3,
            EventKind.RECORD,
            """
            {"type":"text","step":1,"text":"stale"}
            """,
            false);
    assertThrows(
        ClaimLostSignal.class, () -> second.commitEvents(stale, route2, List.of(staleDelta)));
    assertEquals(2, realtime.size());
    var rolledBack = store.transaction(tx -> privateStore(tx).find(runId).orElseThrow());
    assertEquals(2L, rolledBack.cursor());
    assertNull(rolledBack.terminalEntryId());
    assertEquals(
        input,
        store.transaction(
            tx -> tx.threads().find(baseline.threadId()).orElseThrow().headEntryId()));

    second.commitEvents(
        replacement,
        route2,
        List.of(
            event(
                runId,
                epoch,
                3,
                EventKind.RECORD,
                "{\"type\":\"step\",\"step\":1,\"continues\":false}",
                false),
            terminal));
    store.transaction(
        tx -> {
          var turn = privateStore(tx).find(runId).orElseThrow();
          assertEquals(4L, turn.cursor());
          var end = tx.entries().find(turn.terminalEntryId()).orElseThrow();
          assertEquals(TurnEndOutcome.COMPLETED, ((TurnEndPayload) end.payload()).outcome());
          var result =
              (MessagePayload) tx.entries().find(end.parentEntryId()).orElseThrow().payload();
          assertEquals(
              "fixture result",
              ((TextMessageContent) result.message().contents().getFirst()).text());
          assertEquals(
              ExecutionExitState.UNCONFIRMED, tx.exits().find(runId).orElseThrow().state());
          return null;
        });
    second.commitEvents(
        replacement, route2, List.of(event(runId, epoch, 5, EventKind.EXIT, null, false)));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(runId).orElseThrow().state()));
    second.commitEvents(
        replacement, route2, List.of(event(runId, epoch, 6, EventKind.EXIT, null, true)));
    second.yield(replacement, true, true);
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.transaction(tx -> tx.exits().find(runId).orElseThrow().state()));
    assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isEmpty());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void appendedStepReusesIdentityAndNativeSessionButAllocatesANewRun(boolean appendAgain) {
    var store = resetStore();
    var node = UUID.randomUUID();
    var env = EnvironmentId.of(nextFixtureId());
    var route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    seedRoute(
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource()),
        env,
        node,
        route.instance(),
        route.generation());
    Long controlId = nextFixtureId();
    Long firstRunId = nextFixtureId();
    var seed = seedLocalTurn(store, env, firstRunId, localPreparation(env), controlId);
    var runtime = runtime(store, node);
    var identity = runtime.findActiveThreadTurn(seed.threadId()).orElseThrow();
    var appended =
        runtime.submitTurn(
            new TurnCommand.Append(
                seed.threadId(),
                seed.actor(),
                UUID.randomUUID(),
                controlId,
                AgentMessage.user("second step")),
            AcceptancePreflight.IDENTITY);
    assertEquals(controlId, appended.controlId());
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    var first = claim(store, new WorkTarget(LocalTurnWorker.TYPE, firstRunId), node);
    journal.prepare(first, route);
    journal.beforeStart(first, route);
    String session =
        "{\"type\":\"session\",\"nativeSessionId\":\"saved\",\"capabilities\":{\"answer\":false,\"approve\":false,\"steer\":false,\"stopJob\":false}}";
    String terminal = "{\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}}";
    journal.commitEvents(
        first, route, List.of(event(firstRunId, "first", 1, EventKind.RECORD, session, false)));
    journal.commitEvents(
        first, route, List.of(event(firstRunId, "first", 2, EventKind.TERMINAL, terminal, false)));
    journal.commitEvents(
        first, route, List.of(event(firstRunId, "first", 3, EventKind.EXIT, null, true)));
    journal.yield(first, true, true);
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(firstRunId)).isEmpty());
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, firstRunId)).isEmpty()));

    var driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.empty(),
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")),
            () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
            mock(ScheduledExecutorService.class),
            Runnable::run);
    var processor =
        new ThreadProcessor(
            store,
            new DriverRegistry(driver),
            new ThreadProcessorConfig(
                () -> Duration.ofSeconds(5), () -> new CompactionConfig(1024)));
    var step =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofMinutes(2), node)
                    .orElseThrow());
    processor.process(step);
    var second =
        store.readSnapshot(tx -> privateStore(tx).openExecutions(seed.threadId()).getFirst());
    assertFalse(controlId.equals(second.id()));
    assertFalse(firstRunId.equals(second.id()));
    assertEquals(identity, runtime.findActiveThreadTurn(seed.threadId()).orElseThrow());
    assertEquals("saved", LocalAgentDriver.decodePlan(second.plan()).nativeSessionId());
    var secondClaim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, second.id()), node);
    journal.prepare(secondClaim, route);
    journal.beforeStart(secondClaim, route);
    if (appendAgain) {
      var nextInput =
          new TurnCommand.Append(
              seed.threadId(),
              seed.actor(),
              UUID.randomUUID(),
              controlId,
              AgentMessage.user("append using the original execution id"));
      var nextReceipt = runtime.submitTurn(nextInput, AcceptancePreflight.IDENTITY);
      assertEquals(controlId, nextReceipt.controlId());
      assertEquals(nextReceipt, runtime.submitTurn(nextInput, AcceptancePreflight.IDENTITY));
      assertEquals(identity, runtime.findAcceptedAppendAuthorization(nextInput).orElseThrow());
    }
    journal.commitEvents(
        secondClaim,
        route,
        List.of(event(second.id(), "second", 1, EventKind.RECORD, session, false)));
    journal.commitEvents(
        secondClaim,
        route,
        List.of(event(second.id(), "second", 2, EventKind.TERMINAL, terminal, false)));
    var snapshot = runtime.getThreadSnapshot(seed.threadId());
    runtime.stopTurn(
        new TurnStopCommand(
            seed.threadId(),
            seed.actor(),
            controlId,
            UUID.randomUUID(),
            snapshot.thread().version()));
    journal.commitEvents(
        secondClaim, route, List.of(event(second.id(), "second", 3, EventKind.EXIT, null, true)));
    journal.yield(secondClaim, true, true);
    store.readSnapshot(
        tx -> {
          assertEquals(
              ExecutionExitState.REMOTE_ACKNOWLEDGED,
              tx.exits().find(firstRunId).orElseThrow().state());
          assertEquals(
              ExecutionExitState.REMOTE_ACKNOWLEDGED,
              tx.exits().find(second.id()).orElseThrow().state());
          assertTrue(privateStore(tx).find(firstRunId).isEmpty());
          assertTrue(privateStore(tx).find(second.id()).isEmpty());
          assertTrue(tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, second.id())).isEmpty());
          assertEquals(
              identity,
              ((IdentityPayload) tx.entries().find(second.launchEntryId()).orElseThrow().payload())
                  .identity());
          return null;
        });
  }

  @Test
  void compactTerminalDoesNotConfirmExitOrAdvanceTheNativeBinding() {
    var store = resetStore();
    UUID node = UUID.randomUUID();
    var env = EnvironmentId.of(nextFixtureId());
    var route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    seedRoute(
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource()),
        env,
        node,
        route.instance(),
        route.generation());
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            event -> {},
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    Long ordinary = nextFixtureId();
    var baseline = seedLocalTurn(store, env, ordinary, localPreparation(env));
    String session =
        "{\"type\":\"session\",\"nativeSessionId\":\"saved\",\"capabilities\":{\"answer\":false,\"approve\":false,\"steer\":false,\"stopJob\":false}}";
    String firstEpoch = "ordinary-epoch";
    var first = claim(store, new WorkTarget(LocalTurnWorker.TYPE, ordinary), node);
    journal.prepare(first, route);
    journal.beforeStart(first, route);
    journal.commitEvents(
        first, route, List.of(event(ordinary, firstEpoch, 1, EventKind.RECORD, session, false)));
    journal.commitEvents(
        first,
        route,
        List.of(
            event(
                ordinary,
                firstEpoch,
                2,
                EventKind.TERMINAL,
                "{\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}}",
                false)));
    journal.commitEvents(
        first, route, List.of(event(ordinary, firstEpoch, 3, EventKind.EXIT, null, true)));
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(ordinary)).isPresent());
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, ordinary)).isPresent()));
    journal.yield(first, true, true);
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(ordinary)).isEmpty());
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, ordinary)).isEmpty()));

    var identity =
        store.readSnapshot(
            tx ->
                ((TurnStartPayload) tx.entries().find(baseline.start()).orElseThrow().payload())
                    .identity());
    var oldBinding =
        store.readSnapshot(tx -> privateStore(tx).binding(baseline.threadId()).orElseThrow());
    var target =
        new CompactThreadCommand.Idle(
            baseline.threadId(),
            identity.actorId(),
            oldBinding.head(),
            identity.agent(),
            identity.placement(),
            identity.spaceId(),
            localPreparation(env));
    var runtime = runtime(store, node);
    Long compactExecution = runtime.compactThread(target).controlId();
    Long compact =
        store.readSnapshot(
            tx -> privateStore(tx).openExecutions(baseline.threadId()).getFirst().id());
    assertFalse(compactExecution.equals(compact));
    var claim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, compact), node);
    assertTrue(journal.prepare(claim, route).plan().plan().compact());
    journal.beforeStart(claim, route);
    String epoch = "compact-epoch";
    journal.commitEvents(
        claim, route, List.of(event(compact, epoch, 1, EventKind.RECORD, session, false)));
    journal.commitEvents(
        claim,
        route,
        List.of(
            event(
                compact,
                epoch,
                2,
                EventKind.TERMINAL,
                "{\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}}",
                false)));
    var ended = privateTurn(store, compact);
    assertEquals("SUCCEEDED", ended.terminalStatus());
    store.readSnapshot(
        tx -> {
          assertEquals(
              ExecutionExitState.UNCONFIRMED, tx.exits().find(compact).orElseThrow().state());
          assertEquals(oldBinding, privateStore(tx).binding(baseline.threadId()).orElseThrow());
          return null;
        });
    journal.commitEvents(
        claim, route, List.of(event(compact, epoch, 3, EventKind.EXIT, null, true)));
    store.readSnapshot(
        tx -> {
          assertEquals(
              ExecutionExitState.REMOTE_ACKNOWLEDGED,
              tx.exits().find(compact).orElseThrow().state());
          assertEquals(
              oldBinding.advanceHead(ended.terminalEntryId()),
              privateStore(tx).binding(baseline.threadId()).orElseThrow());
          assertTrue(privateStore(tx).find(compact).isPresent());
          return null;
        });
    journal.yield(claim, true, true);
    store.readSnapshot(
        tx -> {
          assertTrue(privateStore(tx).find(compact).isEmpty());
          assertTrue(tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, compact)).isEmpty());
          assertEquals(
              oldBinding.advanceHead(ended.terminalEntryId()),
              privateStore(tx).binding(baseline.threadId()).orElseThrow());
          return null;
        });
  }

  @Test
  void revocationMarksClosedLocalGenerationWithoutRewritingItsTurnAndPreventsRestart() {
    var store = resetStore();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var env = EnvironmentId.of(nextFixtureId());
    Long runId = nextFixtureId();
    UUID node = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    seedRoute(jdbc, env, node, daemon, generation);
    var fixture = seedLocalTurn(store, env, runId);
    var runtime = runtime(store, node);
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    var route = new Route(env.value(), daemon, generation);
    var claim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, runId), node);
    journal.prepare(claim, route);
    journal.beforeStart(claim, route);
    journal.commitEvents(
        claim,
        route,
        List.of(
            event(runId, "fixture-epoch", 1, EventKind.RECORD, sessionFrame(), false),
            event(
                runId,
                "fixture-epoch",
                2,
                EventKind.TERMINAL,
                """
            {"type":"ended","outcome":{"kind":"completed"}}
            """,
                false)));
    var before = runtime.getThreadSnapshot(fixture.threadId());
    Long endEntryId = privateTurn(store, runId).terminalEntryId();

    runtime.stopRevokedTurns(
        List.of(fixture.threadId()),
        identity -> identity.controlId().equals(fixture.controlId()),
        (turn, fact) -> false);

    var after = runtime.getThreadSnapshot(fixture.threadId());
    assertEquals(before.thread(), after.thread());
    assertEquals(endEntryId, privateTurn(store, runId).terminalEntryId());
    store.readSnapshot(
        tx -> {
          var turn = privateStore(tx).find(runId).orElseThrow();
          var end =
              (TurnEndPayload) tx.entries().find(turn.terminalEntryId()).orElseThrow().payload();
          assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
          var exit = tx.exits().find(runId).orElseThrow();
          assertEquals(ExecutionExitState.UNCONFIRMED, exit.state());
          assertNotNull(exit.accessRevokedAt());
          return null;
        });
    assertTrue(journal.prepare(claim, route).abort());
    assertThrows(ClaimLostSignal.class, () -> journal.beforeStart(claim, route));
  }

  @Test
  void onlyOriginalActorCanAbandonLocalExecutionAndLateExitCannotRestoreBinding() {
    var store = resetStore();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var env = EnvironmentId.of(nextFixtureId());
    Long runId = nextFixtureId();
    UUID node = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    seedRoute(jdbc, env, node, daemon, generation);
    var fixture = seedLocalTurn(store, env, runId);
    Long threadId = fixture.threadId();
    var runtime = runtime(store, node);
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    var route = new Route(env.value(), daemon, generation);
    var claim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, runId), node);
    journal.prepare(claim, route);
    journal.beforeStart(claim, route);
    String epoch = UUID.randomUUID().toString();
    journal.commitEvents(
        claim,
        route,
        List.of(
            event(
                runId,
                epoch,
                1,
                EventKind.RECORD,
                "{\"type\":\"session\",\"nativeSessionId\":\"old\",\"capabilities\":{\"answer\":false,\"approve\":false,\"steer\":false,\"stopJob\":false}}",
                false)));
    var target = runtime.findExecutionAbandonmentTarget(threadId, runId).orElseThrow();
    assertFalse(runId.equals(fixture.controlId()));
    assertTrue(runtime.findExecutionAbandonmentTarget(threadId, fixture.controlId()).isEmpty());
    assertEquals(fixture.start(), target.turnStartEntryId());
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          privateStore(tx)
              .bind(
                  new LocalExecutionStore.Binding(
                      thread.id(),
                      thread.sessionId(),
                      fixture.actor(),
                      target.identity().agent().agentId(),
                      env.value(),
                      "/fixture",
                      localPreparation(env),
                      "0".repeat(64),
                      fixture.start(),
                      "previous"));
          return null;
        });
    long before = runtime.getThreadSnapshot(threadId).thread().version();
    long stopped =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime, new StopCommand(threadId, UUID.randomUUID(), before)))
            .thread()
            .version();
    assertTrue(store.readSnapshot(tx -> privateStore(tx).binding(threadId)).isEmpty());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> runtime.abandonExecution(threadId, runId, nextFixtureId(), target, stopped))
            .code());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () ->
                    runtime.abandonExecution(
                        threadId, fixture.controlId(), fixture.actor(), target, stopped))
            .code());
    runtime.abandonExecution(threadId, runId, fixture.actor(), target, stopped);
    var abandoned = store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow());
    assertEquals(ExecutionExitState.ABANDONED, abandoned.state());
    assertNull(abandoned.confirmedAt());
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isPresent());
    assertTrue(journal.prepare(claim, route).abort());
    assertThrows(ClaimLostSignal.class, () -> journal.beforeStart(claim, route));
    journal.commitEvents(claim, route, List.of(event(runId, epoch, 2, EventKind.EXIT, null, true)));
    assertTrue(store.readSnapshot(tx -> privateStore(tx).binding(threadId)).isEmpty());
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isPresent());
    var confirmed = store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow());
    assertEquals(ExecutionExitState.REMOTE_ACKNOWLEDGED, confirmed.state());
    assertEquals(abandoned.abandonedAt(), confirmed.abandonedAt());
    journal.yield(claim, true, true);
    store.readSnapshot(
        tx -> {
          assertTrue(privateStore(tx).find(runId).isEmpty());
          assertTrue(tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, runId)).isEmpty());
          assertEquals(
              ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.exits().find(runId).orElseThrow().state());
          assertEquals(abandoned.abandonedAt(), tx.exits().find(runId).orElseThrow().abandonedAt());
          return null;
        });
  }

  @Test
  void incompatibleFrozenPlanFailsWithoutRetryingOrClaimingExit() {
    var store = resetStore();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var env = EnvironmentId.of(nextFixtureId());
    Long runId = nextFixtureId();
    UUID node = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    seedRoute(jdbc, env, node, daemon, generation);
    seedLocalLaunch(store, env, runId);
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    var route = new Route(env.value(), daemon, generation);
    var target = new WorkTarget(LocalTurnWorker.TYPE, runId);
    var claim = claim(store, target, node);
    assertNotNull(journal.prepare(claim, route));
    journal.beforeStart(claim, route);
    jdbc.update(
        "update local_execution set plan = jsonb_build_object('protocolPlan', 'CgZjbGF1ZGU=') where id = ?",
        runId);

    assertNull(journal.prepare(claim, route));
    journal.yield(claim, true, true);

    assertEquals("FAILED", privateTurn(store, runId).terminalStatus());
    assertEquals(
        "The Local turn was rejected: LOCAL_PLAN_INCOMPATIBLE",
        jdbc.queryForObject(
            """
            select terminal.payload #>> '{error,message}' from local_execution turn
            join harness_entry terminal on terminal.id = turn.terminal_entry_id and terminal.kind = 'NATIVE_TERMINAL'
            where turn.id = ?
            """,
            String.class,
            runId));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
    assertTrue(store.readSnapshot(tx -> tx.work().find(target)).isEmpty());
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isPresent());
  }

  @Test
  void localRecheckBackoffUsesDatabaseScheduleAndResetsOnCommittedJournalEvidence()
      throws Exception {
    PostgresqlHarnessStoreFixture.reset();
    var source = new ScheduleProbe(PostgresqlHarnessStoreFixture.dataSource());
    var store = createStore(source);
    var jdbc = new JdbcTemplate(source);
    var env = EnvironmentId.of(nextFixtureId());
    Long runId = nextFixtureId();
    UUID node = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    seedRoute(jdbc, env, node, daemon, generation);
    var fixture = seedLocalTurn(store, env, runId);
    var target = new WorkTarget(LocalTurnWorker.TYPE, runId);
    var route = new AtomicReference<>(new Route(env.value(), daemon, generation));
    var response =
        new AtomicReference<>(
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
                NoStart.UNSPECIFIED));
    var starts = new AtomicInteger();
    var exchanges = new AtomicInteger();
    LocalTurnGateway gateway =
        environmentId -> {
          assertEquals(env.value(), environmentId);
          return Optional.of(
              new LocalTurnGateway.Connection() {
                @Override
                public Route route() {
                  return route.get();
                }

                @Override
                public Snapshot exchange(
                    Long requestedTurn,
                    String requestId,
                    Long executionId,
                    LocalTurnGateway.Control control) {
                  assertEquals(runId, requestedTurn);
                  assertEquals(runId, executionId);
                  if (control instanceof LocalTurnGateway.Start) {
                    assertEquals(1, starts.incrementAndGet());
                    return new Snapshot(
                        State.ACCEPTED,
                        History.UNAVAILABLE,
                        "",
                        0,
                        0,
                        "",
                        "",
                        "",
                        null,
                        false,
                        NoStart.UNSPECIFIED);
                  }
                  assertTrue(control instanceof LocalTurnGateway.Attach);
                  exchanges.incrementAndGet();
                  return response.get();
                }

                @Override
                public LocalTurnGateway.Stream subscribe(
                    Long requestedTurn, Long executionId, String epoch, long cursor)
                    throws IOException {
                  assertEquals(0, cursor);
                  return new LocalTurnGateway.Stream() {
                    @Override
                    public Event read() {
                      return event(
                          runId,
                          epoch,
                          1,
                          EventKind.RECORD,
                          """
                          {"type":"session","nativeSessionId":"fixture","capabilities":{"answer":false,"approve":false,"steer":false,"stopJob":false}}
                          """,
                          false);
                    }

                    @Override
                    public void acknowledge(long committed) {
                      assertEquals(1, committed);
                    }

                    @Override
                    public void finish() {}

                    @Override
                    public void close() {}
                  };
                }
              });
        };
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      var worker =
          new LocalTurnWorker(
              store,
              gateway,
              new PostgresqlLocalTurnJournal(
                  store,
                  node,
                  ignored -> {},
                  PREPARATION,
                  () ->
                      new DriverRegistry(
                          new FakeAgentDriver("fake"), new FakeAgentDriver("builtin"))),
              () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
              scheduler,
              Runnable::run);
      worker.accept(claim(store, target, node));
      assertEquals(1, starts.get());
      assertTrue(privateTurn(store, runId).accepted());

      // A new route reaches the old record, but has no new event or live generation to report.
      UUID replacement = UUID.randomUUID();
      jdbc.update(
          "update environment_connection set route_generation = ? where environment_id = ?",
          replacement,
          env.value());
      route.set(new Route(env.value(), daemon, replacement));
      response.set(
          new Snapshot(
              State.UNKNOWN,
              History.COMPLETE,
              "native-epoch",
              0,
              0,
              "",
              "",
              "",
              null,
              false,
              NoStart.UNSPECIFIED));
      long[] expectedMillis = {1000, 2000, 4000, 8000, 16000, 30000, 30000};

      for (long delay : expectedMillis) {
        // A normal Work wake makes the next attempt due without changing journal evidence.
        wakeLocalTurn(store, fixture.threadId(), target, env);
        var claimed = claim(store, target, node);
        source.reset();
        worker.accept(claimed);
        source.assertDatabaseSchedule(jdbc, runId, delay);
        assertEquals(
            ExecutionExitState.UNCONFIRMED,
            store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
      }

      response.set(
          new Snapshot(
              State.UNKNOWN,
              History.COMPLETE,
              "native-epoch",
              0,
              1,
              "",
              "",
              "",
              null,
              false,
              NoStart.UNSPECIFIED));
      wakeLocalTurn(store, fixture.threadId(), target, env);
      var claimed = claim(store, target, node);
      source.reset();
      worker.accept(claimed);
      source.assertDatabaseSchedule(jdbc, runId, 500);
      assertTrue(privateTurn(store, runId).accepted());
      assertEquals(
          0,
          jdbc.queryForObject(
              "select (journal #>> '{rechecksWithoutEvidence}')::integer "
                  + "from local_execution where id = ?",
              Integer.class,
              runId));
      assertEquals(
          ExecutionExitState.UNCONFIRMED,
          store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
      assertEquals(1, privateTurn(store, runId).cursor());
      assertEquals(1, starts.get());
      assertEquals(expectedMillis.length + 2, exchanges.get());
    } finally {
      scheduler.shutdownNow();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void launchAtHeadReachesAuthorizationButAnOffPathRunStaysInactive(boolean launchAtHead) {
    var store = resetStore();
    var env = EnvironmentId.of(nextFixtureId());
    LocalTurnStoreTestSupport.seedEnvironment(env.value());
    Long runId = nextFixtureId();
    var seed = seedLocalLaunch(store, env, runId);
    if (!launchAtHead) {
      store.transaction(
          tx -> {
            tx.threads().lockTree(seed.threadId());
            var thread = tx.threads().lock(seed.threadId()).orElseThrow();
            var priorHead = tx.entries().find(seed.start()).orElseThrow().parentEntryId();
            tx.threads().update(thread.advanceHead(priorHead, tx.now()));
            return null;
          });
    }
    var fullPathReads = new AtomicInteger();
    var source =
        PostgresqlEntryPathCteCounter.countingDataSource(
            PostgresqlHarnessStoreFixture.dataSource(), fullPathReads);
    var countedStore = createStore(source);
    // Exercise the real actor-mismatch guard, before it could use any placement dependencies.
    var service =
        new LocalInteractionService(
            runtime(countedStore, UUID.randomUUID()),
            countedStore,
            mock(HarnessTurnAuthorization.class, CALLS_REAL_METHODS),
            new DataSourceTransactionManager(source));
    var otherActor = new StudioPrincipal(nextFixtureId(), StudioRole.USER);
    var error =
        assertThrows(
            DomainException.class,
            () ->
                service.decide(
                    otherActor,
                    seed.threadId(),
                    runId,
                    "fixture-approval",
                    UUID.randomUUID(),
                    true,
                    null));
    assertEquals(launchAtHead ? DomainErrorCode.NOT_FOUND : DomainErrorCode.CONFLICT, error.code());
    if (!launchAtHead) {
      assertEquals("LOCAL_APPROVAL_NOT_ACTIVE", error.reason());
    }
    assertEquals(0, fullPathReads.get(), "a rejected decision must not load the full history");
  }

  @Test
  void nativeQuestionProjectionAndReceiptsFollowAnswerDeliveryUnderTheExecutionTreeLock()
      throws Exception {
    var store = resetStore();
    var source = PostgresqlHarnessStoreFixture.dataSource();
    var jdbc = new JdbcTemplate(source);
    var env = EnvironmentId.of(nextFixtureId());
    Long runId = nextFixtureId();
    UUID node = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    seedRoute(jdbc, env, node, daemon, generation);
    var fixture = seedLocalTurn(store, env, runId, localPreparation(env), nextFixtureId());
    var pending = new LocalPendingInteractionQuery(jdbc);
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
    var route = new Route(env.value(), daemon, generation);
    var claim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, runId), node);
    journal.prepare(claim, route);
    journal.commitEvents(
        claim,
        route,
        List.of(
            event(runId, "fixture-epoch", 1, EventKind.RECORD, sessionFrame(), false),
            event(
                runId,
                "fixture-epoch",
                2,
                EventKind.RECORD,
                """
            {"type":"question","requestId":"q-1","question":{"questions":[{"id":"name","question":"Name?","allowOther":true,"multiSelect":false,"secret":false}]}}
            """,
                false)));
    var question = pending.questions(fixture.actor(), fixture.threadId(), null, null, 1).getFirst();
    assertEquals(runId, question.runId());
    assertEquals(
        runtime(store, node).findActiveThreadTurn(fixture.threadId()).orElseThrow().controlId(),
        question.controlId());
    assertFalse(question.controlId().equals(question.runId()));
    assertEquals("q-1", question.questionId());
    // The old shared enum allowed an UNANSWERED receipt; only the pre-request projection is
    // unanswered.
    assertEquals(AnswerStatus.UNANSWERED, question.answerStatus());
    assertNull(question.answerRequestId());
    assertTrue(pending.questions(nextFixtureId(), null, null, null, 1).isEmpty());
    assertTrue(
        pending
            .questions(fixture.actor(), null, question.createdAt(), question.interactionId(), 1)
            .isEmpty());
    var fullPathReads = new AtomicInteger();
    var countedSource = PostgresqlEntryPathCteCounter.countingDataSource(source, fullPathReads);
    var countedStore = createStore(countedSource);
    var answerService =
        new LocalInteractionService(
            runtime(countedStore, node),
            countedStore,
            mock(HarnessTurnAuthorization.class),
            new DataSourceTransactionManager(countedSource));
    UUID requestId = UUID.randomUUID();
    var response =
        HarnessJson.STRICT_DECIMAL.readTree(
            "{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"fixture\"}}}");
    var actor = new StudioPrincipal(fixture.actor(), StudioRole.USER);

    // Hold the actual execution-tree advisory lock while the production answer transaction enters.
    // PostgreSQL must show that service connection blocked by this holder before row locks are
    // tried.
    try (Connection treeLockHolder = source.getConnection();
        ExecutorService executor = Executors.newSingleThreadExecutor()) {
      treeLockHolder.setAutoCommit(false);
      int holderPid;
      try (var statement = treeLockHolder.prepareStatement("select pg_backend_pid()")) {
        try (var result = statement.executeQuery()) {
          assertTrue(result.next());
          holderPid = result.getInt(1);
        }
      }
      try (var statement =
          treeLockHolder.prepareStatement(
              "select pg_advisory_xact_lock(hashtextextended('harness-tree:' || ?::text, 0))")) {
        statement.setObject(1, fixture.threadId());
        statement.execute();
      }

      Future<LocalAnswerReceiptDTO> answer =
          executor.submit(
              () ->
                  answerService.answer(
                      actor,
                      fixture.threadId(),
                      runId,
                      requestId,
                      question.questionId(),
                      response));
      try {
        awaitTreeLockWait(jdbc, holderPid);

        // These independent NOWAIT probes fail if the service took either business row lock first.
        assertEquals(
            fixture.threadId(),
            jdbc.queryForObject(
                "select id from harness_thread where id = ? for update nowait",
                Long.class,
                fixture.threadId()));
        assertEquals(
            runId,
            jdbc.queryForObject(
                "select id from local_execution where id = ? for update nowait",
                Long.class,
                runId));
      } finally {
        treeLockHolder.rollback();
      }
      var admission = answer.get(10, TimeUnit.SECONDS);
      assertEquals(Status.PENDING, admission.status());
      assertEquals(requestId.toString(), admission.requestId());
      assertEquals(0, fullPathReads.get(), "answer admission must not load the full history");
    }

    var pendingQuestion = pending.questions(fixture.actor(), null, null, null, 1).getFirst();
    assertEquals(question.interactionId(), pendingQuestion.interactionId());
    assertEquals(AnswerStatus.PENDING, pendingQuestion.answerStatus());
    assertEquals(requestId.toString(), pendingQuestion.answerRequestId());
    assertEquals(
        Status.PENDING,
        answerService
            .answer(actor, fixture.threadId(), runId, requestId, question.questionId(), response)
            .status());
    var reordered =
        HarnessJson.STRICT_DECIMAL.readTree(
            "{\"answers\":{\"name\":{\"text\":\"fixture\"}},\"kind\":\"answered\"}");
    assertEquals(
        Status.PENDING,
        answerService
            .answer(actor, fixture.threadId(), runId, requestId, question.questionId(), reordered)
            .status());
    var storedAttempt =
        HarnessJson.STRICT_DECIMAL
            .readTree(
                jdbc.queryForObject(
                    "select journal::text from local_execution where id = ?", String.class, runId))
            .path("answerAttempts")
            .path(requestId.toString());
    assertTrue(storedAttempt.path("answerJson").isObject());
    assertEquals(response, storedAttempt.path("answerJson"));
    var requestConflict =
        assertThrows(
            DomainException.class,
            () ->
                answerService.answer(
                    actor,
                    fixture.threadId(),
                    runId,
                    requestId,
                    question.questionId(),
                    HarnessJson.STRICT_DECIMAL.readTree(
                        "{\"kind\":\"answered\",\"answers\":{\"name\":{\"text\":\"other\"}}}")));
    assertEquals("LOCAL_QUESTION_ALREADY_ANSWERED", requestConflict.reason());
    var pendingConflict =
        assertThrows(
            DomainException.class,
            () ->
                answerService.answer(
                    actor,
                    fixture.threadId(),
                    runId,
                    UUID.randomUUID(),
                    question.questionId(),
                    response));
    assertEquals(DomainErrorCode.CONFLICT, pendingConflict.code());
    assertEquals("LOCAL_QUESTION_ALREADY_ANSWERED", pendingConflict.reason());

    Answer firstAnswer = journal.prepare(claim, route).answer();
    assertEquals(requestId, firstAnswer.requestId());
    assertEquals(question.questionId(), firstAnswer.questionId());
    assertEquals(
        "{\"answers\":{\"name\":{\"text\":\"fixture\"}},\"kind\":\"answered\"}",
        firstAnswer.answerJson());
    journal.beforeControl(claim, route, firstAnswer);
    var unknownQuestion = pending.questions(fixture.actor(), null, null, null, 1).getFirst();
    assertEquals(question.interactionId(), unknownQuestion.interactionId());
    assertEquals(AnswerStatus.UNKNOWN, unknownQuestion.answerStatus());
    assertEquals(
        Status.UNKNOWN,
        answerService
            .answer(actor, fixture.threadId(), runId, requestId, question.questionId(), response)
            .status());
    var unknownConflict =
        assertThrows(
            DomainException.class,
            () ->
                answerService.answer(
                    actor,
                    fixture.threadId(),
                    runId,
                    UUID.randomUUID(),
                    question.questionId(),
                    response));
    assertEquals(DomainErrorCode.CONFLICT, unknownConflict.code());
    assertEquals("LOCAL_QUESTION_ALREADY_ANSWERED", unknownConflict.reason());

    Snapshot rejected =
        new Snapshot(
            State.RUNNING,
            History.COMPLETE,
            "native-epoch",
            0,
            0,
            "",
            "{\"kind\":\"rejected\"}",
            question.questionId(),
            null,
            false,
            NoStart.UNSPECIFIED);
    assertTrue(journal.recordAnswer(claim, route, firstAnswer, rejected));
    var rejectedQuestion = pending.questions(fixture.actor(), null, null, null, 1).getFirst();
    assertEquals(question.interactionId(), rejectedQuestion.interactionId());
    assertEquals(AnswerStatus.REJECTED, rejectedQuestion.answerStatus());
    assertEquals(
        Status.REJECTED,
        answerService
            .answer(actor, fixture.threadId(), runId, requestId, question.questionId(), response)
            .status());

    UUID retryRequestId = UUID.randomUUID();
    var retryReceipt =
        answerService.answer(
            actor, fixture.threadId(), runId, retryRequestId, question.questionId(), response);
    assertEquals(Status.PENDING, retryReceipt.status());
    Answer retryAnswer = journal.prepare(claim, route).answer();
    assertEquals(retryRequestId, retryAnswer.requestId());
    journal.beforeControl(claim, route, retryAnswer);
    var retryQuestion = pending.questions(fixture.actor(), null, null, null, 1).getFirst();
    assertEquals(question.interactionId(), retryQuestion.interactionId());
    assertEquals(AnswerStatus.UNKNOWN, retryQuestion.answerStatus());
    Snapshot accepted =
        new Snapshot(
            State.RUNNING,
            History.COMPLETE,
            "native-epoch",
            0,
            0,
            "",
            "{\"kind\":\"answered\"}",
            question.questionId(),
            null,
            false,
            NoStart.UNSPECIFIED);
    assertTrue(journal.recordAnswer(claim, route, retryAnswer, accepted));
    var replay =
        answerService.answer(
            actor, fixture.threadId(), runId, retryRequestId, question.questionId(), response);
    assertEquals(Status.ACCEPTED, replay.status());
    assertEquals("ANSWERED", replay.resultCode());
    assertEquals(retryRequestId.toString(), replay.requestId());
    assertEquals(question.questionId(), replay.questionId());
    assertTrue(pending.questions(fixture.actor(), null, null, null, 1).isEmpty());
  }

  // lockForLeaseCheck 先锁行，再单独查询 database_now；记录紧接该次采样的 Work 写入。
  private static final class ScheduleProbe extends PostgresqlStatementProbe {
    private final Thread worker = Thread.currentThread();
    private Timestamp sampled;
    private Timestamp writtenAt;

    ScheduleProbe(DataSource target) {
      super(target);
    }

    void reset() {
      sampled = null;
      writtenAt = null;
    }

    @Override
    PreparedStatement observe(String sql, PreparedStatement statement) {
      if (Thread.currentThread() != worker) {
        return statement;
      }
      if (sql.equals("select date_trunc('milliseconds', statement_timestamp()) as database_now")) {
        return wrap(
            PreparedStatement.class,
            (method, args) -> {
              Object result = invoke(statement, method, args);
              if (result instanceof ResultSet rows) {
                return wrap(
                    ResultSet.class,
                    (read, params) -> {
                      Object value = invoke(rows, read, params);
                      if (value instanceof Timestamp time) {
                        sampled = time;
                      }
                      return value;
                    });
              }
              return result;
            });
      }
      if (sql.startsWith("update durable_work set ")) {
        writtenAt = sampled;
        sampled = null;
      }
      return statement;
    }

    void assertDatabaseSchedule(JdbcTemplate jdbc, Long runId, long delayMillis) {
      assertNotNull(writtenAt);
      assertEquals(
          writtenAt.toInstant().plusMillis(delayMillis),
          jdbc.queryForObject(
                  "select available_at from durable_work where target_id = ?",
                  Timestamp.class,
                  runId)
              .toInstant());
    }
  }

  private static void wakeLocalTurn(
      HarnessStore store, Long threadId, WorkTarget target, EnvironmentId env) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(target, env);
          return null;
        });
  }

  /** 父 Thread 积累大量已冻结 Join 的历史规模；只提供索引选择所需的行，因此不建立被引用的 Thread 与 Entry。 */
  private static void seedFinishedJoins(JdbcTemplate jdbc, Long parentId, int count) {
    jdbc.execute(
        """
        begin;
        set local session_replication_role = replica;
        insert into harness_thread_join (invocation_id, parent_thread_id,
            child_thread_id, source_command_sequence, title, delivery, terminal_entry_id)
        select 900000 + generate_series, '%s', 1900000 + generate_series, 1, 'finished',
            'NOTIFY_PARENT', 2900000 + generate_series
        from generate_series(1, %d);
        commit;
        analyze harness_thread_join;
        """
            .formatted(parentId, count));
  }

  private static void assertPlanUsesIndex(AtomicReference<String> plan, String index) {
    String explain = plan.get();
    assertNotNull(explain, "expected an EXPLAIN plan for the production query");
    assertTrue(explain.contains(index), explain);
  }

  private static void awaitTreeLockWait(JdbcTemplate jdbc, int holderPid)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Integer waiters =
          jdbc.queryForObject(
              """
              select count(*) from pg_stat_activity
              where ? = any(pg_blocking_pids(pid)) and wait_event_type = 'Lock'
                and query like 'select true from pg_advisory_xact_lock%'
              """,
              Integer.class, holderPid);
      if (waiters != null && waiters > 0) {
        return;
      }
      Thread.sleep(10);
    }
    assertTrue(false, "LocalInteractionService did not block on the held execution-tree lock");
  }

  private static HarnessRuntime runtime(HarnessStore store, UUID node) {
    var driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            env -> Optional.empty(),
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")),
            () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
            mock(ScheduledExecutorService.class),
            Runnable::run);
    return new HarnessRuntime(store, new DriverRegistry(driver), () -> new CompactionConfig(1024));
  }

  @Test
  void oneNativeProcessAcrossMultipleTurnsDistinguishesRunControlAndEntryPositions() {
    var store = resetStore();
    var node = UUID.randomUUID();
    var env = EnvironmentId.of(nextFixtureId());
    var route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    seedRoute(
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource()),
        env,
        node,
        route.instance(),
        route.generation());
    Long runId = nextFixtureId();
    Long controlId = nextFixtureId();
    var seed = seedLocalTurn(store, env, runId, localPreparation(env), controlId);
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            PREPARATION,
            () -> new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));

    var claim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, runId), node);
    var launch = journal.prepare(claim, route);
    assertNotNull(launch);
    assertEquals(controlId, launch.authorization().controlId());
    assertFalse(runId.equals(launch.authorization().controlId()));

    Long[] positions =
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              var local = privateStore(tx);
              var initial = local.lock(runId).orElseThrow();
              Long launchEntryId = initial.launchEntryId();
              assertEquals(seed.start(), launchEntryId);
              assertNull(initial.lastTurnEndEntryId());
              assertNull(initial.terminalEntryId());

              var settings =
                  ((TurnStartPayload) tx.entries().find(launchEntryId).orElseThrow().payload())
                      .settings();
              Long firstEnd = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          firstEnd,
                          initial.sessionId(),
                          seed.input(),
                          new TurnEndPayload(
                              launchEntryId,
                              TurnEndOutcome.CANCELLED,
                              false,
                              TurnEndReason.CANCELLED),
                          tx.now()));
              local.closeStep(runId, firstEnd);

              var afterFirst = local.find(runId).orElseThrow();
              assertEquals(firstEnd, afterFirst.lastTurnEndEntryId());
              assertNull(afterFirst.terminalEntryId());

              Long secondStart = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          secondStart,
                          initial.sessionId(),
                          firstEnd,
                          new TurnStartPayload(
                              TurnStartReason.INPUT,
                              settings,
                              seed.threadId(),
                              ((TurnStartPayload)
                                      tx.entries().find(launchEntryId).orElseThrow().payload())
                                  .identity()),
                          tx.now()));
              Long lastTurnEnd = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          lastTurnEnd,
                          initial.sessionId(),
                          secondStart,
                          new TurnEndPayload(
                              secondStart,
                              TurnEndOutcome.CANCELLED,
                              false,
                              TurnEndReason.CANCELLED),
                          tx.now()));
              local.closeStep(runId, lastTurnEnd);

              var afterSecond = local.find(runId).orElseThrow();
              assertEquals(launchEntryId, afterSecond.launchEntryId());
              assertEquals(lastTurnEnd, afterSecond.lastTurnEndEntryId());
              assertNull(afterSecond.terminalEntryId());

              // 最终事实位置允许是非 TURN_END 的事实 Entry。
              Long finalFact = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          finalFact,
                          initial.sessionId(),
                          lastTurnEnd,
                          new SystemPayload(
                              Map.of("native-final", "fact"), List.of(), List.of(), false),
                          tx.now()));
              local.end(runId, finalFact, "SUCCEEDED");
              local.end(runId, finalFact, "SUCCEEDED");
              return new Long[] {launchEntryId, firstEnd, lastTurnEnd, finalFact};
            });

    var stored = privateTurn(store, runId);
    assertEquals(positions[0], stored.launchEntryId());
    assertEquals(positions[2], stored.lastTurnEndEntryId());
    assertEquals(positions[3], stored.terminalEntryId());
    assertEquals("SUCCEEDED", stored.terminalStatus());
    assertNotEquals(stored.launchEntryId(), stored.lastTurnEndEntryId());
    assertNotEquals(stored.launchEntryId(), stored.terminalEntryId());
    assertNotEquals(stored.lastTurnEndEntryId(), stored.terminalEntryId());

    store.readSnapshot(
        tx -> {
          var fact = tx.exits().find(runId).orElseThrow();
          assertEquals(ExecutionExitKind.LOCAL_EXECUTION, fact.kind());
          assertEquals(stored.launchEntryId(), fact.turnStartEntryId());
          return null;
        });

    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var columns =
        jdbc.queryForMap(
            "select launch_entry_id, last_turn_end_entry_id, terminal_entry_id from local_execution where id = ?",
            runId);
    assertEquals(stored.launchEntryId().toString(), columns.get("launch_entry_id").toString());
    assertEquals(
        stored.lastTurnEndEntryId().toString(), columns.get("last_turn_end_entry_id").toString());
    assertEquals(stored.terminalEntryId().toString(), columns.get("terminal_entry_id").toString());
    assertEquals(
        "LOCAL_EXECUTION",
        jdbc.queryForObject(
            "select target_kind from durable_work where target_id = ?", String.class, runId));
  }

  @Test
  void nativeLaunchWritesTurnStartOnlyOnModelStepEvidence() {
    var store = resetStore();
    UUID node = UUID.randomUUID();
    var env = EnvironmentId.of(nextFixtureId());
    var route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    seedRoute(
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource()),
        env,
        node,
        route.instance(),
        route.generation());
    Long runId = nextFixtureId();
    var seed = seedLocalLaunch(store, env, runId);
    Long controlId =
        ((IdentityPayload)
                store.readSnapshot(tx -> tx.entries().find(seed.start()).orElseThrow().payload()))
            .identity()
            .controlId();
    assertFalse(runId.equals(controlId));
    var drivers = new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class)));
    var journal =
        new PostgresqlLocalTurnJournal(store, node, ignored -> {}, PREPARATION, () -> drivers);
    var claim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, runId), node);
    var prepared = journal.prepare(claim, route);
    assertNotNull(prepared);
    assertEquals(controlId, prepared.authorization().controlId());

    journal.commitEvents(
        claim,
        route,
        List.of(event(runId, "launch-epoch", 1, EventKind.RECORD, sessionFrame(), false)));
    store.readSnapshot(
        tx -> {
          var thread = tx.threads().find(seed.threadId()).orElseThrow();
          var path = tx.entries().loadPath(thread.headEntryId());
          assertTrue(path.openTurnStart().isEmpty());
          assertTrue(
              path.entries().stream().noneMatch(e -> e.payload() instanceof TurnStartPayload));
          assertEquals(
              seed.start(), tx.threads().find(seed.threadId()).orElseThrow().headEntryId());
          var row = privateStore(tx).find(runId).orElseThrow();
          assertEquals(seed.start(), row.launchEntryId());
          assertNull(row.terminalEntryId());
          assertTrue(ActiveExecutionQuery.find(tx, runId, drivers).isPresent());
          return null;
        });

    journal.commitEvents(
        claim,
        route,
        List.of(
            event(
                runId,
                "launch-epoch",
                2,
                EventKind.RECORD,
                "{\"type\":\"text\",\"step\":1,\"text\":\"first model reply\"}",
                false)));
    store.readSnapshot(
        tx -> {
          var thread = tx.threads().find(seed.threadId()).orElseThrow();
          var path = tx.entries().loadPath(thread.headEntryId());
          var open = path.openTurnStart().orElseThrow();
          assertNotEquals(seed.start(), open.id());
          var start = (TurnStartPayload) open.payload();
          assertEquals(controlId, start.identity().controlId());
          int openIndex = path.entries().indexOf(open);
          assertTrue(indexAfterLaunch(path, seed.start(), open.id()));
          assertTrue(
              path.entries().subList(openIndex + 1, path.entries().size()).stream()
                  .anyMatch(
                      e ->
                          e.payload() instanceof MessagePayload m
                              && m.message().role() == AgentMessageRole.USER));
          var row = privateStore(tx).find(runId).orElseThrow();
          assertEquals(seed.start(), row.launchEntryId());
          assertNull(row.terminalEntryId());
          return null;
        });

    journal.commitEvents(
        claim,
        route,
        List.of(
            event(
                runId,
                "launch-epoch",
                3,
                EventKind.RECORD,
                "{\"type\":\"step\",\"step\":1,\"continues\":false}",
                false),
            event(
                runId,
                "launch-epoch",
                4,
                EventKind.TERMINAL,
                "{\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}}",
                false)));
    var row = privateTurn(store, runId);
    assertEquals("SUCCEEDED", row.terminalStatus());
    assertNotNull(row.lastTurnEndEntryId());
    assertEquals(row.lastTurnEndEntryId(), row.terminalEntryId());
    store.readSnapshot(
        tx -> {
          var end = tx.entries().find(row.terminalEntryId()).orElseThrow();
          assertTrue(end.payload() instanceof TurnEndPayload);
          return null;
        });
  }

  private static boolean indexAfterLaunch(EntryPath path, Long launchId, Long openId) {
    int launch = -1;
    int open = -1;
    for (int i = 0; i < path.entries().size(); i++) {
      if (path.entries().get(i).id().equals(launchId)) {
        launch = i;
      }
      if (path.entries().get(i).id().equals(openId)) {
        open = i;
      }
    }
    return launch >= 0 && open > launch;
  }

  @Test
  void nativeLaunchFailureClosesWithTerminalFactAndPreservesCursorErrorAndExitFence() {
    var store = resetStore();
    UUID node = UUID.randomUUID();
    var env = EnvironmentId.of(nextFixtureId());
    var route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    seedRoute(
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource()),
        env,
        node,
        route.instance(),
        route.generation());
    Long runId = nextFixtureId();
    var seed = seedLocalLaunch(store, env, runId);
    var drivers = new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class)));
    var journal =
        new PostgresqlLocalTurnJournal(store, node, ignored -> {}, PREPARATION, () -> drivers);
    var claim = claim(store, new WorkTarget(LocalTurnWorker.TYPE, runId), node);
    journal.prepare(claim, route);
    journal.beforeStart(claim, route);
    journal.commitEvents(
        claim,
        route,
        List.of(event(runId, "fail-epoch", 1, EventKind.RECORD, sessionFrame(), false)));
    journal.commitEvents(
        claim,
        route,
        List.of(
            event(
                runId,
                "fail-epoch",
                2,
                EventKind.TERMINAL,
                "{\"type\":\"ended\",\"outcome\":{\"kind\":\"failed\",\"code\":\"session_open_failed\",\"message\":\"not signed in\"}}",
                false)));

    Long terminalFactId = privateTurn(store, runId).terminalEntryId();
    assertNotNull(terminalFactId);
    store.readSnapshot(
        tx -> {
          var thread = tx.threads().find(seed.threadId()).orElseThrow();
          var row = privateStore(tx).find(runId).orElseThrow();
          assertEquals("FAILED", row.terminalStatus());
          assertNull(row.lastTurnEndEntryId());
          assertEquals(terminalFactId, row.terminalEntryId());
          assertEquals(2L, row.cursor());
          assertEquals(terminalFactId, thread.headEntryId());
          var path = tx.entries().loadPath(thread.headEntryId());
          assertTrue(
              path.entries().stream()
                  .noneMatch(
                      e ->
                          e.payload() instanceof TurnStartPayload
                              || e.payload() instanceof TurnEndPayload
                              || e.payload() instanceof AssistantErrorPayload));
          var terminal = (NativeTerminalPayload) path.head().payload();
          assertEquals("SESSION_OPEN_FAILED", terminal.error().code());
          assertEquals("not signed in", terminal.error().message());
          var launch =
              (NativeLaunchPayload) tx.entries().find(seed.start()).orElseThrow().payload();
          assertFalse(launch.input().isEmpty());
          var activity = ExecutionActivity.read(tx, thread, drivers);
          assertEquals(ThreadRuntimeStatus.EXIT_PENDING, activity.status());
          assertEquals(terminal.identity().controlId(), activity.identity().controlId());
          assertFalse(terminal.identity().controlId().equals(runId));
          var fact = tx.exits().find(runId).orElseThrow();
          assertEquals(ExecutionExitState.UNCONFIRMED, fact.state());
          assertEquals(seed.start(), fact.turnStartEntryId());
          return null;
        });

    journal.commitEvents(
        claim, route, List.of(event(runId, "fail-epoch", 3, EventKind.EXIT, null, true)));
    journal.yield(claim, true, true);
    store.readSnapshot(
        tx -> {
          assertTrue(privateStore(tx).find(runId).isEmpty());
          assertTrue(tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, runId)).isEmpty());
          var thread = tx.threads().find(seed.threadId()).orElseThrow();
          assertEquals(terminalFactId, thread.headEntryId());
          var activity = ExecutionActivity.read(tx, thread, drivers);
          assertEquals(ThreadRuntimeStatus.IDLE, activity.status());
          return null;
        });
  }

  private static String sessionFrame() {
    return "{\"type\":\"session\",\"nativeSessionId\":\"fixture\",\"capabilities\":{\"answer\":true,\"approve\":false,\"steer\":false,\"stopJob\":false}}";
  }

  private static Event event(
      Long runId, String epoch, long cursor, EventKind kind, String json, boolean exited) {
    if (json != null) {
      var frame = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(json);
      frame.put("streamEpoch", epoch);
      frame.put("seq", cursor);
      json = frame.toString();
    }
    return new Event(runId, epoch, cursor, kind, json, exited);
  }

  private static LocalExecutionStore.Execution privateTurn(HarnessStore store, Long runId) {
    return store.readSnapshot(tx -> privateStore(tx).find(runId).orElseThrow());
  }

  private static ClaimedWork claim(HarnessStore store, WorkTarget target, UUID node) {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(target.type(), UUID.randomUUID(), Duration.ofMinutes(2), node)
                .orElseThrow());
  }

  private static void seedRoute(
      JdbcTemplate jdbc, EnvironmentId env, UUID node, UUID daemon, UUID route) {
    Long owner = nextFixtureId();
    jdbc.update(
        "insert into user_account(id, username, password_hash, role) values (?, 'local-test', 'test', 'USER')",
        owner);
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, config)
        values (?, ?, 'fixture', repeat('a', 64), '{}'::jsonb)
        """,
        env.value(),
        owner);
    jdbc.update(
        """
        insert into environment_connection (environment_id, cluster_node_id, lease_token,
          daemon_instance_id, route_generation, daemon_public_key, status, last_seen_at, lease_until)
        values (?, ?, gen_random_uuid(), ?, ?, decode(repeat('01', 32), 'hex'), 'READY',
          statement_timestamp(), statement_timestamp() + interval '1 hour')
        """,
        env.value(),
        node,
        daemon,
        route);
  }
}
