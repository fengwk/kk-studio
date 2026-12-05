package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.runtime.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnStorage;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

class PostgresqlLocalTurnStorageTest {
  @Test
  void staleOwnerCannotCommitTerminalOrAdvanceCursor() {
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
    UUID executionId = UUID.randomUUID();
    UUID node1 = UUID.randomUUID();
    UUID node2 = UUID.randomUUID();
    UUID daemon = UUID.randomUUID();
    UUID route = UUID.randomUUID();
    UUID epoch = UUID.randomUUID();
    var env = EnvironmentId.of(UUID.randomUUID());
    seedRoute(jdbc, env, node1, daemon, route);
    TurnBaseline baseline = seedTurnBaseline(store);
    var target = new WorkTarget(LocalTurnWorker.TYPE, turnId);
    store.transaction(
        tx -> {
          lockThread(tx, baseline);
          privateStore(tx)
              .insert(
                  new LocalTurnStore.Turn(
                      turnId,
                      baseline.sessionId(),
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      env.value(),
                      "{}",
                      null,
                      null,
                      false,
                      null,
                      0,
                      null,
                      null,
                      null));
          tx.work().request(target, env);
          return null;
        });
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(target.type(), UUID.randomUUID(), Duration.ofMinutes(2), node2))
            .isEmpty());
    ClaimedWork stale = claim(store, target, node1);
    store.transaction(
        tx -> {
          lockThread(tx, baseline);
          var local = privateStore(tx);
          local.lock(turnId).orElseThrow();
          local.authorize(turnId, daemon, route);
          local.accept(turnId);
          ExecutionExitLedger.register(
              tx,
              executionId,
              baseline.threadId(),
              turnId,
              1,
              stale.leaseToken(),
              ExecutionExitKind.LOCAL_TURN,
              null,
              env);
          return null;
        });
    jdbc.update(
        "update environment_connection set owner_node_id = ?, route_generation = ? where environment_id = ?",
        node2,
        UUID.randomUUID(),
        env.value());
    jdbc.update(
        "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_id = ?",
        turnId);
    ClaimedWork replacement = claim(store, target, node2);

    // Synthetic logical-end event: private cursor, status and public head must all roll back
    // together.
    UUID end = UUID.randomUUID();
    assertThrows(ClaimLostSignal.class, () -> commitTerminal(store, baseline, stale, epoch, end));
    assertTrue(store.transaction(tx -> tx.entries().find(end)).isEmpty());
    LocalTurnStore.Turn rolledBack =
        store.transaction(tx -> privateStore(tx).find(turnId).orElseThrow());
    assertEquals(0L, rolledBack.cursor());
    assertEquals(
        baseline.turnStartEntryId(),
        store.transaction(
            tx -> tx.threads().find(baseline.threadId()).orElseThrow().headEntryId()));

    commitTerminal(store, baseline, replacement, epoch, end);
    assertTrue(store.transaction(tx -> tx.entries().find(end)).isPresent());
    var committed = store.transaction(tx -> privateStore(tx).find(turnId).orElseThrow());
    assertEquals(1L, committed.cursor());
    assertEquals(end, committed.endEntryId());
    assertEquals(route, committed.routeGeneration());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(executionId).orElseThrow().state()));

    // Only a separate, synthetic positive remote receipt can settle this generation in the ledger.
    store.transaction(
        tx -> {
          lockThread(tx, baseline);
          var fact = tx.exits().find(executionId).orElseThrow();
          assertTrue(
              ExecutionExitLedger.confirm(
                      tx, fact, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
                  .orElseThrow()
                  .changed());
          return null;
        });
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.transaction(tx -> tx.exits().find(executionId).orElseThrow().state()));
  }

  private static void commitTerminal(
      HarnessStore store, TurnBaseline base, ClaimedWork claim, UUID epoch, UUID end) {
    store.transaction(
        tx -> {
          var thread = lockThread(tx, base);
          var local = privateStore(tx);
          UUID turnId = claim.target().id();
          local.lock(turnId).orElseThrow();
          var commit = DriverCommits.of(tx, LocalAgentDriver.ID, thread.id());
          commit.insertEntry(
              new Entry(
                  end,
                  base.sessionId(),
                  thread.headEntryId(),
                  new TurnEndPayload(
                      base.turnStartEntryId(),
                      TurnEndOutcome.CANCELLED,
                      false,
                      TurnEndReason.CANCELLED,
                      null),
                  tx.now()));
          tx.threads().update(thread.advanceHead(end, tx.now()));
          local.end(turnId, end, "CANCELLED");
          local.advance(turnId, epoch, 1, null);
          if (tx.work().lockClaimed(claim).isEmpty()) {
            throw new ClaimLostSignal();
          }
          return null;
        });
  }

  private static ThreadState lockThread(HarnessStore.Transaction tx, TurnBaseline base) {
    tx.sessions().lockForKeyShare(base.sessionId());
    return tx.threads().lock(base.threadId()).orElseThrow();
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
