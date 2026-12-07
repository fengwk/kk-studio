package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnCapabilities;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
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
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;
import fun.fengwk.kkstudio.platform.catalog.tool.TestRuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.harness.tool.BuiltinFileToolsTestSupport;
import fun.fengwk.kkstudio.platform.harness.tool.gateway.HarnessToolGatewayConfiguration;
import fun.fengwk.kkstudio.platform.harness.tool.permission.BashSurfaceAnalyzer;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionEvaluator;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionRule;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettings;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettingsProvider;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** PostgreSQL coverage for live host command sources and their independent remote receipts. */
class PostgresqlHarnessExecutionLookupTest {
  private static final EnvironmentId ENVIRONMENT =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");

  private HarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    runtime = new HarnessRuntime(store, new DriverRegistry(), () -> null);
  }

  @Test
  void resolvesFrozenIdentityOnlyWhileShellRemoteAndToolExitsAreUnconfirmed() {
    Seed seed = seedRunningShell();

    var active = runtime.findActiveExecution(seed.remoteId()).orElseThrow();
    assertEquals(seed.identity(), active.turn());
    assertEquals(seed.sessionId(), active.sessionId());
    assertEquals(seed.threadId(), active.rootThreadId());
    assertEquals(ENVIRONMENT, active.environmentId());
    assertTrue(runtime.findActiveExecution(UUID.randomUUID()).isEmpty());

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
            new ContributorBinding(shell.id().contributorId().value(), shell.id().localName()),
            EnvironmentSupport.REQUIRED,
            ENVIRONMENT,
            "test-env");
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
            seed.rootThreadId(),
            seed.sessionId(),
            seed.assistantEntryId(),
            TurnMediaCapabilities.NONE,
            seed.turnId(),
            seed.turnStartId(),
            ImageInputTier.P1080);
    var observer = mock(ToolGateway.RemoteExecutionObserver.class);
    when(observer.tryStart(any(UUID.class), any(EnvironmentId.class))).thenReturn(true);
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
    ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
    when(runtimes.getIfAvailable()).thenReturn(runtime);
    ToolSettings settings =
        new ToolSettings(Map.of("*", List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    var gateway =
        new HarnessToolGatewayConfiguration()
            .toolExecutionGateway(
                TestRuntimeToolCatalogSource.of(catalog),
                transport,
                new PermissionEvaluator(new BashSurfaceAnalyzer()),
                (ToolSettingsProvider) () -> settings,
                mock(StorageUploadService.class),
                new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT),
                new ConcurrencyAdmission(1),
                Clock.systemUTC(),
                runtimes);
    ToolGateway.Run run =
        ((ToolGateway.Admitted)
                gateway.admit(
                    new ToolGateway.Execution(
                        seed.invocationId(),
                        scope,
                        1,
                        request,
                        ToolApproval.notRequired(),
                        observer)))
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
    var target = EnvironmentId.of(UUID.randomUUID());
    UUID operationId = UUID.randomUUID();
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
                .claimNext(WorkTargetType.TOOL, ownerLease, Duration.ofMinutes(2))
                .orElseThrow());
    var ledger = new PostgresqlEnvExecLedger(store);
    assertTrue(
        ledger.registerOperation(
            seed.remoteId(), ENVIRONMENT.value(), operationId, target.value()));
    assertTrue(
        ledger.isRegistered(operationId, seed.remoteId(), ENVIRONMENT.value(), target.value()));

    runtime.stopRevokedTurns(
        List.of(seed.rootThreadId()),
        turn -> false,
        (turn, fact) -> target.equals(fact.environmentId()));

    var remoteExit = store.readSnapshot(tx -> tx.exits().find(operationId).orElseThrow());
    assertEquals(ExecutionExitState.UNCONFIRMED, remoteExit.state());
    assertNotNull(remoteExit.accessRevokedAt());
    assertFalse(
        ledger.isRegistered(operationId, seed.remoteId(), ENVIRONMENT.value(), target.value()));
    assertTrue(runtime.findActiveExecution(seed.remoteId()).isPresent());
    assertTrue(ledger.confirmExit(ENVIRONMENT.value(), seed.remoteId(), operationId));

    // A revoked source handle is also denied even while the underlying shell is still RUNNING.
    runtime.stopRevokedTurns(
        List.of(seed.rootThreadId()),
        turn -> false,
        (turn, fact) -> seed.remoteId().equals(fact.executionId()));
    assertTrue(runtime.findActiveExecution(seed.remoteId()).isEmpty());
    assertFalse(
        ledger.registerOperation(
            seed.remoteId(), ENVIRONMENT.value(), UUID.randomUUID(), target.value()));
  }

  @Test
  void resolvesChildShellWithItsOwnTurnIdentityAndExecutionRoot() {
    Seed seed = seedRunningShell(true);

    var active = runtime.findActiveExecution(seed.remoteId()).orElseThrow();

    assertEquals(seed.identity(), active.turn());
    assertEquals(seed.rootThreadId(), active.rootThreadId());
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
    runtime = new HarnessRuntime(store, new DriverRegistry(), () -> null);
    Seed stopped = seedRunningShell();
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(stopped.threadId()).orElseThrow();
          tx.threads()
              .update(
                  thread.reserveCommandSequencesAndSetControl(
                      1, ThreadExecutionControl.STOPPED, tx.now()));
          return null;
        });
    assertTrue(runtime.findActiveExecution(stopped.remoteId()).isEmpty());
  }

  @Test
  void localTurnWithoutWorkerLeaseCanRegisterChildrenAndSettleReceiptsAfterClosing() {
    var local = seedLocalTurn();
    UUID source = ENVIRONMENT.value();
    UUID target = UUID.randomUUID();
    UUID started = UUID.randomUUID();
    UUID notStarted = UUID.randomUUID();
    var ledger = new PostgresqlEnvExecLedger(store);
    assertEquals(local.identity(), runtime.findActiveExecution(local.id()).orElseThrow().turn());
    assertTrue(ledger.registerOperation(local.id(), source, started, target));
    assertTrue(ledger.registerOperation(local.id(), source, notStarted, target));
    assertFalse(ledger.registerOperation(local.id(), source, started, target));
    assertTrue(
        runtime.findActiveExecution(started).isEmpty(), "a remote child is not a command source");
    assertTrue(ledger.isRegistered(started, local.id(), source, target));
    var operation = store.readSnapshot(tx -> tx.exits().find(started).orElseThrow());
    assertEquals(local.id(), operation.parentExecutionId());
    assertEquals(local.startId(), operation.turnStartEntryId());
    assertFalse(ledger.confirmExit(target, local.id(), started));

    // Logical completion invalidates old command sources but is not physical exit evidence.
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(local.threadId()).orElseThrow();
          UUID assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      thread.sessionId(),
                      thread.headEntryId(),
                      StoreTestSupport.assistantPayload(),
                      tx.now()));
          UUID end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      thread.sessionId(),
                      assistant,
                      new TurnEndPayload(
                          local.startId(), TurnEndOutcome.COMPLETED, false, null, null),
                      tx.now()));
          tx.threads().update(thread.advanceHead(end, tx.now()));
          return null;
        });
    assertTrue(runtime.findActiveExecution(local.id()).isEmpty());
    assertFalse(ledger.registerOperation(local.id(), source, UUID.randomUUID(), target));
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
                    .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofMinutes(1))
                    .orElseThrow());
    // The scope has exited, but a waking processor must not resolve a new turn yet.
    var processor =
        new ThreadProcessor(
            store,
            new DriverRegistry(),
            new ThreadProcessorConfig(() -> Duration.ofSeconds(1), () -> null));
    processor.process(claim);
    assertTrue(store.readSnapshot(tx -> tx.work().find(wake)).isEmpty());
    assertTrue(ledger.confirmExit(source, local.id(), started));
    assertTrue(store.readSnapshot(tx -> tx.work().find(wake)).isEmpty());
    assertTrue(ledger.confirmNotStarted(source, local.id(), notStarted));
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
    var ledger = new PostgresqlEnvExecLedger(store);
    UUID target = UUID.randomUUID();
    UUID operation = UUID.randomUUID();
    assertTrue(ledger.registerOperation(local.id(), ENVIRONMENT.value(), operation, target));
    runtime.stopRevokedTurns(List.of(local.threadId()), turn -> false, (turn, fact) -> true);
    assertTrue(runtime.findActiveExecution(local.id()).isEmpty());
    assertFalse(
        ledger.registerOperation(local.id(), ENVIRONMENT.value(), UUID.randomUUID(), target));
    assertFalse(ledger.isRegistered(operation, local.id(), ENVIRONMENT.value(), target));
    var child = store.readSnapshot(tx -> tx.exits().find(operation).orElseThrow());
    assertNotNull(child.accessRevokedAt());
    assertEquals(ExecutionExitState.UNCONFIRMED, child.state());
    assertTrue(ledger.confirmExit(ENVIRONMENT.value(), local.id(), operation));
  }

  private LocalSeed seedLocalTurn() {
    return store.transaction(
        tx -> {
          UUID session = tx.nextId();
          UUID thread = tx.nextId();
          UUID root = tx.nextId();
          UUID start = tx.nextId();
          UUID turn = tx.nextId();
          var now = tx.now();
          var settings = StoreTestSupport.branchSettings();
          var identity =
              new TurnIdentity(
                  turn,
                  tx.nextId(),
                  new TurnIdentity.AgentSnapshot(
                      tx.nextId(), tx.nextId(), "v1", "local", settings, "{}"),
                  new TurnIdentity.Placement(ENVIRONMENT.value(), "/workspace"),
                  "{}",
                  root);
          tx.sessions().insert(StoreTestSupport.session(session));
          tx.entries().insert(StoreTestSupport.rootEntry(root, session));
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      session,
                      root,
                      new TurnStartPayload(
                          TurnStartReason.INPUT,
                          settings,
                          thread,
                          null,
                          null,
                          null,
                          null,
                          new TurnCapabilities(
                              List.of(), TurnMediaCapabilities.NONE, ImageInputTier.P1080),
                          identity),
                      now));
          UUID input = tx.nextId();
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
              ExecutionExitKind.LOCAL_TURN,
              null,
              ENVIRONMENT,
              start);
          return new LocalSeed(turn, thread, start, identity);
        });
  }

  private record LocalSeed(UUID id, UUID threadId, UUID startId, TurnIdentity identity) {}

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
    return HarnessCatalog.from(
        List.of(new BuiltinHarnessContributor(BuiltinFileToolsTestSupport.fileTools(), task)));
  }

  private Seed seedRunningShell() {
    return seedRunningShell(false);
  }

  private Seed seedRunningShell(boolean child) {
    UUID actor = UUID.randomUUID();
    UUID agent = UUID.randomUUID();
    UUID agentOwner = UUID.randomUUID();
    UUID turnId = UUID.randomUUID();
    UUID environment = ENVIRONMENT.value();
    UUID sessionId = UUID.randomUUID();
    UUID threadId = child ? new UUID(0, 2) : UUID.randomUUID();
    UUID rootThreadId = child ? new UUID(0, 1) : threadId;
    UUID rootId = UUID.randomUUID();
    UUID userEntryId = UUID.randomUUID();
    UUID turnStartId = UUID.randomUUID();
    UUID assistantId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    UUID parentExecutionId = UUID.randomUUID();
    UUID remoteId = UUID.randomUUID();
    UUID ownerLease = UUID.randomUUID();
    String toolCallId = "shell-call";
    var settings = StoreTestSupport.branchSettings();
    var identity =
        new TurnIdentity(
            turnId,
            actor,
            new TurnIdentity.AgentSnapshot(agent, agentOwner, "v1", "builtin", settings, "{}"),
            new TurnIdentity.Placement(environment, "/workspace"),
            "{}",
            userEntryId);
    var turnStart =
        new TurnStartPayload(
            TurnStartReason.INPUT,
            settings,
            threadId,
            StoreTestSupport.CONTEXT_WINDOW,
            StoreTestSupport.MAX_OUTPUT_TOKENS,
            null,
            null,
            new TurnCapabilities(List.of(), TurnMediaCapabilities.NONE, ImageInputTier.P1080),
            identity);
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
            StoreTestSupport.hostBinding().contributor(),
            EnvironmentSupport.REQUIRED,
            ENVIRONMENT,
            "test-env");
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
                        StoreTestSupport.CREATION_REQUEST_HASH,
                        "child",
                        rootThreadId,
                        false,
                        ThreadKind.SUBAGENT,
                        ThreadConstraints.NONE,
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
                  now);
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
              turnId,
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
      UUID actorId,
      UUID turnId,
      UUID sessionId,
      UUID threadId,
      UUID rootThreadId,
      UUID invocationId,
      UUID parentExecutionId,
      UUID remoteId,
      TurnIdentity identity,
      UUID turnStartId,
      UUID assistantEntryId) {}
}
