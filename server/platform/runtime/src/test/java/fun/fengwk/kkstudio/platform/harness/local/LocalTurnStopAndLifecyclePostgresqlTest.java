package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.connectEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.localPreparation;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.privateStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Abort;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Attach;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Control;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.EventKind;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.NoStart;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Start;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal.Prepared;
import fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.Seed;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 验证 LocalTurnWorker 租约心跳/移交（S2）与 LocalAgentDriver.stop 即时唤醒/未启动清理/多树锁序（S4）。 */
class LocalTurnStopAndLifecyclePostgresqlTest {

  private static final ProcessorLeaseConfig DEFAULT_LEASE =
      new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10));

  private static final PostgresqlLocalTurnJournal.Preparation PREPARATION =
      new PostgresqlLocalTurnJournal.Preparation() {
        @Override
        public Prepared<PreparedPlan> prepare(
            Execution execution,
            LocalTurnPlan plan,
            UUID cut,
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

  private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
  private final ExecutorService heartbeatExecutor = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void tearDown() {
    scheduler.shutdownNow();
    heartbeatExecutor.shutdownNow();
  }

  @Test
  void stopWakesBackingOffStartedLocalTurnImmediatelyAndPreservesUnconfirmedExit() {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    UUID runId = UUID.randomUUID();
    Seed seed = seedLocalTurn(store, env, runId, localPreparation(env));

    List<Control> sent = new CopyOnWriteArrayList<>();
    LocalTurnGateway.Connection connection =
        new LocalTurnGateway.Connection() {
          @Override
          public Route route() {
            return route;
          }

          @Override
          public Snapshot exchange(UUID id, String requestId, UUID executionId, Control control) {
            sent.add(control);
            return new Snapshot(
                State.RUNNING,
                History.COMPLETE,
                "stop-epoch",
                0,
                0,
                "",
                "",
                "",
                null,
                false,
                NoStart.UNSPECIFIED);
          }

          @Override
          public LocalTurnGateway.Stream subscribe(
              UUID id, UUID executionId, String epoch, long cursor) {
            throw new AssertionError("no events to subscribe");
          }
        };

    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.of(connection),
            PREPARATION,
            registryRef::get,
            () -> DEFAULT_LEASE,
            scheduler,
            heartbeatExecutor);
    DriverRegistry registry = new DriverRegistry(driver, new FakeAgentDriver("builtin"));
    registryRef.set(registry);
    HarnessRuntime runtime = new HarnessRuntime(store, registry, () -> new CompactionConfig(1024));

    PostgresqlLocalTurnJournal journal =
        new PostgresqlLocalTurnJournal(store, node, ignored -> {}, PREPARATION, registryRef::get);
    ClaimedWork initialClaim = claimNext(store, node, Duration.ofMinutes(2)).orElseThrow();
    assertNotNull(journal.prepare(initialClaim, route));
    journal.beforeStart(initialClaim, route);
    reschedule(store, initialClaim, Duration.ofSeconds(30));
    assertTrue(claimNext(store, node, Duration.ofMinutes(2)).isEmpty());

    long version =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
    runtime.stopTurn(
        new TurnStopCommand(
            seed.threadId(), seed.actor(), seed.controlId(), UUID.randomUUID(), version));

    assertEquals(
        "CANCELLED",
        store.readSnapshot(tx -> privateStore(tx).find(runId).orElseThrow().terminalStatus()));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));

    ClaimedWork woken = claimNext(store, node, Duration.ofMinutes(2)).orElse(null);
    assertNotNull(woken, "Stop must wake backing-off LOCAL_EXECUTION work immediately");
    driver.works().getFirst().process(woken);
    assertTrue(
        sent.stream().anyMatch(Abort.class::isInstance),
        "Woken worker must send Abort to Daemon immediately");
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
  }

  @Test
  void stopCleansUpProvablyUnstartedLocalTurnWithoutOrphanWork() {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    UUID runId = UUID.randomUUID();
    Seed seed = seedLocalTurn(store, env, runId, localPreparation(env));

    ClaimedWork initialClaim = claimNext(store, node, Duration.ofMinutes(2)).orElseThrow();
    reschedule(store, initialClaim, Duration.ofSeconds(30));

    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.empty(),
            PREPARATION,
            registryRef::get,
            () -> DEFAULT_LEASE,
            scheduler,
            heartbeatExecutor);
    DriverRegistry registry = new DriverRegistry(driver, new FakeAgentDriver("builtin"));
    registryRef.set(registry);
    HarnessRuntime runtime = new HarnessRuntime(store, registry, () -> new CompactionConfig(1024));

    long version =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
    UUID stopRequestId = UUID.randomUUID();
    TurnStopCommand stop =
        new TurnStopCommand(
            seed.threadId(), seed.actor(), seed.controlId(), stopRequestId, version);
    assertNotEquals(seed.controlId(), runId);
    DomainException wrongRunStop =
        assertThrows(
            DomainException.class,
            () ->
                runtime.stopTurn(
                    new TurnStopCommand(
                        seed.threadId(), seed.actor(), runId, UUID.randomUUID(), version)));
    assertEquals("TURN_TARGET_INACTIVE", wrongRunStop.reason());
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isPresent());
    runtime.stopTurn(stop);

    assertTrue(
        store.readSnapshot(tx -> privateStore(tx).find(runId)).isEmpty(),
        "Provably unstarted local_execution row must be deleted on Stop");
    assertTrue(
        store
            .readSnapshot(tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, runId)))
            .isEmpty(),
        "Provably unstarted LOCAL_EXECUTION durable_work must be deleted on Stop");
    assertTrue(store.readSnapshot(tx -> tx.exits().find(runId)).isEmpty());
    var snapshot = runtime.getThreadSnapshot(seed.threadId());
    assertEquals(ThreadExecutionControl.STOPPED, snapshot.thread().executionControl());
    assertEquals(ThreadRuntimeStatus.IDLE, snapshot.runtimeStatus());
    assertNotNull(runtime.stopTurn(stop));
  }

  @Test
  void stopOnAuthorizedNotOfferedTurnKeepsExitFactAndWakesWorkerToConfirmNotStarted() {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    UUID runId = UUID.randomUUID();
    Seed seed = seedLocalTurn(store, env, runId, localPreparation(env));

    List<Control> sent = new CopyOnWriteArrayList<>();
    LocalTurnGateway.Connection connection =
        new LocalTurnGateway.Connection() {
          @Override
          public Route route() {
            return route;
          }

          @Override
          public Snapshot exchange(UUID id, String requestId, UUID executionId, Control control) {
            sent.add(control);
            throw new AssertionError("authorized unoffered stopped turn must not call Daemon");
          }

          @Override
          public LocalTurnGateway.Stream subscribe(
              UUID id, UUID executionId, String epoch, long cursor) {
            throw new AssertionError("no events to subscribe");
          }
        };

    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.of(connection),
            PREPARATION,
            registryRef::get,
            () -> DEFAULT_LEASE,
            scheduler,
            heartbeatExecutor);
    DriverRegistry registry = new DriverRegistry(driver, new FakeAgentDriver("builtin"));
    registryRef.set(registry);
    HarnessRuntime runtime = new HarnessRuntime(store, registry, () -> new CompactionConfig(1024));

    // prepare() 登记了 STARTING + UNCONFIRMED 退出事实，但尚未 beforeStart（offered=false）。
    PostgresqlLocalTurnJournal journal =
        new PostgresqlLocalTurnJournal(store, node, ignored -> {}, PREPARATION, registryRef::get);
    ClaimedWork initialClaim = claimNext(store, node, Duration.ofMinutes(2)).orElseThrow();
    assertNotNull(journal.prepare(initialClaim, route));
    reschedule(store, initialClaim, Duration.ofSeconds(30));

    long version =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
    runtime.stopTurn(
        new TurnStopCommand(
            seed.threadId(), seed.actor(), seed.controlId(), UUID.randomUUID(), version));

    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isPresent());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(seed.controlId())).isEmpty());
    assertTrue(store.readSnapshot(tx -> tx.exits().find(seed.controlId())).isEmpty());

    ClaimedWork woken = claimNext(store, node, Duration.ofMinutes(2)).orElse(null);
    assertNotNull(woken, "Authorized turn must be woken immediately on Stop");
    driver.works().getFirst().process(woken);

    assertTrue(sent.isEmpty());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isEmpty());
    assertTrue(
        store
            .readSnapshot(tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, runId)))
            .isEmpty());
  }

  @Test
  void stopOnLogicallyClosedTurnAwaitingExitWakesBackingOffWork() {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    UUID runId = UUID.randomUUID();
    Seed seed = seedLocalTurn(store, env, runId, localPreparation(env));

    List<Control> sent = new CopyOnWriteArrayList<>();
    LocalTurnGateway.Connection connection =
        new LocalTurnGateway.Connection() {
          @Override
          public Route route() {
            return route;
          }

          @Override
          public Snapshot exchange(UUID id, String requestId, UUID executionId, Control control) {
            sent.add(control);
            return new Snapshot(
                State.RUNNING,
                History.COMPLETE,
                "closed-epoch",
                4,
                4,
                "",
                "",
                "",
                null,
                false,
                NoStart.UNSPECIFIED);
          }

          @Override
          public LocalTurnGateway.Stream subscribe(
              UUID id, UUID executionId, String epoch, long cursor) {
            throw new AssertionError("no events to subscribe");
          }
        };

    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.of(connection),
            PREPARATION,
            registryRef::get,
            () -> DEFAULT_LEASE,
            scheduler,
            heartbeatExecutor);
    DriverRegistry registry = new DriverRegistry(driver, new FakeAgentDriver("builtin"));
    registryRef.set(registry);
    HarnessRuntime runtime = new HarnessRuntime(store, registry, () -> new CompactionConfig(1024));

    PostgresqlLocalTurnJournal journal =
        new PostgresqlLocalTurnJournal(store, node, ignored -> {}, PREPARATION, registryRef::get);
    ClaimedWork initialClaim = claimNext(store, node, Duration.ofMinutes(2)).orElseThrow();
    assertNotNull(journal.prepare(initialClaim, route));
    journal.beforeStart(initialClaim, route);
    journal.commitEvents(
        initialClaim,
        route,
        List.of(
            event(
                runId,
                "closed-epoch",
                1,
                EventKind.RECORD,
                "{\"type\":\"session\",\"nativeSessionId\":\"fixture\",\"capabilities\":{\"answer\":true,\"approve\":false,\"steer\":true,\"stopJob\":true}}",
                false),
            event(
                runId,
                "closed-epoch",
                2,
                EventKind.RECORD,
                "{\"type\":\"text\",\"step\":1,\"text\":\"done\"}",
                false),
            event(
                runId,
                "closed-epoch",
                3,
                EventKind.RECORD,
                "{\"type\":\"step\",\"step\":1,\"continues\":false}",
                false),
            event(
                runId,
                "closed-epoch",
                4,
                EventKind.TERMINAL,
                "{\"type\":\"ended\",\"outcome\":{\"kind\":\"completed\"}}",
                false)));
    assertEquals(
        "SUCCEEDED",
        store.readSnapshot(tx -> privateStore(tx).find(runId).orElseThrow().terminalStatus()));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
    reschedule(store, initialClaim, Duration.ofSeconds(30));
    assertTrue(claimNext(store, node, Duration.ofMinutes(2)).isEmpty());

    runtime.stopRoot(seed.threadId());

    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
    ClaimedWork woken = claimNext(store, node, Duration.ofMinutes(2)).orElse(null);
    assertNotNull(
        woken, "Stop must wake backing-off LOCAL_EXECUTION work awaiting exit confirmation");
    driver.works().getFirst().process(woken);
    assertTrue(sent.stream().anyMatch(Abort.class::isInstance));
  }

  @Test
  void stopRootWithMultipleLocalChildrenObeysWorkLockOrderEvenInReverseRunIdOrder() {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());

    UUID parentThread = seedThreadBaseline(store).threadId();
    // 故意让后创建的子节点持有更大 runId，contexts.reversed() 先收敛较大 runId 再收敛较小 runId。
    UUID lowRunId = UUID.fromString("00000001-0000-4000-8000-000000000001");
    UUID highRunId = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff");
    UUID unstartedRunId = UUID.fromString("88888888-8888-4888-8888-888888888888");
    Seed firstChild = seedLocalTurn(store, env, lowRunId, localPreparation(env));
    Seed secondChild = seedLocalTurn(store, env, highRunId, localPreparation(env));
    Seed thirdChild = seedLocalTurn(store, env, unstartedRunId, localPreparation(env));

    for (UUID childId :
        List.of(firstChild.threadId(), secondChild.threadId(), thirdChild.threadId())) {
      jdbc()
          .update(
              "update harness_thread set kind = 'SUBAGENT', request_hash = null, parent_thread_id = ?, root_thread_id = ? where id = ?",
              parentThread,
              parentThread,
              childId);
    }

    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.empty(),
            PREPARATION,
            registryRef::get,
            () -> DEFAULT_LEASE,
            scheduler,
            heartbeatExecutor);
    DriverRegistry registry = new DriverRegistry(driver, new FakeAgentDriver("builtin"));
    registryRef.set(registry);
    HarnessRuntime runtime = new HarnessRuntime(store, registry, () -> new CompactionConfig(1024));

    PostgresqlLocalTurnJournal journal =
        new PostgresqlLocalTurnJournal(store, node, ignored -> {}, PREPARATION, registryRef::get);
    for (int i = 0; i < 3; i++) {
      ClaimedWork claim = claimNext(store, node, Duration.ofMinutes(2)).orElseThrow();
      if (!unstartedRunId.equals(claim.target().id())) {
        assertNotNull(journal.prepare(claim, route));
        journal.beforeStart(claim, route);
      }
      reschedule(store, claim, Duration.ofSeconds(30));
    }
    assertTrue(claimNext(store, node, Duration.ofMinutes(2)).isEmpty());

    runtime.stopRoot(parentThread);

    // 未启动子任务已直接清理；两个已启动子任务均保留退出事实并被同事务立即唤醒。
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(unstartedRunId)).isEmpty());
    assertTrue(
        store
            .readSnapshot(
                tx -> tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, unstartedRunId)))
            .isEmpty());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(lowRunId).orElseThrow().state()));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(highRunId).orElseThrow().state()));

    ClaimedWork firstWoken = claimNext(store, node, Duration.ofMinutes(2)).orElse(null);
    ClaimedWork secondWoken = claimNext(store, node, Duration.ofMinutes(2)).orElse(null);
    assertNotNull(firstWoken);
    assertNotNull(secondWoken);
    assertEquals(
        Set.of(lowRunId, highRunId), Set.of(firstWoken.target().id(), secondWoken.target().id()));
    assertTrue(claimNext(store, node, Duration.ofMinutes(2)).isEmpty());
  }

  @Test
  void stopRacingBeforeStartBlocksStartAndReleasesClaimImmediately() throws Exception {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    UUID runId = UUID.randomUUID();
    Seed seed = seedLocalTurn(store, env, runId, localPreparation(env));

    CountDownLatch attachEntered = new CountDownLatch(1);
    CountDownLatch releaseAttach = new CountDownLatch(1);
    List<Control> sent = new CopyOnWriteArrayList<>();
    LocalTurnGateway.Connection connection =
        new LocalTurnGateway.Connection() {
          @Override
          public Route route() {
            return route;
          }

          @Override
          public Snapshot exchange(UUID id, String requestId, UUID executionId, Control control)
              throws InterruptedException {
            sent.add(control);
            if (control instanceof Attach) {
              attachEntered.countDown();
              assertTrue(releaseAttach.await(10, TimeUnit.SECONDS));
              return new Snapshot(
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
                  NoStart.UNSPECIFIED);
            }
            throw new AssertionError("Unexpected control after stop race: " + control);
          }

          @Override
          public LocalTurnGateway.Stream subscribe(
              UUID id, UUID executionId, String epoch, long cursor) {
            throw new AssertionError("no events to subscribe");
          }
        };

    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.of(connection),
            PREPARATION,
            registryRef::get,
            () -> DEFAULT_LEASE,
            scheduler,
            heartbeatExecutor);
    DriverRegistry registry = new DriverRegistry(driver, new FakeAgentDriver("builtin"));
    registryRef.set(registry);
    HarnessRuntime runtime = new HarnessRuntime(store, registry, () -> new CompactionConfig(1024));

    ClaimedWork initialClaim = claimNext(store, node, Duration.ofMinutes(2)).orElseThrow();
    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      Future<?> running = executor.submit(() -> driver.works().getFirst().process(initialClaim));
      assertTrue(attachEntered.await(5, TimeUnit.SECONDS));

      long version =
          store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().version());
      runtime.stopTurn(
          new TurnStopCommand(
              seed.threadId(), seed.actor(), seed.controlId(), UUID.randomUUID(), version));

      releaseAttach.countDown();
      running.get(5, TimeUnit.SECONDS);
    }

    assertTrue(sent.stream().noneMatch(Start.class::isInstance));
    ClaimedWork reclaimed = claimNext(store, node, Duration.ofMinutes(2)).orElse(null);
    assertNotNull(
        reclaimed,
        "ClaimLostSignal from stopped beforeStart must release lease immediately instead of waiting for expiry");
    driver.works().getFirst().process(reclaimed);
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.readSnapshot(tx -> tx.exits().find(runId).orElseThrow().state()));
    assertTrue(store.readSnapshot(tx -> privateStore(tx).find(runId)).isEmpty());
  }

  @Test
  void heartbeatPreventsLeaseExpiryAndConcurrentOverlapDuringSlowRpc() throws Exception {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    UUID runId = UUID.randomUUID();
    seedLocalTurn(store, env, runId, localPreparation(env));

    CountDownLatch attachEntered = new CountDownLatch(1);
    CountDownLatch releaseAttach = new CountDownLatch(1);
    LocalTurnGateway.Connection connection =
        new LocalTurnGateway.Connection() {
          @Override
          public Route route() {
            return route;
          }

          @Override
          public Snapshot exchange(UUID id, String requestId, UUID executionId, Control control)
              throws InterruptedException {
            if (control instanceof Attach) {
              attachEntered.countDown();
              assertTrue(releaseAttach.await(10, TimeUnit.SECONDS));
            }
            return new Snapshot(
                State.RUNNING,
                History.COMPLETE,
                "hb-epoch",
                0,
                0,
                "",
                "",
                "",
                null,
                false,
                NoStart.UNSPECIFIED);
          }

          @Override
          public LocalTurnGateway.Stream subscribe(
              UUID id, UUID executionId, String epoch, long cursor) {
            throw new AssertionError("no events to subscribe");
          }
        };

    ProcessorLeaseConfig shortLease =
        new ProcessorLeaseConfig(Duration.ofMillis(1200), Duration.ofMillis(250));
    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.of(connection),
            PREPARATION,
            registryRef::get,
            () -> shortLease,
            scheduler,
            heartbeatExecutor);
    registryRef.set(new DriverRegistry(driver, new FakeAgentDriver("builtin")));

    ClaimedWork claim = claimNext(store, node, Duration.ofMillis(1200)).orElseThrow();
    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      Future<?> running = executor.submit(() -> driver.works().getFirst().process(claim));
      assertTrue(attachEntered.await(5, TimeUnit.SECONDS));
      Thread.sleep(1500);
      Optional<ClaimedWork> overlapping = claimNext(store, node, Duration.ofMillis(1200));
      releaseAttach.countDown();
      running.get(10, TimeUnit.SECONDS);
      assertTrue(
          overlapping.isEmpty(),
          "WorkHeartbeat must keep lease renewed during slow RPC to prevent concurrent reclaim");
    }
  }

  @Test
  void handoverWorkInterruptsInFlightWorkerAndReleasesClaimImmediately() throws Exception {
    HarnessStore store = resetStore();
    EnvironmentId env = EnvironmentId.of(UUID.randomUUID());
    seedEnvironment(env.value());
    UUID node = UUID.randomUUID();
    Route route = new Route(env.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(env, node, route.instance(), route.generation());
    UUID runId = UUID.randomUUID();
    seedLocalTurn(store, env, runId, localPreparation(env));

    CountDownLatch attachEntered = new CountDownLatch(1);
    CountDownLatch neverReleased = new CountDownLatch(1);
    LocalTurnGateway.Connection connection =
        new LocalTurnGateway.Connection() {
          @Override
          public Route route() {
            return route;
          }

          @Override
          public Snapshot exchange(UUID id, String requestId, UUID executionId, Control control)
              throws InterruptedException {
            if (control instanceof Attach) {
              attachEntered.countDown();
              neverReleased.await(30, TimeUnit.SECONDS);
            }
            return new Snapshot(
                State.RUNNING,
                History.COMPLETE,
                "handover-epoch",
                0,
                0,
                "",
                "",
                "",
                null,
                false,
                NoStart.UNSPECIFIED);
          }

          @Override
          public LocalTurnGateway.Stream subscribe(
              UUID id, UUID executionId, String epoch, long cursor) {
            throw new AssertionError("no events to subscribe");
          }
        };

    AtomicReference<DriverRegistry> registryRef = new AtomicReference<>();
    AgentDriver driver =
        PostgresqlLocalTurnJournal.driver(
            store,
            node,
            ignored -> {},
            ignored -> Optional.of(connection),
            PREPARATION,
            registryRef::get,
            () -> DEFAULT_LEASE,
            scheduler,
            heartbeatExecutor);
    registryRef.set(new DriverRegistry(driver, new FakeAgentDriver("builtin")));

    ClaimedWork claim = claimNext(store, node, Duration.ofMinutes(2)).orElseThrow();
    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      Future<?> running = executor.submit(() -> driver.works().getFirst().process(claim));
      assertTrue(attachEntered.await(5, TimeUnit.SECONDS));

      driver.handoverWork();

      running.get(5, TimeUnit.SECONDS);
      Optional<ClaimedWork> reclaimed = claimNext(store, node, Duration.ofMinutes(2));
      assertTrue(
          reclaimed.isPresent(),
          "handoverWork must release the in-flight LOCAL_EXECUTION claim immediately");
      assertFalse(claim.leaseToken().equals(reclaimed.get().leaseToken()));
      var turn = store.readSnapshot(tx -> privateStore(tx).find(runId).orElseThrow());
      assertNull(turn.terminalStatus());
      assertEquals(
          0,
          HarnessJson.STRICT_DECIMAL
              .readTree(turn.journal())
              .path("rechecksWithoutEvidence")
              .asInt(0));
      assertEquals(
          0,
          jdbc()
              .queryForObject(
                  "select count(*) from harness_entry where kind = 'TURN_END'", Integer.class));
    } finally {
      neverReleased.countDown();
    }
  }

  private static Optional<ClaimedWork> claimNext(
      HarnessStore store, UUID node, Duration leaseDuration) {
    return store.transaction(
        tx -> tx.work().claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), leaseDuration, node));
  }

  private static void reschedule(HarnessStore store, ClaimedWork claim, Duration delay) {
    store.transaction(
        tx -> {
          tx.work().reschedule(claim, delay);
          return null;
        });
  }

  private static Event event(
      UUID turn, String epoch, long cursor, EventKind kind, String json, boolean exited) {
    if (json != null) {
      var frame = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(json);
      frame.put("streamEpoch", epoch);
      frame.put("seq", cursor);
      json = frame.toString();
    }
    return new Event(turn, epoch, cursor, kind, json, exited);
  }
}
