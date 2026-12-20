package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccessRevocationListener;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccountEligibilitySweep;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

class HarnessAccountEligibilityPostgresTest {
  private static final Instant SAME_MILLISECOND = Instant.parse("2025-01-02T00:00:00Z");
  private HarnessStore store;
  private HarnessRuntime runtime;
  private JdbcTemplate jdbc;
  private HarnessAccountEligibility accounts;
  private UUID actor;
  private UUID agentOwner;
  private UUID environmentOwner;
  private UUID environment;

  enum Dependency {
    ACTOR,
    AGENT_OWNER,
    ENVIRONMENT_OWNER
  }

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var client = JdbcClient.create(jdbc);
    accounts =
        new HarnessAccountEligibility(
            client,
            new StudioUserLock(client),
            new BuiltinActiveRoots(client),
            new LocalActiveRoots(client));
    runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    actor = user("actor");
    agentOwner = user("agent_owner");
    environmentOwner = user("environment_owner");
    environment = environment(environmentOwner);
  }

  private UUID environment(UUID owner) {
    var id = UUID.randomUUID();
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, daemon_config)
        values (?, ?, 'fixture', repeat(replace(?, '-', ''), 2), '{}'::jsonb)
        """,
        id,
        owner,
        id.toString());
    return id;
  }

  @ParameterizedTest
  @EnumSource(Dependency.class)
  void stopsQueuedTurnWithoutDisableEvent(Dependency dependency) {
    var root = seedThreadBaseline(store);
    var agent = agent(root.rootEntryId());
    runtime.submitTurn(
        new TurnCommand.Start(
            root.threadId(),
            actor,
            UUID.randomUUID(),
            root.rootEntryId(),
            agent.agentId(),
            null,
            AgentMessage.user("hello"),
            agent,
            new TurnIdentity.Placement(environment, "/work"),
            "{}"),
        AcceptancePreflight.IDENTITY);
    jdbc.update(
        "update studio_user set disabled_at = statement_timestamp() where id = ?",
        account(dependency));

    new HarnessAccountEligibilitySweep(runtime, accounts).sweep();

    assertTrue(
        runtime.findThreadState(root.threadId()).orElseThrow().executionControl().isStopped());
    assertTrue(
        store.<Boolean>transaction(tx -> tx.commands().listQueued(root.threadId()).isEmpty()));
  }

  @ParameterizedTest
  @EnumSource(Dependency.class)
  void stopsOldLeasedTurnButPreservesAdmissionInRecoveryMillisecond(Dependency dependency) {
    var old = openTurn();
    disableAndRestore(account(dependency));
    var restored = openTurn();
    var healthyCheck = mock(HarnessRuntime.class);
    new HarnessAccountEligibilitySweep(healthyCheck, accounts).sweep();
    verify(healthyCheck).stopRevokedTurns(eq(List.of(old)), any(), any());
    verifyNoMoreInteractions(healthyCheck);
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD,
                        UUID.randomUUID(),
                        Duration.ofMinutes(1),
                        UUID.randomUUID())
                    .orElseThrow());
    assertEquals(old, claim.target().id());

    new HarnessAccountEligibilitySweep(runtime, accounts).sweep();

    var stopped = runtime.findThreadState(old).orElseThrow();
    assertTrue(stopped.executionControl().isStopped());
    assertEquals(
        TurnEndReason.ACCESS_REVOKED,
        store.transaction(
            tx ->
                ((TurnEndPayload) tx.entries().find(stopped.headEntryId()).orElseThrow().payload())
                    .reason()));
    assertTrue(store.<Boolean>transaction(tx -> tx.work().lockClaimed(claim).isEmpty()));
    assertFalse(runtime.findThreadState(restored).orElseThrow().executionControl().isStopped());
  }

  // Capture the async callback so direct invocation still observes revoked-turn behavior.
  @Test
  void delayedDisableEventStopsOldTurnButNotNewTurn() {
    var old = openTurn();
    disableAndRestore(actor);
    var root = openTurn();
    var dispatcher = mock(PostCommitDispatcher.class);
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(1).run();
              return null;
            })
        .when(dispatcher)
        .submit(any(), any());
    var listener =
        new HarnessAccessRevocationListener(
            runtime, new HarnessRevocationQuery(JdbcClient.create(jdbc)), accounts, dispatcher);

    listener.onAccessRevoked(new PlatformAccessRevokedEvent.UserDisabled(actor));

    assertTrue(runtime.findThreadState(old).orElseThrow().executionControl().isStopped());
    assertFalse(runtime.findThreadState(root).orElseThrow().executionControl().isStopped());
  }

  @Test
  void unrelatedAccountTransitionDoesNotSelectRoot() {
    openTurn();
    disableAndRestore(user("other"));
    var healthyCheck = mock(HarnessRuntime.class);
    new HarnessAccountEligibilitySweep(healthyCheck, accounts).sweep();
    verifyNoMoreInteractions(healthyCheck);
  }

  @Test
  void marksSurvivingCopyWithoutStoppingAuthorizedTurn() {
    UUID copyOwner = user("copy_source");
    UUID copySource = environment(copyOwner);
    UUID root = openTurn(false);
    UUID copy = UUID.randomUUID();
    var parent =
        store.transaction(
            tx -> {
              var thread = tx.threads().lock(root).orElseThrow();
              var start =
                  (TurnStartPayload)
                      tx.entries().find(thread.headEntryId()).orElseThrow().payload();
              var source =
                  ExecutionExitLedger.register(
                      tx,
                      start.identity().turnId(),
                      root,
                      start.identity().turnId(),
                      1,
                      tx.nextId(),
                      ExecutionExitKind.LOCAL_TURN,
                      null,
                      EnvironmentId.of(environment),
                      thread.headEntryId());
              var fact =
                  ExecutionExitLedger.register(
                      tx,
                      copy,
                      root,
                      source.invocationId(),
                      source.attempt(),
                      source.ownerLeaseToken(),
                      ExecutionExitKind.REMOTE,
                      source.executionId(),
                      EnvironmentId.of(environment),
                      thread.headEntryId());
              tx.exits().abandon(source, tx.now()).orElseThrow();
              tx.exits().abandon(fact, tx.now()).orElseThrow();
              return source;
            });
    jdbc.update(
        """
        insert into harness_env_operation_exit(operation_id, kind, source_execution_id,
            source_environment_id, turn_id, copy_from_environment_id, receipt_environment_id,
            receipt_instance_id, probe_until, next_probe_at)
        values (?, 'COPY', ?, ?, ?, ?, ?, ?, now(), now())
        """,
        copy,
        parent.executionId(),
        environment,
        parent.invocationId(),
        copySource,
        environment,
        UUID.randomUUID());
    disableAndRestore(copyOwner);

    new HarnessAccountEligibilitySweep(runtime, accounts).sweep();

    assertNotNull(store.readSnapshot(tx -> tx.exits().find(copy).orElseThrow()).accessRevokedAt());
    assertFalse(runtime.findThreadState(root).orElseThrow().executionControl().isStopped());
  }

  private void disableAndRestore(UUID userId) {
    jdbc.update(
        """
        update studio_user set disabled_at = '2025-01-02T00:00:00Z',
            authorization_epoch = nextval('studio_authorization_epoch') where id = ?
        """,
        userId);
    jdbc.update(
        "update studio_user set reenabled_at = disabled_at, disabled_at = null where id = ?",
        userId);
  }

  private UUID openTurn() {
    return openTurn(true);
  }

  private UUID openTurn(boolean work) {
    var root = seedThreadBaseline(store);
    var agent = agent(root.rootEntryId());
    store.transaction(
        tx -> {
          tx.threads().lockTree(root.threadId());
          var thread = tx.threads().lock(root.threadId()).orElseThrow();
          var identity =
              new TurnIdentity(
                  tx.nextId(),
                  actor,
                  agent,
                  new TurnIdentity.Placement(environment, "/work"),
                  "{}",
                  root.rootEntryId(),
                  tx.freezeAuthorizationEpoch());
          var start =
              new Entry(
                  tx.nextId(),
                  root.sessionId(),
                  root.rootEntryId(),
                  TurnStartPayload.execution(
                      TurnStartReason.INPUT,
                      identity.agent().settings(),
                      root.threadId(),
                      null,
                      identity),
                  SAME_MILLISECOND);
          tx.entries().insert(start);
          tx.threads().update(thread.advanceHead(start.id(), tx.now()));
          if (work) {
            tx.work().request(new WorkTarget(WorkTargetType.THREAD, root.threadId()));
          }
          return null;
        });
    return root.threadId();
  }

  private TurnIdentity.AgentSnapshot agent(UUID root) {
    return store.transaction(
        tx ->
            new TurnIdentity.AgentSnapshot(
                UUID.randomUUID(),
                agentOwner,
                "v1",
                "builtin",
                tx.entries().loadBranchSettings(root),
                "{}"));
  }

  private UUID user(String username) {
    var id = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        id,
        username);
    return id;
  }

  private UUID account(Dependency dependency) {
    return switch (dependency) {
      case ACTOR -> actor;
      case AGENT_OWNER -> agentOwner;
      case ENVIRONMENT_OWNER -> environmentOwner;
    };
  }
}
