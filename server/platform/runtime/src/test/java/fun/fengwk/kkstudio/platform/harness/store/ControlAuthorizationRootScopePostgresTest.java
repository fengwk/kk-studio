package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.List;
import java.util.UUID;

/** PG counterexamples for cross-root control snapshot references in direct SQL queries. */
class ControlAuthorizationRootScopePostgresTest {

  @Test
  void revocationAndEligibilityFailClosedOnCrossRootSnapshotReference() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var a = seedThreadBaseline(store);
    var b = seedThreadBaseline(store);
    UUID envB = UUID.randomUUID();
    PostgresqlHarnessStoreFixture.seedEnvironment(envB);
    TurnIdentity identityA = identity("local", envB);
    TurnIdentity identityB = identity("local", envB);
    PostgresqlHarnessStoreFixture.seedAccounts(identityA, identityB);

    UUID startA = seedTurn(store, a, identityA, true);
    seedTurn(store, b, identityB, true);
    store.transaction(
        tx -> {
          tx.threads().lockTree(a.threadId());
          tx.threads().lock(a.threadId());
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, a.threadId()));
          return null;
        });
    UUID rootB =
        store.readSnapshot(tx -> tx.threads().find(b.threadId()).orElseThrow().rootThreadId());

    var liveJobs = new LiveJobThreads(List.of());
    HarnessRevocationQuery revocations =
        new HarnessRevocationQuery(JdbcClient.create(jdbc), liveJobs);
    // Before tampering, B's own identity attributes only to B's root.
    assertTrue(
        revocations
            .select(RevokedDependencies.account(identityB.actorId(), List.of()))
            .roots()
            .contains(rootB));

    // Tamper A's TURN_START reference to the snapshot anchored on B (another execution root).
    jdbc.update(
        "update harness_entry set payload = jsonb_set(payload, '{identity}', to_jsonb(?::text)) where id = ?",
        identityB.turnId().toString(),
        startA);
    assertThrows(
        IllegalStateException.class,
        () -> revocations.select(RevokedDependencies.account(identityB.actorId(), List.of())));

    var eligibility =
        new HarnessExecutionEligibility(
            JdbcClient.create(jdbc), mock(SpaceAccess.class), List.of(), liveJobs);
    assertThrows(IllegalStateException.class, () -> eligibility.pageAfter(new UUID(0L, 0L), 50));
  }

  @Test
  void threadTreeProjectionInvalidatesCrossRootSnapshotInsteadOfUsingItsFacts() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var a = seedThreadBaseline(store);
    var b = seedThreadBaseline(store);
    UUID envA = UUID.randomUUID();
    UUID envB = UUID.randomUUID();
    PostgresqlHarnessStoreFixture.seedEnvironment(envA);
    PostgresqlHarnessStoreFixture.seedEnvironment(envB);
    TurnIdentity identityA = identity("local", envA);
    TurnIdentity identityB = identity("local", envB);
    PostgresqlHarnessStoreFixture.seedAccounts(identityA, identityB);
    seedTurn(store, a, identityA, true);
    seedTurn(store, b, identityB, true);

    var query = new HarnessThreadTreeActorQuery(JdbcClient.create(jdbc));
    assertEquals(List.of(envA), List.copyOf(query.placementEnvironments(a.threadId())));

    jdbc.update(
        "update harness_entry set payload = jsonb_set(payload, '{identity}', to_jsonb(?::text)) where id = "
            + "(select head_entry_id from harness_thread where id = ?)",
        identityB.turnId().toString(),
        a.threadId());

    assertTrue(query.placementEnvironments(a.threadId()).isEmpty());
    assertFalse(query.agentEnvironmentNames(List.of(a.threadId())).containsKey(a.threadId()));
    assertEquals(
        identityA.agent().agentId(),
        query.currentAgentIds(List.of(a.threadId())).get(a.threadId()));
  }

  private static UUID seedTurn(
      HarnessStore store, StoreTestSupport.Baseline base, TurnIdentity identity, boolean head) {
    return store.transaction(
        tx -> {
          UUID startId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      base.sessionId(),
                      base.rootEntryId(),
                      TurnStartPayload.execution(
                          TurnStartReason.INPUT,
                          new BranchSettings(identity.agent().agentId(), null),
                          base.threadId(),
                          null,
                          identity),
                      tx.now()));
          if (head) {
            ThreadState thread = tx.threads().lock(base.threadId()).orElseThrow();
            tx.threads().update(thread.advanceHead(startId, tx.now()));
          }
          return startId;
        });
  }

  private static TurnIdentity identity(String driver, UUID environment) {
    return new TurnIdentity(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        new TurnIdentity.AgentRef(UUID.randomUUID(), UUID.randomUUID(), driver),
        new TurnIdentity.Placement(environment, UUID.randomUUID(), "/work"),
        List.of(),
        0L);
  }
}
