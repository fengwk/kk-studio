package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnExit;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnTerminal;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnStorage;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

class PostgresqlLocalTurnStorageTest {
  @Test
  void replacementResumesAtCommittedCursorAndOnlyConfirmedExitClearsBusy() {
    PostgresqlHarnessStoreFixture.reset();
    var dataSource = PostgresqlHarnessStoreFixture.dataSource();
    var store =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            new DataSourceTransactionManager(dataSource),
            PostgresqlHarnessStoreFixture.idGenerator(),
            PostgresqlHarnessStoreFixture.notificationBus(dataSource),
            List.of(PostgresqlLocalTurnStorage.factory()));
    var jdbc = new JdbcTemplate(dataSource);
    UUID turnId = UUID.randomUUID();
    UUID node1 = UUID.randomUUID();
    UUID node2 = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    String epoch = UUID.randomUUID().toString();
    var env = EnvironmentId.of(UUID.randomUUID());
    seedRoute(jdbc, env, node1, daemon, generation);
    var route1 = new LocalTurnRouteIdentity(env.value(), daemon.toString(), generation);
    var baseline = seedTurnBaseline(store);
    var target = new WorkTarget(LocalTurnWorker.TYPE, turnId);
    var plan =
        LocalTurnPlan.newBuilder()
            .setRuntime("claude")
            .setCwd("/fixture")
            .setInput("fixture")
            .build();
    UUID input =
        store.transaction(
            tx -> {
              tx.sessions().lockForKeyShare(baseline.sessionId());
              var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
              UUID message = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          message,
                          baseline.sessionId(),
                          baseline.turnStartEntryId(),
                          userMessagePayload(),
                          tx.now()));
              tx.threads().update(thread.advanceHead(message, tx.now()));
              privateStore(tx)
                  .insert(
                      new LocalTurnStore.Turn(
                          turnId,
                          baseline.sessionId(),
                          baseline.threadId(),
                          baseline.turnStartEntryId(),
                          env.value(),
                          HarnessJson.STRICT_DECIMAL
                              .createObjectNode()
                              .put("protocolPlan", plan.toByteArray())
                              .toString(),
                          null,
                          null,
                          false,
                          null,
                          0,
                          null,
                          null,
                          null));
              tx.work().request(target, env);
              return message;
            });
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(target.type(), UUID.randomUUID(), Duration.ofMinutes(2), node2))
            .isEmpty());
    ClaimedWork stale = claim(store, target, node1);
    var first = new PostgresqlLocalTurnJournal(store, node1);
    var authorization = first.prepare(stale, route1).authorization();
    first.beforeStart(stale, route1);
    first.commitEvent(
        stale,
        route1,
        event(turnId, epoch, 1)
            .setRuntimeEventJson(
                """
        {"type":"event","event":{"kind":"text_delta","agentPath":[],"text":"fixture result"}}
        """)
            .build());
    UUID route2Generation = UUID.randomUUID();
    jdbc.update(
        "update environment_connection set owner_node_id = ?, route_generation = ? where environment_id = ?",
        node2,
        route2Generation,
        env.value());
    var terminal =
        event(turnId, epoch, 2)
            .setTerminal(
                LocalTurnTerminal.newBuilder()
                    .setEventJson(
                        """
        {"type":"turn_ended","outcome":{"kind":"completed"}}
        """))
            .build();
    assertThrows(ClaimLostSignal.class, () -> first.commitEvent(stale, route1, terminal));
    jdbc.update(
        "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_id = ?",
        turnId);
    var route2 = new LocalTurnRouteIdentity(env.value(), daemon.toString(), route2Generation);
    ClaimedWork replacement = claim(store, target, node2);
    var second = new PostgresqlLocalTurnJournal(store, node2);
    var resumed = second.prepare(replacement, route2);
    assertEquals(authorization, resumed.authorization());
    assertEquals(epoch, resumed.epoch());
    assertEquals(1L, resumed.cursor());

    // Run the mutation with a stale token on the valid route to exercise rollback at the final Work
    // fence.
    assertThrows(ClaimLostSignal.class, () -> second.commitEvent(stale, route2, terminal));
    var rolledBack = store.transaction(tx -> privateStore(tx).find(turnId).orElseThrow());
    assertEquals(1L, rolledBack.cursor());
    assertNull(rolledBack.endEntryId());
    assertEquals(
        input,
        store.transaction(
            tx -> tx.threads().find(baseline.threadId()).orElseThrow().headEntryId()));

    second.commitEvent(replacement, route2, terminal);
    store.transaction(
        tx -> {
          var turn = privateStore(tx).find(turnId).orElseThrow();
          assertEquals(2L, turn.cursor());
          var end = tx.entries().find(turn.endEntryId()).orElseThrow();
          assertEquals(TurnEndOutcome.COMPLETED, ((TurnEndPayload) end.payload()).outcome());
          var result =
              (MessagePayload) tx.entries().find(end.parentEntryId()).orElseThrow().payload();
          assertEquals(
              "fixture result",
              ((TextMessageContent) result.message().contents().getFirst()).text());
          assertEquals(
              ExecutionExitState.UNCONFIRMED, tx.exits().find(turnId).orElseThrow().state());
          return null;
        });
    second.commitEvent(
        replacement,
        route2,
        event(turnId, epoch, 3).setExit(LocalTurnExit.getDefaultInstance()).build());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(turnId).orElseThrow().state()));
    second.commitEvent(
        replacement,
        route2,
        event(turnId, epoch, 4).setExit(LocalTurnExit.newBuilder().setConfirmed(true)).build());
    second.yield(replacement);
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.transaction(tx -> tx.exits().find(turnId).orElseThrow().state()));
    assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
  }

  private static AgentTurnEvent.Builder event(UUID turn, String epoch, long cursor) {
    return AgentTurnEvent.newBuilder()
        .setTurnId(turn.toString())
        .setStreamEpoch(epoch)
        .setCursor(cursor);
  }

  private static LocalTurnStore privateStore(HarnessStore.Transaction tx) {
    return tx.driverStorage(LocalAgentDriver.ID, LocalTurnStore.class);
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
    UUID owner = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, 'local-test', 'test', 'USER')",
        owner);
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, daemon_config)
        values (?, ?, 'fixture', repeat('a', 64), '{"studioUrl":"https://studio.example.com"}'::jsonb)
        """,
        env.value(),
        owner);
    jdbc.update(
        """
        insert into environment_connection (environment_id, owner_node_id, lease_token,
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
