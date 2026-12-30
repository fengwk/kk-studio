package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.spi.ToolExecutionAuthorization;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;
import fun.fengwk.kkstudio.harness.tool.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceipt;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecOutcome;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.access.HarnessExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.harness.tool.gateway.HarnessToolGatewayConfiguration;
import fun.fengwk.kkstudio.platform.harness.tool.permission.BashSurfaceAnalyzer;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionEvaluator;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettings;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettingsProvider;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

/** PostgreSQL coverage for live host command sources and their independent remote receipts. */
class PostgresqlHarnessExecutionLookupTest {
  private static final EnvironmentId ENVIRONMENT = EnvironmentId.of(TestIds.id(901));

  private final Map<Long, DriverExecution> localRuns = new HashMap<>();

  private DriverRegistry lookupDrivers() {
    return new DriverRegistry(lookupDriver("builtin"), lookupDriver("local"));
  }

  private FakeAgentDriver lookupDriver(String id) {
    var driver = Mockito.spy(new FakeAgentDriver(id));
    Mockito.doAnswer(
            call -> {
              var thread = (ThreadState) call.getArgument(1);
              return Optional.ofNullable(localRuns.get(thread.id()));
            })
        .when(driver)
        .liveExecution(ArgumentMatchers.any(), ArgumentMatchers.any());
    return driver;
  }

