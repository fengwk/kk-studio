package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionGrants;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.List;

/** PG counterexamples for cross-root control snapshot references in direct SQL queries. */
class ControlAuthorizationRootScopePostgresTest {

  @Test
  void revocationAndEligibilityFailClosedOnCrossRootSnapshotReference() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var a = seedThreadBaseline(store);
    var b = seedThreadBaseline(store);
    Long envB = nextFixtureId();
    PostgresqlHarnessStoreFixture.seedEnvironment(envB);
    TurnIdentity identityA = identity("local", envB);
    TurnIdentity identityB = identity("local", envB);
    PostgresqlHarnessStoreFixture.seedAccounts(identityA, identityB);

    Long startA = seedTurn(store, a, identityA, true);
    seedTurn(store, b, identityB, true);
    store.transaction(
        tx -> {
          tx.threads().lockTree(a.threadId());
          tx.threads().lock(a.threadId());
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, a.threadId()));
          return null;
        });
    Long rootB =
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
        identityB.controlId().toString(),
        startA);
    assertThrows(
        IllegalStateException.class,
        () -> revocations.select(RevokedDependencies.account(identityB.actorId(), List.of())));

    var eligibility =
        new HarnessExecutionEligibility(
            JdbcClient.create(jdbc), mock(SpaceAccess.class), List.of(), liveJobs);
    assertThrows(IllegalStateException.class, () -> eligibility.pageAfter(0L, 50));
  }

  @Test
  void threadTreeProjectionInvalidatesCrossRootSnapshotInsteadOfUsingItsFacts() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var a = seedThreadBaseline(store);
    var b = seedThreadBaseline(store);
    Long envA = nextFixtureId();
    Long envB = nextFixtureId();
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
        identityB.controlId().toString(),
        a.threadId());

    assertTrue(query.placementEnvironments(a.threadId()).isEmpty());
    assertFalse(query.agentEnvironmentNames(List.of(a.threadId())).containsKey(a.threadId()));
    assertEquals(
        identityA.agent().agentId(),
        query.currentAgentIds(List.of(a.threadId())).get(a.threadId()));
  }

  @Test
  void sameRootOrdinarySubagentBorrowAndInheritedHistoryAreNotCurrentControlIdentity() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var parent = seedThreadBaseline(store);
    Long envParent = nextFixtureId();
    Long envChild = nextFixtureId();
    PostgresqlHarnessStoreFixture.seedEnvironment(envParent);
    PostgresqlHarnessStoreFixture.seedEnvironment(envChild);
    TurnIdentity parentIdentity = identity("local", envParent);
    TurnIdentity childIdentity = identity("local", envChild);
    PostgresqlHarnessStoreFixture.seedAccounts(parentIdentity, childIdentity);
    seedTurn(store, parent, parentIdentity, true);
    Long rootId =
        store.readSnapshot(tx -> tx.threads().find(parent.threadId()).orElseThrow().rootThreadId());

    Long childId = nextFixtureId();
    Long childStart = seedChildTurn(store, parent, childId, ThreadKind.SUBAGENT, childIdentity);
    jdbc.update(
        "update harness_entry set payload = jsonb_set(payload, '{identity}', to_jsonb(?::text)) where id = ?",
        parentIdentity.controlId().toString(),
        childStart);

    var query = new HarnessThreadTreeActorQuery(JdbcClient.create(jdbc));
    assertTrue(query.placementEnvironments(childId).isEmpty());
    assertFalse(query.agentEnvironmentNames(List.of(childId)).containsKey(childId));
    assertEquals(
        childIdentity.agent().agentId(), query.currentAgentIds(List.of(childId)).get(childId));

    var liveJobs = new LiveJobThreads(List.of());
    HarnessRevocationQuery revocations =
        new HarnessRevocationQuery(JdbcClient.create(jdbc), liveJobs);
    assertThrows(
        IllegalStateException.class,
        () -> revocations.select(RevokedDependencies.account(parentIdentity.actorId(), List.of())));

    store.transaction(
        tx -> {
          tx.threads().lockTree(rootId);
          tx.threads().lock(parent.threadId());
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, parent.threadId()));
          return null;
        });
    SpaceAccess access = mock(SpaceAccess.class);
    when(access.executionGrants(any())).thenReturn(mock(ExecutionGrants.class));
    var eligibility =
        new HarnessExecutionEligibility(JdbcClient.create(jdbc), access, List.of(), liveJobs);
    assertThrows(IllegalStateException.class, () -> eligibility.pageAfter(0L, 50));

    Long parentStartEntry =
        store.readSnapshot(tx -> tx.threads().find(parent.threadId()).orElseThrow().headEntryId());
    Long historyChild = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  new ThreadState(
                      historyChild,
                      parent.sessionId(),
                      parent.threadId(),
                      parent.rootEntryId(),
                      null,
                      "inherited-branch",
                      rootId,
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      2L,
                      0L,
                      tx.now(),
                      tx.now()));
          return null;
        });
    Long inheritedMsg = seedChildMessage(store, parent, parentStartEntry);
    store.transaction(
        tx -> {
          ThreadState current = tx.threads().lock(historyChild).orElseThrow();
          tx.threads().update(current.advanceHead(inheritedMsg, tx.now()));
          return null;
        });
    assertTrue(query.placementEnvironments(historyChild).isEmpty());
    assertFalse(query.agentEnvironmentNames(List.of(historyChild)).containsKey(historyChild));
  }

  @Test
  void compactionChildThreadUsesParentControlSnapshotLegitimately() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var parent = seedThreadBaseline(store);
    Long envParent = nextFixtureId();
    PostgresqlHarnessStoreFixture.seedEnvironment(envParent);
    TurnIdentity parentIdentity = identity("local", envParent);
    TurnIdentity childPlaceholder = identity("local", envParent);
    PostgresqlHarnessStoreFixture.seedAccounts(parentIdentity, childPlaceholder);
    seedTurn(store, parent, parentIdentity, true);
    Long rootId =
        store.readSnapshot(tx -> tx.threads().find(parent.threadId()).orElseThrow().rootThreadId());

    Long childId = nextFixtureId();
    Long childStart =
        seedChildTurn(store, parent, childId, ThreadKind.COMPACTION, childPlaceholder);
    jdbc.update(
        "update harness_entry set payload = jsonb_set(payload, '{identity}', to_jsonb(?::text)) where id = ?",
        parentIdentity.controlId().toString(),
        childStart);

    var query = new HarnessThreadTreeActorQuery(JdbcClient.create(jdbc));
    assertEquals(List.of(envParent), List.copyOf(query.placementEnvironments(childId)));
    assertEquals(
        parentIdentity.agent().agentId(), query.currentAgentIds(List.of(childId)).get(childId));
    assertTrue(query.agentEnvironmentNames(List.of(childId)).containsKey(childId));

    var liveJobs = new LiveJobThreads(List.of());
    HarnessRevocationQuery revocations =
        new HarnessRevocationQuery(JdbcClient.create(jdbc), liveJobs);
    assertTrue(
        revocations
            .select(RevokedDependencies.account(parentIdentity.actorId(), List.of()))
            .roots()
            .contains(rootId));

    store.transaction(
        tx -> {
          tx.threads().lockTree(rootId);
          tx.threads().lock(parent.threadId());
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, parent.threadId()));
          return null;
        });
    SpaceAccess access = mock(SpaceAccess.class);
    ExecutionGrants grants = mock(ExecutionGrants.class);
    when(access.executionGrants(any())).thenReturn(grants);
    var eligibility =
        new HarnessExecutionEligibility(JdbcClient.create(jdbc), access, List.of(), liveJobs);
    var page = assertDoesNotThrow(() -> eligibility.pageAfter(0L, 50));
    assertTrue(page.roots().contains(rootId));
  }

  private static Long seedChildMessage(
      HarnessStore store, StoreTestSupport.Baseline parent, Long parentEntryId) {
    return store.transaction(
        tx -> {
          Long msgId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      msgId, parent.sessionId(), parentEntryId, userMessagePayload(), tx.now()));
          return msgId;
        });
  }

  private static Long seedTurn(
      HarnessStore store, StoreTestSupport.Baseline base, TurnIdentity identity, boolean head) {
    return store.transaction(
        tx -> {
          Long startId = tx.nextId();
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
                          identity),
                      tx.now()));
          if (head) {
            ThreadState thread = tx.threads().lock(base.threadId()).orElseThrow();
            tx.threads().update(thread.advanceHead(startId, tx.now()));
          }
          return startId;
        });
  }

  private static Long seedChildTurn(
      HarnessStore store,
      StoreTestSupport.Baseline parent,
      Long childId,
      ThreadKind kind,
      TurnIdentity ownIdentity) {
    return store.transaction(
        tx -> {
          ThreadState row =
              new ThreadState(
                  childId,
                  parent.sessionId(),
                  parent.threadId(),
                  parent.rootEntryId(),
                  null,
                  "child-" + childId,
                  parent.threadId(),
                  null,
                  kind,
                  kind == ThreadKind.COMPACTION ? 4096 : null,
                  ThreadExecutionControl.RUNNABLE,
                  0L,
                  2L,
                  0L,
                  tx.now(),
                  tx.now());
          tx.threads().insert(row);
          Long startId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      parent.sessionId(),
                      parent.rootEntryId(),
                      TurnStartPayload.execution(
                          TurnStartReason.INPUT,
                          new BranchSettings(ownIdentity.agent().agentId(), null),
                          childId,
                          ownIdentity),
                      tx.now()));
          ThreadState current = tx.threads().lock(childId).orElseThrow();
          tx.threads().update(current.advanceHead(startId, tx.now()));
          return startId;
        });
  }

  private static TurnIdentity identity(String driver, Long environment) {
    return new TurnIdentity(
        nextFixtureId(),
        nextFixtureId(),
        nextFixtureId(),
        new TurnIdentity.AgentRef(nextFixtureId(), nextFixtureId(), driver),
        new TurnIdentity.Placement(environment, nextFixtureId(), "/work"),
        List.of(),
        0L);
  }
}
