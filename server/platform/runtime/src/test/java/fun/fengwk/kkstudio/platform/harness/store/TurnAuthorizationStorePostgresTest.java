package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.appendClosedInputTurn;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * Verifies S04/S06 decoupling between durable JSON references and Platform authorization snapshots.
 */
class TurnAuthorizationStorePostgresTest {

  @Test
  void persistsReferenceJsonAndResolvesBatchSnapshotsInOneQuery() {
    PostgresqlHarnessStoreFixture.reset();
    AtomicInteger snapshotReads = new AtomicInteger();
    Predicate<String> snapshotLookup =
        sql ->
            sql.contains("from harness_control_authorization a")
                && sql.contains("where a.control_id = any");
    HarnessStore store =
        PostgresqlHarnessStoreFixture.create(
            PostgresqlEntryPathCteCounter.countingDataSource(
                PostgresqlHarnessStoreFixture.dataSource(), snapshotReads, snapshotLookup));
    var baseline = seedThreadBaseline(store);
    TurnIdentity first = identity(nextFixtureId(), 7);
    TurnIdentity second = identity(nextFixtureId(), 9);
    UUID commandIdempotency = UUID.randomUUID();

    Long firstEntryId =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              var commandPayload =
                  new UserMessageCommandPayload(AgentMessage.user("hello"), first, null, null);
              tx.commands()
                  .insert(
                      List.of(
                          new ThreadCommand(
                              baseline.threadId(),
                              1,
                              commandPayload,
                              commandIdempotency,
                              ThreadCommandPayloadJsonCodec.requestHash(commandPayload),
                              null,
                              null,
                              null,
                              T1,
                              null)));
              Long e1 = tx.nextId();
              Long u1 = tx.nextId();
              Long asst1 = tx.nextId();
              Long end1 = tx.nextId();
              Long e2 = tx.nextId();
              Long u2 = tx.nextId();
              Long asst2 = tx.nextId();
              Long end2 = tx.nextId();
              Long e3 = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          e1,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          TurnStartPayload.execution(
                              TurnStartReason.INPUT, settings(first), baseline.threadId(), first),
                          T1));
              tx.entries()
                  .insert(new Entry(u1, baseline.sessionId(), e1, userMessagePayload(), T1));
              tx.entries()
                  .insert(new Entry(asst1, baseline.sessionId(), u1, assistantPayload(), T1));
              tx.entries()
                  .insert(
                      new Entry(
                          end1,
                          baseline.sessionId(),
                          asst1,
                          new TurnEndPayload(e1, TurnEndOutcome.COMPLETED, true, null),
                          T1));
              tx.entries()
                  .insert(
                      new Entry(
                          e2,
                          baseline.sessionId(),
                          end1,
                          TurnStartPayload.execution(
                              TurnStartReason.CONTINUATION,
                              settings(second),
                              baseline.threadId(),
                              second),
                          T2));
              tx.entries()
                  .insert(new Entry(asst2, baseline.sessionId(), e2, assistantPayload(), T2));
              tx.entries()
                  .insert(
                      new Entry(
                          end2,
                          baseline.sessionId(),
                          asst2,
                          new TurnEndPayload(e2, TurnEndOutcome.COMPLETED, true, null),
                          T2));
              // Re-referencing the same control target on another Entry reuses the same row.
              tx.entries()
                  .insert(
                      new Entry(
                          e3,
                          baseline.sessionId(),
                          end2,
                          TurnStartPayload.execution(
                              TurnStartReason.CONTINUATION,
                              settings(first),
                              baseline.threadId(),
                              first),
                          T2));
              return e1;
            });

    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    assertEquals(
        first.controlId().toString(),
        jdbc.queryForObject(
            "select payload ->> 'identity' from harness_entry where id = ?",
            String.class,
            firstEntryId));
    String entryJson =
        jdbc.queryForObject(
            "select payload::text from harness_entry where id = ?", String.class, firstEntryId);
    assertFalse(entryJson.contains(first.actorId().toString()));
    assertFalse(entryJson.contains("delegationPath"));
    String commandJson =
        jdbc.queryForObject(
            "select payload::text from harness_thread_command where thread_id = ? and sequence = 1",
            String.class,
            baseline.threadId());
    assertFalse(commandJson.contains(first.actorId().toString()));
    assertEquals(
        2,
        jdbc.queryForObject(
            "select count(*) from harness_control_authorization where session_id = ?",
            Integer.class,
            baseline.sessionId()));

    Long lastEntryId =
        jdbc.queryForObject(
            "select id from harness_entry where session_id = ? and kind = 'TURN_START' order by sequence desc limit 1",
            Long.class,
            baseline.sessionId());
    snapshotReads.set(0);
    List<TurnIdentity> identities =
        store.transaction(
            tx ->
                tx.entries().loadPath(lastEntryId).entries().stream()
                    .map(Entry::payload)
                    .filter(TurnStartPayload.class::isInstance)
                    .map(TurnStartPayload.class::cast)
                    .map(TurnStartPayload::identity)
                    .toList());
    assertEquals(List.of(first, second, first), identities);
    assertEquals(
        1, snapshotReads.get(), "cold path read resolves all snapshots in one batch query");

    snapshotReads.set(0);
    TurnIdentity commandIdentity =
        store.transaction(
            tx ->
                ((UserMessageCommandPayload)
                        tx.commands().find(baseline.threadId(), 1).orElseThrow().payload())
                    .identity());
    assertEquals(first, commandIdentity);
    assertEquals(1, snapshotReads.get(), "command read resolves its snapshot in one batch query");
  }

  @Test
  void rollbackAndConflictingReuseRollBackAtomicallyAndMissingSnapshotFailsClosed() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var baseline = seedThreadBaseline(store);
    TurnIdentity original = identity(nextFixtureId(), 3);
    Long entryId =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              var cmdPayload =
                  new UserMessageCommandPayload(AgentMessage.user("queued"), original, null, null);
              tx.commands()
                  .insert(
                      List.of(
                          new ThreadCommand(
                              baseline.threadId(),
                              1,
                              cmdPayload,
                              UUID.randomUUID(),
                              ThreadCommandPayloadJsonCodec.requestHash(cmdPayload),
                              null,
                              null,
                              null,
                              T1,
                              null)));
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          TurnStartPayload.execution(
                              TurnStartReason.INPUT,
                              settings(original),
                              baseline.threadId(),
                              original),
                          T1));
              return id;
            });

    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  var extraPayload =
                      new UserMessageCommandPayload(
                          AgentMessage.user("rollback"), original, null, null);
                  tx.commands()
                      .insert(
                          List.of(
                              new ThreadCommand(
                                  baseline.threadId(),
                                  2,
                                  extraPayload,
                                  UUID.randomUUID(),
                                  ThreadCommandPayloadJsonCodec.requestHash(extraPayload),
                                  null,
                                  null,
                                  null,
                                  T2,
                                  null)));
                  throw new IllegalStateException("abort admission");
                }));
    assertEquals(
        1,
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
            .queryForObject("select count(*) from harness_control_authorization", Integer.class));
    assertEquals(
        Integer.valueOf(1),
        store.transaction(tx -> tx.commands().listQueued(baseline.threadId()).size()));

    TurnIdentity conflicting =
        new TurnIdentity(
            original.controlId(),
            original.actorId(),
            nextFixtureId(),
            original.agent(),
            original.placement(),
            original.delegationPath(),
            original.authorizationEpoch());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  var conflictingPayload =
                      new UserMessageCommandPayload(
                          AgentMessage.user("conflict"), conflicting, null, null);
                  tx.commands()
                      .insert(
                          List.of(
                              new ThreadCommand(
                                  baseline.threadId(),
                                  3,
                                  conflictingPayload,
                                  UUID.randomUUID(),
                                  ThreadCommandPayloadJsonCodec.requestHash(conflictingPayload),
                                  null,
                                  null,
                                  null,
                                  T2,
                                  null)));
                  return null;
                }));

    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "delete from harness_control_authorization where control_id = ?", original.controlId());
    assertThrows(
        IllegalStateException.class, () -> store.readSnapshot(tx -> tx.entries().find(entryId)));
    assertThrows(
        IllegalStateException.class,
        () -> store.readSnapshot(tx -> tx.commands().find(baseline.threadId(), 1)));
  }

  @Test
  void forkStripsReferencesAndDeepDeleteCleansSourceSnapshots() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var baseline = seedTurnBaseline(store);
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          Long input = tx.nextId();
          Long answer = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      input, thread.sessionId(), thread.headEntryId(), userMessagePayload(), T1));
          tx.entries().insert(new Entry(answer, thread.sessionId(), input, assistantPayload(), T2));
          tx.threads().update(thread.advanceHead(answer, T2));
          return null;
        });
    runtime.stopRoot(baseline.threadId());
    Long cut = runtime.findThreadState(baseline.threadId()).orElseThrow().headEntryId();
    TurnIdentity original =
        store.readSnapshot(
            tx ->
                tx.entries().loadPath(cut).entries().stream()
                    .map(Entry::payload)
                    .filter(TurnStartPayload.class::isInstance)
                    .map(TurnStartPayload.class::cast)
                    .map(TurnStartPayload::identity)
                    .findFirst()
                    .orElseThrow());

    assertEquals(
        1,
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
            .queryForObject(
                "select count(*) from harness_control_authorization where control_id = ?",
                Integer.class,
                original.controlId()));
    var fork =
        runtime.createForkedSession(
            nextFixtureId(),
            nextFixtureId(),
            "fork",
            baseline.threadId(),
            cut,
            id -> {},
            (id, entries) -> {});
    List<Entry> forkEntries =
        store.transaction(tx -> tx.entries().loadPath(fork.headEntryId()).entries());
    assertTrue(
        forkEntries.stream()
            .filter(e -> e.payload() instanceof TurnStartPayload)
            .allMatch(e -> ((TurnStartPayload) e.payload()).identity() == null));

    runtime.deleteBranch(baseline.sessionId(), baseline.threadId(), ids -> {}, ids -> {});
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from harness_control_authorization where session_id = ?",
            Integer.class,
            baseline.sessionId()));
    assertTrue(store.readSnapshot(tx -> tx.sessions().find(baseline.sessionId())).isEmpty());
    assertTrue(store.readSnapshot(tx -> tx.sessions().find(fork.sessionId())).isPresent());
    assertEquals(
        forkEntries.size(),
        store.readSnapshot(tx -> tx.entries().loadPath(fork.headEntryId()).entries()).size());
  }

  @Test
  void crossSessionAndUnrelatedRootBorrowFailOnWriteAndTamperedRefsFailOnRead() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var firstBaseline = seedThreadBaseline(store);
    var secondBaseline = seedThreadBaseline(store);
    TurnIdentity original = identity(nextFixtureId(), 11);
    UUID firstCmdIdempotency = UUID.randomUUID();

    store.transaction(
        tx -> {
          tx.threads().lock(firstBaseline.threadId());
          var payload =
              new UserMessageCommandPayload(AgentMessage.user("owner"), original, null, null);
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          firstBaseline.threadId(),
                          1,
                          payload,
                          firstCmdIdempotency,
                          ThreadCommandPayloadJsonCodec.requestHash(payload),
                          null,
                          null,
                          null,
                          T1,
                          null)));
          return null;
        });

    // Another Session cannot borrow the identical TurnIdentity for a new command.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(secondBaseline.threadId());
                  var borrowed =
                      new UserMessageCommandPayload(
                          AgentMessage.user("borrow"), original, null, null);
                  tx.commands()
                      .insert(
                          List.of(
                              new ThreadCommand(
                                  secondBaseline.threadId(),
                                  1,
                                  borrowed,
                                  UUID.randomUUID(),
                                  ThreadCommandPayloadJsonCodec.requestHash(borrowed),
                                  null,
                                  null,
                                  null,
                                  T2,
                                  null)));
                  return null;
                }));
    assertEquals(
        Integer.valueOf(0),
        store.transaction(tx -> tx.commands().listQueued(secondBaseline.threadId()).size()));

    // Same Session but an unrelated execution root cannot borrow it either.
    Long unrelatedId = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  StoreTestSupport.siblingRoot(
                      unrelatedId,
                      firstBaseline.sessionId(),
                      firstBaseline.rootEntryId(),
                      "unrelated"));
          return null;
        });
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(unrelatedId);
                  var borrowed =
                      new UserMessageCommandPayload(
                          AgentMessage.user("root-borrow"), original, null, null);
                  tx.commands()
                      .insert(
                          List.of(
                              new ThreadCommand(
                                  unrelatedId,
                                  1,
                                  borrowed,
                                  UUID.randomUUID(),
                                  ThreadCommandPayloadJsonCodec.requestHash(borrowed),
                                  null,
                                  null,
                                  null,
                                  T2,
                                  null)));
                  return null;
                }));

    // Persist a legitimate snapshot in the second Session, then tamper the first command's ref to
    // it.
    TurnIdentity secondIdentity = identity(nextFixtureId(), 12);
    store.transaction(
        tx -> {
          tx.threads().lock(secondBaseline.threadId());
          var secondPayload =
              new UserMessageCommandPayload(
                  AgentMessage.user("second"), secondIdentity, null, null);
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          secondBaseline.threadId(),
                          1,
                          secondPayload,
                          UUID.randomUUID(),
                          ThreadCommandPayloadJsonCodec.requestHash(secondPayload),
                          null,
                          null,
                          null,
                          T1,
                          null)));
          return null;
        });
    jdbc.update(
        "update harness_thread_command set payload = jsonb_set(payload, '{identity}', to_jsonb(?::text)) where thread_id = ? and sequence = 1",
        secondIdentity.controlId().toString(),
        firstBaseline.threadId());
    assertThrows(
        IllegalStateException.class,
        () -> store.readSnapshot(tx -> tx.commands().find(firstBaseline.threadId(), 1)));

    // Pointing at an unknown control target fails closed as well.
    jdbc.update(
        "update harness_thread_command set payload = jsonb_set(payload, '{identity}', to_jsonb(?::text)) where thread_id = ? and sequence = 1",
        nextFixtureId().toString(),
        firstBaseline.threadId());
    assertThrows(
        IllegalStateException.class,
        () -> store.readSnapshot(tx -> tx.commands().find(firstBaseline.threadId(), 1)));
  }

  @Test
  void compactionStyleSameRootChildReusesAuthorizationWithoutBorrowingAcrossRoot() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var baseline = seedThreadBaseline(store);
    TurnIdentity inherited = identity(nextFixtureId(), 21);
    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      tx.nextId(),
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      TurnStartPayload.execution(
                          TurnStartReason.INPUT,
                          settings(inherited),
                          baseline.threadId(),
                          inherited),
                      T1));
          return null;
        });

    Long childThread = nextFixtureId();
    Long childHead = nextFixtureId();
    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      childHead,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      new SettingsPayload(settings(inherited), childThread),
                      T2));
          var childState =
              new ThreadState(
                  childThread,
                  baseline.sessionId(),
                  baseline.threadId(),
                  childHead,
                  null,
                  "Compact",
                  baseline.threadId(),
                  null,
                  ThreadKind.COMPACTION,
                  1024,
                  ThreadExecutionControl.RUNNABLE,
                  0L,
                  2L,
                  0L,
                  T2,
                  T2);
          tx.threads().insert(childState);
          var payload = new CustomMessageCommandPayload(AgentMessage.user("compact"), inherited);
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          childThread,
                          1,
                          payload,
                          UUID.randomUUID(),
                          ThreadCommandPayloadJsonCodec.requestHash(payload),
                          null,
                          null,
                          null,
                          T2,
                          null)));
          return null;
        });

    assertEquals(
        inherited,
        store.readSnapshot(
            tx ->
                ((CustomMessageCommandPayload)
                        tx.commands().find(childThread, 1).orElseThrow().payload())
                    .identity()));
    assertEquals(
        1,
        new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
            .queryForObject("select count(*) from harness_control_authorization", Integer.class));
  }

  @Test
  void historyOnlySnapshotDoesNotAuthorizeALiveOwner() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var baseline = seedThreadBaseline(store);
    Long head = appendClosedInputTurn(store, baseline);
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    assertEquals(
        1,
        jdbc.update(
            "update harness_control_authorization set updated_at = current_timestamp, history_thread_id = thread_id, thread_id = null where thread_id = ?",
            baseline.threadId()));
    assertThrows(
        IllegalStateException.class, () -> store.readSnapshot(tx -> tx.entries().loadPath(head)));
  }

  @Test
  void forgedControlRowsViolateAccountOrOriginThreadForeignKeys() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var baseline = seedThreadBaseline(store);
    TurnIdentity seedIdentity = identity(nextFixtureId(), 31);
    store.transaction(
        tx -> {
          var payload =
              new UserMessageCommandPayload(AgentMessage.user("seed"), seedIdentity, null, null);
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          baseline.threadId(),
                          1,
                          payload,
                          UUID.randomUUID(),
                          ThreadCommandPayloadJsonCodec.requestHash(payload),
                          null,
                          null,
                          null,
                          T1,
                          null)));
          return null;
        });
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    Long knownUser =
        jdbc.queryForObject(
            "select actor_id from harness_control_authorization limit 1", Long.class);
    String insertSql =
        "insert into harness_control_authorization (control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id, delegation_path, authorization_epoch) "
            + "values (?, ?, ?, ?, ?, ?, ?, 'builtin', '{}'::bigint[], 0)";

    // Nonexistent account rejected by actor_id FK.
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                insertSql,
                nextFixtureId(),
                baseline.sessionId(),
                baseline.threadId(),
                nextFixtureId(),
                nextFixtureId(),
                nextFixtureId(),
                knownUser));

    // Valid accounts but nonexistent (session_id, thread_id) rejected by deferred FK at commit.
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                insertSql,
                nextFixtureId(),
                baseline.sessionId(),
                nextFixtureId(),
                knownUser,
                nextFixtureId(),
                nextFixtureId(),
                knownUser));
  }

  private static BranchSettings settings(TurnIdentity identity) {
    return new BranchSettings(identity.agent().agentId(), null);
  }

  private static TurnIdentity identity(Long controlId, long epoch) {
    TurnIdentity identity =
        new TurnIdentity(
            controlId,
            nextFixtureId(),
            nextFixtureId(),
            new TurnIdentity.AgentRef(branchSettings().agentId(), nextFixtureId(), "builtin"),
            new TurnIdentity.Placement(nextFixtureId(), nextFixtureId(), "/work/" + epoch),
            List.of(nextFixtureId(), nextFixtureId()),
            epoch);
    PostgresqlHarnessStoreFixture.seedAccounts(identity);
    return identity;
  }
}