  private HarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    PostgresqlHarnessStoreFixture.seedEnvironment(TestIds.id(901));
    runtime = new HarnessRuntime(store, lookupDrivers(), () -> null);
  }

  @Test
  void resolvesFrozenIdentityOnlyWhileShellRemoteAndToolExitsAreUnconfirmed() {
    Seed seed = seedRunningShell();

    var active = runtime.findActiveExecution(seed.remoteId()).orElseThrow();
    assertEquals(seed.identity(), active.turn());
    assertEquals(seed.sessionId(), active.sessionId());
    assertEquals(seed.threadId(), active.rootThreadId());
    assertEquals(ENVIRONMENT, active.environmentId());
    assertTrue(runtime.findActiveExecution(nextFixtureId()).isEmpty());

    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var remote = tx.exits().find(seed.remoteId()).orElseThrow();
          tx.exits()
              .confirm(remote, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
              .orElseThrow();
          return null;
        });
    assertTrue(runtime.findActiveExecution(seed.remoteId()).isEmpty());
  }

  @Test
  void productionGatewayUsesActiveTurnCwdInsteadOfExplicitShellWorkdir() throws Exception {
    Seed seed = seedRunningShell();
    HarnessCatalog catalog = gatewayCatalog();
    var shell = catalog.findTool("shell").orElseThrow();
    var binding =
        new ToolBinding(
            shell.definition(),
            EnvironmentSupport.REQUIRED,
            ENVIRONMENT,
            "test-env",
            (ENVIRONMENT) == null ? null : "/workspace");
    String requestedWorkdir = "/different/process-workdir";
    var request =
        new ToolInvocationRequest(
            new ToolCall(
                "gateway-shell-call",
                "shell",
                "{\"command\":\"pwd\",\"workdir\":\"" + requestedWorkdir + "\"}"),
            binding);
    var scope =
        new ToolGateway.ExecutionScope(
            seed.threadId(),
            seed.sessionId(),
            TurnMediaCapabilities.NONE,
            seed.identity(),
            seed.turnStartId(),
            ImageInputTier.P1080);
    var observer = mock(ToolGateway.RemoteExecutionObserver.class);
    when(observer.tryStart(any(Long.class), any(EnvironmentId.class), any(String.class)))
        .thenReturn(true);
    var capturedRequest = new AtomicReference<EnvironmentCapabilityExecutionRequest>();
    var transport = mock(EnvironmentCapabilityTransport.class);
    var handle = mock(EnvironmentCapabilityExecutionHandle.class);
    when(handle.terminalDeliveryGrace()).thenReturn(Duration.ZERO);
    when(transport.invoke(
            any(EnvironmentId.class),
            any(EnvironmentCapabilityExecutionRequest.class),
            any(EnvironmentCapabilityExecutionListener.class)))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest sent = invocation.getArgument(1);
              capturedRequest.set(sent);
              EnvironmentCapabilityExecutionListener listener = invocation.getArgument(2);
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      sent.call().id(), List.of(new TextResultContent("ok")), false, "{}"));
              return handle;
            });
    ToolSettings settings =
        new ToolSettings(Map.of("*", List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    var gateway =
        new HarnessToolGatewayConfiguration()
            .toolExecutionGateway(
                catalog,
                transport,
                new PermissionEvaluator(new BashSurfaceAnalyzer()),
                (ToolSettingsProvider) () -> settings,
                mock(StorageUploadService.class),
                SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
                new ConcurrencyAdmission(1),
                Clock.systemUTC(),
                () -> nextFixtureId(),
                noPlugins(catalog),
                mock(PluginExecutionStorage.class),
                mock(ToolExecutionAuthorization.class));
    ToolGateway.Run run =
        ((ToolGateway.Admitted)
                gateway.admit(
                    new ToolGateway.Execution(
                        seed.invocationId(),
                        scope,
                        request,
                        ToolApproval.notRequired(),
                        observer,
                        null)))
            .run();

    try {
      run.execute(ignored -> {});
    } finally {
      run.close();
    }

    var sent = capturedRequest.get();
    assertNotNull(sent);
    assertEquals("/workspace", sent.execution().cwd());
    assertEquals(
        requestedWorkdir,
        JsonMapper.builder()
            .build()
            .readTree(sent.call().argumentsJson())
            .path("workdir")
            .asString());
  }

  @Test
  void targetRevocationFencesOnlyTheRegisteredEnvExecGeneration() {
    Seed seed = seedRunningShell();
    TargetFixture target = targetFixture();
    var ownerLease =
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              tx.work().request(new WorkTarget(WorkTargetType.TOOL, seed.invocationId()));
              return tx.exits().find(seed.remoteId()).orElseThrow().ownerLeaseToken();
            });
    store.transaction(
        tx ->
            tx.work()
                .claimNext(WorkTargetType.TOOL, ownerLease, Duration.ofMinutes(2), null)
                .orElseThrow());
    var ledger = target.ledger();
    Long operationId =
        created(
            ledger.register(
                new PostgresqlEnvOperationLedger.Registration(
                    UUID.randomUUID(),
                    "a".repeat(64),
                    seed.remoteId(),
                    ENVIRONMENT.value(),
                    seed.controlId(),
                    target.daemon(),
                    null)));
    assertTrue(ledger.visible(operationId).isPresent());
    assertEquals(
        seed.remoteId(), ledger.find(operationId).orElseThrow().key().getSourceExecutionId());

    runtime.stopRevokedTurns(
        List.of(seed.rootThreadId()),
        turn -> false,
        (turn, fact) ->
            EnvironmentId.of(target.route().environment()).equals(fact.environmentId()));

    var remoteExit = store.readSnapshot(tx -> tx.exits().find(operationId).orElseThrow());
    assertEquals(ExecutionExitState.UNCONFIRMED, remoteExit.state());
    assertNotNull(remoteExit.accessRevokedAt());
    assertTrue(ledger.visible(operationId).isEmpty());
    assertTrue(ledger.authorized(operationId).isEmpty());
    assertTrue(runtime.findActiveExecution(seed.remoteId()).isPresent());
    ledger.accept(
        target.route(),
        execReceipt(ledger.find(operationId).orElseThrow().key(), ExecOutcome.State.EXITED));
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.readSnapshot(tx -> tx.exits().find(operationId).orElseThrow().state()));

    // A revoked source handle is also denied even while the underlying shell is still RUNNING.
    runtime.stopRevokedTurns(
        List.of(seed.rootThreadId()),
        turn -> false,
        (turn, fact) -> seed.remoteId().equals(fact.executionId()));
    assertTrue(runtime.findActiveExecution(seed.remoteId()).isEmpty());
    assertNull(
        ledger.register(
            new PostgresqlEnvOperationLedger.Registration(
                UUID.randomUUID(),
                "a".repeat(64),
                seed.remoteId(),
                ENVIRONMENT.value(),
                seed.controlId(),
                target.daemon(),
                null)));
  }

  /** 测试意图：即使事务缓存的时间仍在租期内，已到期的远端执行也不能登记环境操作。 */
  @Test
  void rejectsEnvOperationRegistrationWhenCachedTimePredatesLeaseExpiry() {
    Seed seed = seedRunningShell();
    TargetFixture target = targetFixture();
    WorkTarget workTarget = new WorkTarget(WorkTargetType.TOOL, seed.invocationId());
    var leaseToken =
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              tx.work().request(workTarget);
              return tx.exits().find(seed.remoteId()).orElseThrow().ownerLeaseToken();
            });
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(WorkTargetType.TOOL, leaseToken, Duration.ofSeconds(3), null)
                    .orElseThrow());
    assertEquals(workTarget, claim.target());
    var registration =
        new PostgresqlEnvOperationLedger.Registration(
            UUID.randomUUID(),
            "a".repeat(64),
            seed.remoteId(),
            ENVIRONMENT.value(),
            seed.controlId(),
            target.daemon(),
            null);
    var jdbc = JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource());
    HarnessStore cachingStore =
        new HarnessStore() {
          @Override
          public long nextId() {
            return store.nextId();
          }

          @Override
          public <T> T transaction(Function<Transaction, T> callback) {
            return store.transaction(
                tx -> {
                  assertTrue(tx.now().isBefore(claim.leaseUntil()));
                  jdbc.sql("select 1 from pg_sleep_until(:deadline)")
                      .param("deadline", claim.leaseUntil().atOffset(ZoneOffset.UTC))
                      .query(Integer.class)
                      .single();
                  return callback.apply(tx);
                });
          }

          @Override
          public void afterCommit(Runnable action) {
            store.afterCommit(action);
          }
        };
    var ledger =
        new PostgresqlEnvOperationLedger(
            cachingStore, jdbc, () -> lookupDrivers(), mock(SpaceAccess.class));

    assertNull(ledger.register(registration));
    assertTrue(ledger.findByRequest(seed.remoteId(), registration.key()).isEmpty());
  }

  @Test
  void resolvesChildShellWithItsOwnTurnIdentityAndExecutionRoot() {
    Seed seed = seedRunningShell(true);

    var active = runtime.findActiveExecution(seed.remoteId()).orElseThrow();

    assertEquals(seed.identity(), active.turn());
    assertEquals(seed.rootThreadId(), active.rootThreadId());
  }

  @Test
  void resolvesCrossSessionSubagentShellAndAuthorizesPublicRootPlacement() {
    var baseline = StoreTestSupport.seedThreadBaseline(store);
    Long childAgent = nextFixtureId();
    Long parentAgent = nextFixtureId();
    Long controlId = nextFixtureId();
    var identity =
        new TurnIdentity(
            controlId,
            nextFixtureId(),
            TestIds.id(999),
            new TurnIdentity.AgentRef(childAgent, nextFixtureId(), "builtin"),
            new TurnIdentity.Placement(ENVIRONMENT.value(), nextFixtureId(), "/workspace"),
            List.of(parentAgent),
            0);
    var request =
        new SubagentTaskRequest(
            nextFixtureId(),
            baseline.threadId(),
            "child task",
            "explorer",
            null,
            null,
            "Child",
            null,
            nextFixtureId());
    PostgresqlHarnessStoreFixture.seedAccounts(identity);
    AtomicReference<TurnIdentity> childIdentity = new AtomicReference<>();
    runtime.startSubagentTask(
        new SubagentTaskStart(
            request,
            baseline.rootEntryId(),
            childAgent,
            null,
            10,
            10,
            10,
            (thread, epoch) -> {
              TurnIdentity actual = withEpoch(identity, epoch);
              childIdentity.set(actual);
              return new UserMessageCommandPayload(
                  AgentMessage.user("child task"),
                  actual,
                  new BranchSettings(childAgent, null),
                  null);
            }));
    ThreadState child =
        store.readSnapshot(tx -> tx.threads().find(request.childThreadId()).orElseThrow());
    assertFalse(child.sessionId().equals(baseline.sessionId()));

    Seed seed =
        store.transaction(tx -> registerShellTurn(tx, child, childIdentity.get(), "child-shell"));
    var active = runtime.findActiveExecution(seed.remoteId()).orElseThrow();
    assertEquals(child.sessionId(), active.sessionId());
    assertEquals(baseline.threadId(), active.rootThreadId());
    assertEquals(seed.identity(), active.turn());

    SpaceAccess access = mock(SpaceAccess.class);
    HarnessPlacementQuery placements = mock(HarnessPlacementQuery.class);
    ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
    when(workspaces.find(baseline.threadId()))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    baseline.sessionId(),
                    ENVIRONMENT.value(),
                    WorkspaceMode.EXISTING,
                    "/workspace")));
    when(placements.threadRoots(List.of(baseline.threadId())))
        .thenReturn(
            List.of(
                new HarnessPlacementQuery.ThreadRoot(
                    baseline.threadId(),
                    baseline.threadId(),
                    baseline.sessionId(),
                    ThreadKind.USER)));
    when(access.visiblePlacement(identity.actorId(), baseline.sessionId()))
        .thenReturn(
            Optional.of(new Placement(identity.spaceId(), ENVIRONMENT.value(), "/workspace")));
    @SuppressWarnings("unchecked")
    ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
    var lookup = new HarnessExecutionLookup(runtimes, access, placements, workspaces);

    var authorized = lookup.authorize(active).orElseThrow();
    assertEquals(child.sessionId(), authorized.session());
    assertEquals(baseline.sessionId(), authorized.rootSession());
    assertEquals(
        new TempExecutionTarget(
            identity.actorId(),
            identity.spaceId(),
            baseline.sessionId(),
            baseline.threadId(),
            ENVIRONMENT.value(),
            "/workspace"),
        authorized.tempTarget());
  }

  @Test
  void rejectsCrossSessionShellBorrowingWrongRootOrNonUserRoot() {
    var ownerRoot = StoreTestSupport.seedThreadBaseline(store);
    var otherRoot = StoreTestSupport.seedThreadBaseline(store);
    Long borrowedSession = nextFixtureId();
    Long borrowedThread = nextFixtureId();
    Long borrowedRootEntry = nextFixtureId();
    Long wrongParentThread = nextFixtureId();
    Long wrongParentSession = nextFixtureId();
    Long wrongParentEntry = nextFixtureId();

    var borrowedIdentity = shellIdentity(List.of(nextFixtureId()));
    PostgresqlHarnessStoreFixture.seedAccounts(borrowedIdentity);
    var wrongRoot =
        store.transaction(
            tx -> {
              tx.sessions().insert(StoreTestSupport.session(borrowedSession));
              tx.entries().insert(StoreTestSupport.rootEntry(borrowedRootEntry, borrowedSession));
              var thread =
                  subagentState(
                      borrowedThread,
                      borrowedSession,
                      ownerRoot.threadId(),
                      otherRoot.threadId(),
                      borrowedRootEntry);
              tx.threads().insert(thread);
              return registerShellTurn(tx, thread, borrowedIdentity, "borrowed-root");
            });
    assertTrue(runtime.findActiveExecution(wrongRoot.remoteId()).isEmpty());

    var realChildReceipt =
        runtime.startSubagentTask(
            new SubagentTaskStart(
                new SubagentTaskRequest(
                    nextFixtureId(),
                    ownerRoot.threadId(),
                    "child",
                    "explorer",
                    null,
                    null,
                    "Child",
                    null,
                    nextFixtureId()),
                ownerRoot.rootEntryId(),
                nextFixtureId(),
                null,
                10,
                10,
                10,
                (thread, epoch) -> new UserMessageCommandPayload(AgentMessage.user("child"))));
    ThreadState nonUserRoot =
        store.readSnapshot(tx -> tx.threads().find(realChildReceipt.threadId()).orElseThrow());

    var nonUserIdentity = shellIdentity(List.of(nextFixtureId()));
    PostgresqlHarnessStoreFixture.seedAccounts(nonUserIdentity);
    var nonUserRootSeed =
        store.transaction(
            tx -> {
              tx.sessions().insert(StoreTestSupport.session(wrongParentSession));
              tx.entries().insert(StoreTestSupport.rootEntry(wrongParentEntry, wrongParentSession));
              var thread =
                  subagentState(
                      wrongParentThread,
                      wrongParentSession,
                      nonUserRoot.id(),
                      nonUserRoot.id(),
                      wrongParentEntry);
              tx.threads().insert(thread);
              return registerShellTurn(tx, thread, nonUserIdentity, "non-user-root");
            });
    assertTrue(runtime.findActiveExecution(nonUserRootSeed.remoteId()).isEmpty());

    Long sessionId = nextFixtureId();
    Long threadId = nextFixtureId();
    Long rootEntryId = nextFixtureId();
    var ownerMismatchIdentity = shellIdentity(List.of(nextFixtureId()));
    PostgresqlHarnessStoreFixture.seedAccounts(ownerMismatchIdentity);
    Seed ownerMismatch =
        store.transaction(
            tx -> {
              tx.sessions().insert(StoreTestSupport.session(sessionId));
              tx.entries().insert(StoreTestSupport.rootEntry(rootEntryId, sessionId));
              var thread =
                  subagentState(
                      threadId, sessionId, ownerRoot.threadId(), ownerRoot.threadId(), rootEntryId);
              tx.threads().insert(thread);
              return registerShellTurn(tx, thread, ownerMismatchIdentity, "owner-mismatch");
            });
    assertTrue(runtime.findActiveExecution(ownerMismatch.remoteId()).isPresent());
    JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource())
        .sql(
            "update harness_entry set payload = jsonb_set(payload, '{ownerThreadId}', to_jsonb(cast(? as text))) where id = ?")
        .param(nextFixtureId().toString())
        .param(ownerMismatch.turnStartId())
        .update();
    assertThrows(
        IllegalStateException.class, () -> runtime.findActiveExecution(ownerMismatch.remoteId()));
  }

  private static TurnIdentity withEpoch(TurnIdentity identity, long epoch) {
    return new TurnIdentity(
        identity.controlId(),
        identity.actorId(),
        identity.spaceId(),
        identity.agent(),
        identity.placement(),
        identity.delegationPath(),
        epoch);
  }

  private static TurnIdentity shellIdentity(List<Long> path) {
    return new TurnIdentity(
        nextFixtureId(),
        nextFixtureId(),
        TestIds.id(999),
        new TurnIdentity.AgentRef(nextFixtureId(), nextFixtureId(), "builtin"),
        new TurnIdentity.Placement(ENVIRONMENT.value(), nextFixtureId(), "/workspace"),
        path,
        0);
  }

  private static ThreadState subagentState(
      Long id, Long sessionId, Long parentId, Long rootId, Long headEntryId) {
    var now = StoreTestSupport.T1;
    return new ThreadState(
        id,
        sessionId,
        parentId,
        headEntryId,
        null,
        "subagent",
        rootId,
        null,
        ThreadKind.SUBAGENT,
        null,
        ThreadExecutionControl.RUNNABLE,
        0,
        1,
        0,
        now,
        now);
  }

  private static Seed registerShellTurn(
      HarnessStore.Transaction tx, ThreadState thread, TurnIdentity identity, String toolCallId) {
    Long sessionId = thread.sessionId();
    Long threadId = thread.id();
    Long turnStartId = nextFixtureId();
    Long userEntryId = nextFixtureId();
    Long assistantId = nextFixtureId();
    Long invocationId = nextFixtureId();
    Long parentExecutionId = nextFixtureId();
    Long remoteId = nextFixtureId();
    UUID ownerLease = UUID.randomUUID();
    var now = StoreTestSupport.T1;
    var turnStart =
        new TurnStartPayload(
            TurnStartReason.INPUT,
            new BranchSettings(identity.agent().agentId(), StoreTestSupport.executionSelection()),
            threadId,
            identity);
    tx.entries().insert(new Entry(turnStartId, sessionId, thread.headEntryId(), turnStart, now));
    tx.entries()
        .insert(
            new Entry(
                userEntryId, sessionId, turnStartId, StoreTestSupport.userMessagePayload(), now));
    tx.entries()
        .insert(
            new Entry(
                assistantId,
                sessionId,
                userEntryId,
                StoreTestSupport.assistantPayloadForTool("shell", toolCallId),
                now));
    ThreadState locked = tx.threads().lock(threadId).orElseThrow();
    tx.threads().update(locked.advanceHead(assistantId, now));

    var call = new ToolCall(toolCallId, "shell", "{}");
    var binding =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "shell",
                    "shell",
                    "shell",
                    new InputSchema("arguments", Map.of(), Set.of(), false),
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(30)),
                ToolVisibility.SELECTABLE),
            EnvironmentSupport.REQUIRED,
            ENVIRONMENT,
            "test-env",
            "/workspace");
    ToolInvocation ready =
        new ToolInvocation(
            invocationId,
            threadId,
            turnStartId,
            assistantId,
            0,
            call,
            binding,
            ToolInvocationStatus.READY,
            0,
            null,
            null,
            null,
            now,
            now,
            null);
    tx.tools().insert(List.of(ready));
    ToolInvocation approved =
        tx.tools().lock(invocationId).orElseThrow().markApprovalNotRequired(now);
    tx.tools().update(List.of(approved));
    tx.tools().update(List.of(approved.markRunning(now)));
    ExecutionExitLedger.register(
        tx,
        parentExecutionId,
        threadId,
        invocationId,
        1,
        ownerLease,
        ExecutionExitKind.TOOL,
        null,
        null,
        turnStartId);
    ExecutionExitLedger.register(
        tx,
        remoteId,
        threadId,
        invocationId,
        1,
        ownerLease,
        ExecutionExitKind.REMOTE,
        parentExecutionId,
        ENVIRONMENT);
    return new Seed(
        identity.actorId(),
        identity.controlId(),
        sessionId,
        threadId,
        thread.rootThreadId(),
        invocationId,
        parentExecutionId,
        remoteId,
        identity,
        turnStartId,
        assistantId);
  }

  @Test
  void rejectsAbandonedRemoteExecutionAndStoppedRoot() {
    Seed abandoned = seedRunningShell();
    store.transaction(
        tx -> {
          tx.threads().lock(abandoned.threadId()).orElseThrow();
          var remote = tx.exits().find(abandoned.remoteId()).orElseThrow();
          tx.exits().abandon(remote, tx.now()).orElseThrow();
          return null;
        });
    assertTrue(runtime.findActiveExecution(abandoned.remoteId()).isEmpty());

    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    PostgresqlHarnessStoreFixture.seedEnvironment(TestIds.id(901));
    runtime = new HarnessRuntime(store, lookupDrivers(), () -> null);
    Seed stopped = seedRunningShell();
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(stopped.threadId()).orElseThrow();
          tx.threads()
              .update(
                  StoreTestSupport.withReservedSequences(
                      thread, 1, ThreadExecutionControl.STOPPED, tx.now()));
          return null;
        });
    assertTrue(runtime.findActiveExecution(stopped.remoteId()).isEmpty());
  }

  @Test
  void localRunKeepsHostAuthorityAcrossStepsAndWaitingUntilStopped() {
    var local = seedLocalTurn();
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(local.threadId()).orElseThrow();
          var first = tx.entries().find(local.startId()).orElseThrow();
          var input = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      input,
                      thread.sessionId(),
                      thread.headEntryId(),
                      StoreTestSupport.userMessagePayload(),
                      tx.now()));
          var assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      thread.sessionId(),
                      input,
                      StoreTestSupport.assistantPayload(),
                      tx.now()));
          var end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      thread.sessionId(),
                      assistant,
                      new TurnEndPayload(local.startId(), TurnEndOutcome.COMPLETED, false, null),
                      tx.now()));
          var second = tx.nextId();
          tx.entries()
              .insert(new Entry(second, thread.sessionId(), end, first.payload(), tx.now()));
          tx.threads().update(thread.advanceHead(second, tx.now()));
          return null;
        });
    assertEquals(local.identity(), runtime.findActiveExecution(local.id()).orElseThrow().turn());
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(local.threadId()).orElseThrow();
          var input = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      input,
                      thread.sessionId(),
                      thread.headEntryId(),
                      StoreTestSupport.userMessagePayload(),
                      tx.now()));
          var assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      thread.sessionId(),
                      input,
                      StoreTestSupport.assistantPayload(),
                      tx.now()));
          var end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      thread.sessionId(),
                      assistant,
                      new TurnEndPayload(
                          thread.headEntryId(), TurnEndOutcome.COMPLETED, false, null),
                      tx.now()));
          tx.threads().update(thread.advanceHead(end, tx.now()));
          return null;
        });
    localRuns.put(
        local.threadId(), new DriverExecution(local.id(), local.startId(), true, List.of()));
    assertEquals(local.identity(), runtime.findActiveExecution(local.id()).orElseThrow().turn());
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(local.threadId()).orElseThrow();
          tx.threads()
              .update(
                  StoreTestSupport.withReservedSequences(
                      thread, 1, ThreadExecutionControl.STOPPED, tx.now()));
          return null;
        });
    assertTrue(runtime.findActiveExecution(local.id()).isEmpty());
  }

  @Test
  void localTurnWithoutWorkerLeaseCanRegisterChildrenAndSettleReceiptsAfterClosing() {
    var local = seedLocalTurn();
    Long source = ENVIRONMENT.value();
    TargetFixture target = targetFixture();
    var ledger = target.ledger();
    var startedRegistration =
        new PostgresqlEnvOperationLedger.Registration(
            UUID.randomUUID(),
            "a".repeat(64),
            local.id(),
            source,
            local.identity().controlId(),
            target.daemon(),
            null);
    var notStartedRegistration =
        new PostgresqlEnvOperationLedger.Registration(
            UUID.randomUUID(),
            "b".repeat(64),
            local.id(),
            source,
            local.identity().controlId(),
            target.daemon(),
            null);
    assertEquals(local.identity(), runtime.findActiveExecution(local.id()).orElseThrow().turn());
    Long started = created(ledger.register(startedRegistration));
    Long notStarted = created(ledger.register(notStartedRegistration));
    assertFalse(ledger.register(startedRegistration).created());
    assertTrue(
        runtime.findActiveExecution(started).isEmpty(), "a remote child is not a command source");
    var registered = ledger.find(started).orElseThrow();
    assertEquals(source, registered.sourceEnvironment());
    assertEquals(local.id(), registered.key().getSourceExecutionId());
    assertEquals(local.identity().controlId(), registered.key().getControlId());
    var operation = store.readSnapshot(tx -> tx.exits().find(started).orElseThrow());
    assertEquals(local.id(), operation.parentExecutionId());
    assertEquals(local.startId(), operation.turnStartEntryId());

    // Logical completion invalidates old command sources but is not physical exit evidence.
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(local.threadId()).orElseThrow();
          Long assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      thread.sessionId(),
                      thread.headEntryId(),
                      StoreTestSupport.assistantPayload(),
                      tx.now()));
          Long end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      thread.sessionId(),
                      assistant,
                      new TurnEndPayload(local.startId(), TurnEndOutcome.COMPLETED, false, null),
                      tx.now()));
          tx.threads().update(thread.advanceHead(end, tx.now()));
          return null;
        });
    localRuns.remove(local.threadId());
    assertTrue(runtime.findActiveExecution(local.id()).isEmpty());
    assertNull(
        ledger.register(
            new PostgresqlEnvOperationLedger.Registration(
                UUID.randomUUID(),
                "a".repeat(64),
                local.id(),
                source,
                local.identity().controlId(),
                target.daemon(),
                null)));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(local.id()).orElseThrow().state()));
    var wake = new WorkTarget(WorkTargetType.THREAD, local.threadId());
    store.transaction(
        tx -> {
          tx.threads().lock(local.threadId()).orElseThrow();
          var parent = tx.exits().find(local.id()).orElseThrow();
          tx.exits()
              .confirm(parent, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
              .orElseThrow();
          tx.work().request(wake);
          return null;
        });
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofMinutes(1), null)
                    .orElseThrow());
    // The scope has exited, but a waking processor must not resolve a new turn yet.
    var processor =
        new ThreadProcessor(
            store,
            lookupDrivers(),
            new ThreadProcessorConfig(() -> Duration.ofSeconds(1), () -> null));
    processor.process(claim);
    assertTrue(store.readSnapshot(tx -> tx.work().find(wake)).isEmpty());

    EnvOperationKey wrongSource =
        ledger.find(started).orElseThrow().key().toBuilder()
            .setSourceExecutionId(nextFixtureId())
            .build();
    ledger.accept(target.route(), execReceipt(wrongSource, ExecOutcome.State.EXITED));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(started).orElseThrow().state()));
    assertTrue(store.readSnapshot(tx -> tx.work().find(wake)).isEmpty());
    EnvOperationKey wrongTurn =
        ledger.find(started).orElseThrow().key().toBuilder().setControlId(nextFixtureId()).build();
    ledger.accept(target.route(), execReceipt(wrongTurn, ExecOutcome.State.EXITED));
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(started).orElseThrow().state()));
    assertTrue(store.readSnapshot(tx -> tx.work().find(wake)).isEmpty());

    var exit = execReceipt(ledger.find(started).orElseThrow().key(), ExecOutcome.State.EXITED);
    var route = target.route();
    // Even an exact operation key is unusable outside the current route of its original instance.
    ledger.accept(
        new PostgresqlEnvOperationLedger.Route(
            route.environment(), route.instance(), UUID.randomUUID()),
        exit);
    ledger.accept(
        new PostgresqlEnvOperationLedger.Route(
            route.environment(), UUID.randomUUID(), route.generation()),
        exit);
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.readSnapshot(tx -> tx.exits().find(started).orElseThrow().state()));
    ledger.accept(route, exit);
    assertTrue(store.readSnapshot(tx -> tx.work().find(wake)).isEmpty());
    ledger.accept(
        target.route(),
        execReceipt(ledger.find(notStarted).orElseThrow().key(), ExecOutcome.State.NOT_STARTED));
    assertTrue(store.readSnapshot(tx -> tx.work().find(wake)).isPresent());
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.readSnapshot(tx -> tx.exits().find(started).orElseThrow().state()));
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.readSnapshot(tx -> tx.exits().find(notStarted).orElseThrow().state()));
  }

  @Test
  void revokingLocalSourceAndChildDisablesOperationsButStillAllowsExitEvidence() {
    var local = seedLocalTurn();
    TargetFixture target = targetFixture();
    var ledger = target.ledger();
    Long operation =
        created(
            ledger.register(
                new PostgresqlEnvOperationLedger.Registration(
                    UUID.randomUUID(),
                    "a".repeat(64),
                    local.id(),
                    ENVIRONMENT.value(),
                    local.identity().controlId(),
                    target.daemon(),
                    null)));
    runtime.stopRevokedTurns(List.of(local.threadId()), turn -> false, (turn, fact) -> true);
    assertTrue(runtime.findActiveExecution(local.id()).isEmpty());
    assertNull(
        ledger.register(
            new PostgresqlEnvOperationLedger.Registration(
                UUID.randomUUID(),
                "a".repeat(64),
                local.id(),
                ENVIRONMENT.value(),
                local.identity().controlId(),
                target.daemon(),
                null)));
    assertTrue(ledger.visible(operation).isEmpty());
    var child = store.readSnapshot(tx -> tx.exits().find(operation).orElseThrow());
    assertNotNull(child.accessRevokedAt());
    assertEquals(ExecutionExitState.UNCONFIRMED, child.state());
    ledger.accept(
        target.route(),
        execReceipt(ledger.find(operation).orElseThrow().key(), ExecOutcome.State.EXITED));
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.readSnapshot(tx -> tx.exits().find(operation).orElseThrow().state()));
  }

  // Reconciliation sends every due operation, settling only expired starts or ended sources.
  @Test
  void receiptQuerySeparatesObservationFromSettlement() {
    var live = seedLocalTurn();
    var ended = seedLocalTurn();
    var target = targetFixture();
    var liveExec = registerForProbe(target, live, null, Duration.ZERO);
    var expiredExec = registerForProbe(target, live, null, Duration.ofMinutes(1));
    var liveCopy = registerForProbe(target, live, ENVIRONMENT.value(), Duration.ofMinutes(1));
    var expiredCopy = registerForProbe(target, live, ENVIRONMENT.value(), Duration.ofMinutes(31));
    var endedExec = registerForProbe(target, ended, null, Duration.ZERO);
    var endedCopy = registerForProbe(target, ended, ENVIRONMENT.value(), Duration.ZERO);
    store.transaction(
        tx -> {
          tx.threads().lock(ended.threadId()).orElseThrow();
          var source = tx.exits().find(ended.id()).orElseThrow();
          tx.exits()
              .confirm(source, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
              .orElseThrow();
          return null;
        });

    var route = target.route();
    var environment = EnvironmentId.of(route.environment());
    var daemons = mock(EnvironmentDaemonServer.class);
    var response = new CompletableFuture<EnvOperationReceiptResult>();
    when(daemons.queryEnvOperationReceipts(
            eq(environment), eq(route.instance()), eq(route.generation()), any()))
        .thenReturn(Optional.of(response));
    var queries =
        new EnvOperationExitQueries(target.node(), target.ledger(), daemons, Runnable::run);
    assertTrue(queries.includes(liveExec));
    queries.reconcile(null);
    queries.reconcile(null);

    var capture = ArgumentCaptor.forClass(EnvOperationReceiptQuery.class);
    verify(daemons)
        .queryEnvOperationReceipts(
            eq(environment), eq(route.instance()), eq(route.generation()), capture.capture());
    var query = capture.getValue();
    assertEquals(6, query.getOperationsCount());
    assertEquals(
        Set.of(liveExec, liveCopy, expiredExec, expiredCopy, endedExec, endedCopy),
        query.getOperationsList().stream()
            .map(EnvOperationKey::getOperationId)
            .collect(Collectors.toSet()));
    assertEquals(4, query.getSettleOperationIdsCount());
    assertEquals(
        Set.of(expiredExec, expiredCopy, endedExec, endedCopy),
        Set.copyOf(query.getSettleOperationIdsList()));
    var result = EnvOperationReceiptResult.newBuilder().setRequestId(query.getRequestId());
    for (var key : query.getOperationsList()) {
      boolean settle = query.getSettleOperationIdsList().contains(key.getOperationId());
      if (key.getKind() == EnvOperationKey.Kind.EXEC) {
        result.addReceipts(
            execReceipt(key, settle ? ExecOutcome.State.NOT_STARTED : ExecOutcome.State.UNKNOWN));
      } else {
        result.addReceipts(
            EnvOperationReceipt.newBuilder()
                .setOperation(key)
                .setCopy(
                    settle
                        ? EnvOperationReceipt.CopyOutcome.NOT_STARTED
                        : EnvOperationReceipt.CopyOutcome.UNKNOWN));
      }
    }
    response.complete(result.build());
    assertEquals("NOT_STARTED", target.ledger().find(endedExec).orElseThrow().outcome());
    var jdbc = JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource());
    assertEquals(
        1,
        jdbc.sql("select probe_attempt from harness_env_operation_exit where execution_id=:id")
            .param("id", liveExec)
            .query(Integer.class)
            .single());
  }

  // An unavailable or failed receipt exchange defers the probe and releases the route for retry.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void unavailableReceiptExchangeDefersAndReleasesRoute(boolean dispatched) {
    var source = seedLocalTurn();
    var target = targetFixture();
    var id = registerForProbe(target, source, null, Duration.ZERO);
    var route = target.route();
    var environment = EnvironmentId.of(route.environment());
    var daemons = mock(EnvironmentDaemonServer.class);
    var response =
        CompletableFuture.<EnvOperationReceiptResult>failedFuture(
            new IllegalStateException("receipt exchange failed"));
    when(daemons.queryEnvOperationReceipts(
            eq(environment), eq(route.instance()), eq(route.generation()), any()))
        .thenReturn(dispatched ? Optional.of(response) : Optional.empty());
    var queries =
        new EnvOperationExitQueries(target.node(), target.ledger(), daemons, Runnable::run);
    queries.reconcile(environment);
    queries.reconcile(environment);
    assertEquals(
        2,
        JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource())
            .sql("select probe_attempt from harness_env_operation_exit where execution_id=:id")
            .param("id", id)
            .query(Integer.class)
            .single());
  }

  // A shell can run for 24 hours, so an EXEC registered 20 minutes ago is still probed and settled.
  @Test
  void execRegisteredTwentyMinutesAgoIsStillQueriedAndSettledByExitReceipt() {
    var source = seedLocalTurn();
    var target = targetFixture();
    var id = registerForProbe(target, source, null, Duration.ofMinutes(20));

    var query = target.ledger().dueQuery(target.route(), true);
    var key = target.ledger().find(id).orElseThrow().key();
    assertTrue(query.getOperationsList().contains(key));

    target
        .ledger()
        .accept(
            target.route(),
            EnvOperationReceipt.newBuilder()
                .setOperation(key)
                .setExec(ExecOutcome.newBuilder().setState(ExecOutcome.State.EXITED).setExitCode(7))
                .build());

    var operation = target.ledger().find(id).orElseThrow();
    assertEquals("EXITED", operation.outcome());
    assertEquals(7L, operation.exitCode());
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.readSnapshot(tx -> tx.exits().find(id).orElseThrow().state()));
  }

  // An absent start can be settled while its receipt is still eligible for probing.
  @Test
  void startDeadlinesPrecedeProbeWindows() {
    assertTrue(
        PostgresqlEnvOperationLedger.EXEC_START_DEADLINE.compareTo(
                PostgresqlEnvOperationLedger.EXEC_PROBE_WINDOW)
            < 0);
    assertTrue(
        PostgresqlEnvOperationLedger.COPY_START_DEADLINE.compareTo(
                PostgresqlEnvOperationLedger.COPY_PROBE_WINDOW)
            < 0);
  }

  private static Long created(PostgresqlEnvOperationLedger.Admission admission) {
    assertTrue(admission.created());
    return admission.operation().key().getOperationId();
  }

  @Test
  void concurrentRegistrationAdmitsOneGrantAndPreservesOriginalFingerprint() throws Exception {
    var source = seedLocalTurn();
    var target = targetFixture();
    var ledger = target.ledger();
    UUID key = TestIds.key(1001);
    var intent =
        new PostgresqlEnvOperationLedger.Registration(
            key,
            "a".repeat(64),
            source.id(),
            ENVIRONMENT.value(),
            source.identity().controlId(),
            target.daemon(),
            null);
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return ledger.register(intent);
              });
      var second =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return ledger.register(intent);
              });
      var a = first.get(15, TimeUnit.SECONDS);
      var b = second.get(15, TimeUnit.SECONDS);
      assertTrue(a.created() ^ b.created());
      assertEquals(a.operation(), b.operation());
      assertEquals(a.operation(), ledger.findByRequest(source.id(), key).orElseThrow());
      var conflict =
          ledger.register(
              new PostgresqlEnvOperationLedger.Registration(
                  key,
                  "b".repeat(64),
                  source.id(),
                  ENVIRONMENT.value(),
                  source.identity().controlId(),
                  target.daemon(),
                  null));
      assertFalse(conflict.created());
      assertEquals(a.operation(), conflict.operation());
      assertEquals(intent.requestHash(), conflict.operation().requestHash());
      assertEquals(
          1,
          JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource())
              .sql("select count(*) from harness_execution_exit where parent_execution_id = ?")
              .param(source.id())
              .query(Integer.class)
              .single());
    }
  }

  private Long registerForProbe(
      TargetFixture target, LocalSeed source, Long copyFrom, Duration age) {
    Long id =
        created(
            target
                .ledger()
                .register(
                    new PostgresqlEnvOperationLedger.Registration(
                        UUID.randomUUID(),
                        "a".repeat(64),
                        source.id(),
                        ENVIRONMENT.value(),
                        source.identity().controlId(),
                        target.daemon(),
                        copyFrom)));
    if (!age.isZero()) {
      var jdbc = JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource());
      jdbc.sql(
              """
              update harness_execution_exit
                set created_at=statement_timestamp() - :age * interval '1 second'
                where execution_id=:id
              """)
          .param("age", age.toSeconds())
          .param("id", id)
          .update();
      // Shift the probe deadline too so the row reflects registration that long ago.
      jdbc.sql(
              """
              update harness_env_operation_exit
                set probe_until=probe_until - :age * interval '1 second'
                where execution_id=:id
              """)
          .param("age", age.toSeconds())
          .param("id", id)
          .update();
    }
    return id;
  }

  private TargetFixture targetFixture() {
    JdbcClient jdbc = JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource());
    Long owner = nextFixtureId();
    Long environment = nextFixtureId();
    UUID instance = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    UUID node = UUID.randomUUID();
    jdbc.sql(
            "insert into studio_user (id, username, password_hash, role) "
                + "values (:id, :name, 'test', 'USER')")
        .param("id", owner)
        .param("name", owner.toString())
        .update();
    jdbc.sql(
            "insert into environment (id, owner_user_id, name, config) "
                + "values (:id, :owner, 'receipt-target', '{}'::jsonb)")
        .param("id", environment)
        .param("owner", owner)
        .update();
    jdbc.sql(
            """
        insert into environment_connection (
            environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
            daemon_public_key, status, ready_metadata, last_seen_at, lease_until)
        values (:environment, :node, :lease, :instance, :generation,
            decode(repeat('00', 32), 'hex'), 'READY', '{}'::jsonb,
            statement_timestamp(), statement_timestamp() + interval '1 hour')
        """)
        .param("environment", environment)
        .param("node", node)
        .param("lease", UUID.randomUUID())
        .param("instance", instance)
        .param("generation", generation)
        .update();
    var route = new PostgresqlEnvOperationLedger.Route(environment, instance, generation);
    var daemon =
        new Daemon(environment, instance, generation, RelayTypes.encodePublicKey(new byte[32]));
    return new TargetFixture(
        new PostgresqlEnvOperationLedger(
            store, jdbc, () -> lookupDrivers(), mock(SpaceAccess.class)),
        route,
        daemon,
        node);
  }

  private static EnvOperationReceipt execReceipt(EnvOperationKey key, ExecOutcome.State state) {
    return EnvOperationReceipt.newBuilder()
        .setOperation(key)
        .setExec(ExecOutcome.newBuilder().setState(state))
        .build();
  }

  private record TargetFixture(
      PostgresqlEnvOperationLedger ledger,
      PostgresqlEnvOperationLedger.Route route,
      Daemon daemon,
      UUID node) {}

  private LocalSeed seedLocalTurn() {
    Long actorId = nextFixtureId();
    Long agentOwnerId = nextFixtureId();
    Long environmentOwnerId = nextFixtureId();
    PostgresqlHarnessStoreFixture.seedAccounts(actorId, agentOwnerId, environmentOwnerId);
    return store.transaction(
        tx -> {
          Long session = tx.nextId();
          Long thread = tx.nextId();
          Long root = tx.nextId();
          Long start = tx.nextId();
          Long turn = tx.nextId();
          var now = tx.now();
          Long agent = tx.nextId();
          var settings = new BranchSettings(agent, StoreTestSupport.executionSelection());
          var identity =
              new TurnIdentity(
                  tx.nextId(),
                  actorId,
                  TestIds.id(999),
                  new TurnIdentity.AgentRef(agent, agentOwnerId, "local"),
                  new TurnIdentity.Placement(ENVIRONMENT.value(), environmentOwnerId, "/workspace"),
                  List.of(),
                  0);
          tx.sessions().insert(StoreTestSupport.session(session));
          tx.entries().insert(StoreTestSupport.rootEntry(root, session));
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      session,
                      root,
                      new TurnStartPayload(TurnStartReason.INPUT, settings, thread, identity),
                      now));
          Long input = tx.nextId();
          tx.entries()
              .insert(new Entry(input, session, start, StoreTestSupport.userMessagePayload(), now));
          tx.threads().insert(StoreTestSupport.threadState(thread, session, input, 1, 0, now, now));
          ExecutionExitLedger.register(
              tx,
              turn,
              thread,
              turn,
              1,
              tx.nextId(),
              ExecutionExitKind.LOCAL_EXECUTION,
              null,
              ENVIRONMENT,
              start);
          localRuns.put(thread, new DriverExecution(turn, start, false, List.of()));
          return new LocalSeed(turn, thread, start, identity);
        });
  }

  private record LocalSeed(Long id, Long threadId, Long startId, TurnIdentity identity) {}

  private static HarnessCatalog gatewayCatalog() {
    Tool task = mock(Tool.class, CALLS_REAL_METHODS);
    when(task.descriptor())
        .thenReturn(
            new ToolDescriptor(
                "task",
                "task",
                "task",
                new InputSchema("arguments", Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ofMinutes(1)));
    return BuiltinToolCatalog.create(
        mock(ResourceReadGateway.class),
        task,
        () -> {
          throw new UnsupportedOperationException("job execution not used in this fixture");
        });
  }

  private Seed seedRunningShell() {
    return seedRunningShell(false);
  }

  private Seed seedRunningShell(boolean child) {
    Long actor = nextFixtureId();
    Long agent = nextFixtureId();
    Long agentOwner = nextFixtureId();
    Long controlId = nextFixtureId();
    Long environment = ENVIRONMENT.value();
    Long sessionId = nextFixtureId();
    Long threadId = child ? TestIds.id(2) : nextFixtureId();
    Long rootThreadId = child ? TestIds.id(1) : threadId;
    Long rootId = nextFixtureId();
    Long userEntryId = nextFixtureId();
    Long turnStartId = nextFixtureId();
    Long assistantId = nextFixtureId();
    Long invocationId = nextFixtureId();
    Long parentExecutionId = nextFixtureId();
    Long remoteId = nextFixtureId();
    UUID ownerLease = UUID.randomUUID();
    String toolCallId = "shell-call";
    var settings = new BranchSettings(agent, StoreTestSupport.executionSelection());
    var identity =
        new TurnIdentity(
            controlId,
            actor,
            TestIds.id(999),
            new TurnIdentity.AgentRef(agent, agentOwner, "builtin"),
            new TurnIdentity.Placement(environment, TestIds.id(998), "/workspace"),
            List.of(),
            0);
    PostgresqlHarnessStoreFixture.seedAccounts(identity);
    var turnStart = new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, identity);
    var now = StoreTestSupport.T1;
    var call = new ToolCall(toolCallId, "shell", "{}");
    var binding =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "shell",
                    "shell",
                    "shell",
                    new InputSchema("arguments", Map.of(), Set.of(), false),
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(30)),
                ToolVisibility.SELECTABLE),
            EnvironmentSupport.REQUIRED,
            ENVIRONMENT,
            "test-env",
            (ENVIRONMENT) == null ? null : "/workspace");
    return store.transaction(
        tx -> {
          tx.sessions().insert(StoreTestSupport.session(sessionId));
          tx.entries().insert(StoreTestSupport.rootEntry(rootId, sessionId));
          tx.entries().insert(new Entry(turnStartId, sessionId, rootId, turnStart, now));
          tx.entries()
              .insert(
                  new Entry(
                      userEntryId,
                      sessionId,
                      turnStartId,
                      StoreTestSupport.userMessagePayload(),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      assistantId,
                      sessionId,
                      userEntryId,
                      StoreTestSupport.assistantPayloadForTool("shell", toolCallId),
                      now));
          if (child) {
            tx.threads()
                .insert(
                    StoreTestSupport.threadState(
                        rootThreadId, sessionId, rootId, 1, 0, StoreTestSupport.T0, now));
            tx.threads()
                .insert(
                    new ThreadState(
                        threadId,
                        sessionId,
                        rootThreadId,
                        assistantId,
                        null,
                        "child",
                        rootThreadId,
                        null,
                        ThreadKind.SUBAGENT,
                        null,
                        ThreadExecutionControl.RUNNABLE,
                        0,
                        1,
                        0,
                        StoreTestSupport.T0,
                        now));
          } else {
            tx.threads()
                .insert(
                    StoreTestSupport.threadState(
                        threadId, sessionId, assistantId, 1, 0, StoreTestSupport.T0, now));
          }
          tx.threads().lock(threadId).orElseThrow();
          ToolInvocation ready =
              new ToolInvocation(
                  invocationId,
                  threadId,
                  turnStartId,
                  assistantId,
                  0,
                  call,
                  binding,
                  ToolInvocationStatus.READY,
                  0,
                  null,
                  null,
                  null,
                  now,
                  now,
                  null);
          tx.tools().insert(List.of(ready));
          ToolInvocation locked = tx.tools().lock(invocationId).orElseThrow();
          ToolInvocation approved = locked.markApprovalNotRequired(now);
          tx.tools().update(List.of(approved));
          tx.tools().update(List.of(approved.markRunning(now)));
          ExecutionExitLedger.register(
              tx,
              parentExecutionId,
              threadId,
              invocationId,
              1,
              ownerLease,
              ExecutionExitKind.TOOL,
              null,
              null,
              turnStartId);
          ExecutionExitLedger.register(
              tx,
              remoteId,
              threadId,
              invocationId,
              1,
              ownerLease,
              ExecutionExitKind.REMOTE,
              parentExecutionId,
              ENVIRONMENT);
          return new Seed(
              actor,
              controlId,
              sessionId,
              threadId,
              rootThreadId,
              invocationId,
              parentExecutionId,
              remoteId,
              identity,
              turnStartId,
              assistantId);
        });
  }

  private record Seed(
      Long actorId,
      Long controlId,
      Long sessionId,
      Long threadId,
      Long rootThreadId,
      Long invocationId,
      Long parentExecutionId,
      Long remoteId,
      TurnIdentity identity,
      Long turnStartId,
      Long assistantEntryId) {}
}
