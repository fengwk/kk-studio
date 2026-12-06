package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnCapabilities;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PostgreSQL-backed proof that only a live shell invocation with its durable exit ledger is
 * exposed.
 */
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

    var active = runtime.findActiveToolExecution(seed.remoteId()).orElseThrow();
    assertEquals(seed.identity(), active.turn());
    assertEquals(seed.sessionId(), active.sessionId());
    assertEquals(seed.threadId(), active.rootThreadId());
    assertEquals(ENVIRONMENT, active.environmentId());
    assertTrue(runtime.findActiveToolExecution(UUID.randomUUID()).isEmpty());

    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var remote = tx.exits().find(seed.remoteId()).orElseThrow();
          tx.exits()
              .confirm(remote, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
              .orElseThrow();
          return null;
        });
    assertTrue(runtime.findActiveToolExecution(seed.remoteId()).isEmpty());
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
    assertTrue(runtime.findActiveToolExecution(seed.remoteId()).isPresent());
    assertTrue(ledger.confirmExit(ENVIRONMENT.value(), seed.remoteId(), operationId));

    // A revoked source handle is also denied even while the underlying shell is still RUNNING.
    runtime.stopRevokedTurns(
        List.of(seed.rootThreadId()),
        turn -> false,
        (turn, fact) -> seed.remoteId().equals(fact.executionId()));
    assertTrue(runtime.findActiveToolExecution(seed.remoteId()).isEmpty());
    assertFalse(
        ledger.registerOperation(
            seed.remoteId(), ENVIRONMENT.value(), UUID.randomUUID(), target.value()));
  }

  @Test
  void resolvesChildShellWithItsOwnTurnIdentityAndExecutionRoot() {
    Seed seed = seedRunningShell(true);

    var active = runtime.findActiveToolExecution(seed.remoteId()).orElseThrow();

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
    assertTrue(runtime.findActiveToolExecution(abandoned.remoteId()).isEmpty());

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
    assertTrue(runtime.findActiveToolExecution(stopped.remoteId()).isEmpty());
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
              identity);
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
      TurnIdentity identity) {}
}
