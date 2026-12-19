package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccessRevocationListener;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccountEligibilitySweep;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

class HarnessAccountEligibilityPostgresTest {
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
    environment = UUID.randomUUID();
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, daemon_config)
        values (?, ?, 'fixture', repeat('a', 64), '{}'::jsonb)
        """,
        environment,
        environmentOwner);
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
    var old = openTurn(Instant.parse("2025-01-01T23:59:59.999Z"));
    var restored = openTurn(Instant.parse("2025-01-02T00:00:00Z"));
    jdbc.update(
        "update studio_user set reenabled_at = '2025-01-02T00:00:00Z' where id = ?",
        account(dependency));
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

  @Test
  void delayedDisableEventStopsOldTurnButNotNewTurn() {
    var old = openTurn(Instant.parse("2025-01-01T00:00:00Z"));
    var root = openTurn(Instant.parse("2025-01-02T00:00:01Z"));
    jdbc.update("update studio_user set reenabled_at = '2025-01-02T00:00:00Z' where id = ?", actor);
    var listener =
        new HarnessAccessRevocationListener(
            runtime, new HarnessRevocationQuery(JdbcClient.create(jdbc)), accounts);

    listener.onAccessRevoked(new PlatformAccessRevokedEvent.UserDisabled(actor));

    assertTrue(runtime.findThreadState(old).orElseThrow().executionControl().isStopped());
    assertFalse(runtime.findThreadState(root).orElseThrow().executionControl().isStopped());
  }

  private UUID openTurn(Instant acceptedAt) {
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
                  acceptedAt.toEpochMilli());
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
                  tx.now());
          tx.entries().insert(start);
          tx.threads().update(thread.advanceHead(start.id(), tx.now()));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, root.threadId()));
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
