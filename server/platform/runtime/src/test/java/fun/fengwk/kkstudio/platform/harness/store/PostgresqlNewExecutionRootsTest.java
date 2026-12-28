package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class PostgresqlNewExecutionRootsTest {

  private static final UUID ACTOR = new UUID(1, 1);

  private HarnessStore store;
  private HarnessRuntime runtime;
  private JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
        ACTOR);
    jdbc.execute(
        "create table test_session_placement (session_id uuid primary key references harness_session(id))");
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, sessionId, path, prep, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
  }

  /** The session FK placement and the accepted opening Work join the caller's outer transaction. */
  @Test
  void createSessionRollsBackPlacementAndOpeningTurnWithOuterTransaction() {
    UUID sessionId = new UUID(3, 1);
    UUID threadId = new UUID(3, 2);
    var opening = opening(new UUID(3, 3), "opening session");
    var outer =
        new TransactionTemplate(
            new DataSourceTransactionManager(PostgresqlHarnessStoreFixture.dataSource()));

    assertThrows(
        IllegalStateException.class,
        () ->
            outer.execute(
                status -> {
                  var receipt =
                      runtime.createSession(
                          sessionId,
                          threadId,
                          "new session",
                          branchSettings(),
                          opening,
                          id -> jdbc.update("insert into test_session_placement values (?)", id),
                          AcceptancePreflight.IDENTITY);
                  assertTrue(receipt.isPresent());
                  assertEquals(
                      1,
                      count(
                          "select count(*) from test_session_placement where session_id = ?",
                          sessionId));
                  assertEquals(
                      1,
                      count(
                          "select count(*) from harness_thread_command where thread_id = ?",
                          threadId));
                  assertEquals(
                      1,
                      count(
                          "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
                          threadId));
                  throw new IllegalStateException("rollback after complete root creation");
                }));

    assertEquals(0, count("select count(*) from harness_session where id = ?", sessionId));
    assertEquals(
        0, count("select count(*) from test_session_placement where session_id = ?", sessionId));
    assertEquals(0, count("select count(*) from harness_entry where session_id = ?", sessionId));
    assertEquals(0, count("select count(*) from harness_thread where id = ?", threadId));
    assertEquals(
        0, count("select count(*) from harness_thread_command where thread_id = ?", threadId));
    assertEquals(
        0,
        count(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            threadId));

    var placementCalls = new AtomicInteger();
    var preflightCalls = new AtomicInteger();
    AcceptancePreflight preflight =
        (session, input) -> {
          preflightCalls.incrementAndGet();
          return input;
        };
    var created =
        runtime.createSession(
            sessionId,
            threadId,
            "new session",
            branchSettings(),
            opening,
            id -> {
              placementCalls.incrementAndGet();
              jdbc.update("insert into test_session_placement values (?)", id);
            },
            preflight);
    var replay =
        runtime.createSession(
            sessionId,
            threadId,
            "new session",
            branchSettings(),
            opening,
            id -> {
              throw new AssertionError("creation replay must not insert placement");
            },
            (session, input) -> {
              throw new AssertionError("creation replay must not run preflight");
            });
    assertEquals(created, replay);
    assertEquals(1, placementCalls.get());
    assertEquals(1, preflightCalls.get());
  }

  /** Historical TURN_END cuts are accepted, stale head CAS is exact, and replay skips preflight. */
  @Test
  void createExecutionBranchChecksHeadAndReplaysHistoricalTurnEnd() {
    var source = seedThreadBaseline(store);
    UUID firstStart = new UUID(9, 1);
    UUID firstEnd = new UUID(9, 2);
    UUID secondStart = new UUID(9, 3);
    UUID secondEnd = new UUID(9, 4);
    seedClosedTurns(
        source.sessionId(),
        source.threadId(),
        source.rootEntryId(),
        firstStart,
        firstEnd,
        secondStart,
        secondEnd);

    // The target is bytewise lower than the source, exercising canonical acquisition of both tree
    // locks.
    UUID targetThreadId = new UUID(0, 0);
    var currentHeadReceipt =
        runtime.createExecutionBranch(
            source.threadId(),
            secondEnd,
            null,
            new UUID(0, 1),
            "current-head",
            opening(new UUID(3, 5), "current-head branch"),
            AcceptancePreflight.IDENTITY);
    assertEquals(new UUID(0, 1), currentHeadReceipt.threadId());

    var opening = opening(new UUID(3, 4), "opening branch");
    var preflightCalls = new AtomicInteger();
    AcceptancePreflight preflight =
        (session, input) -> {
          preflightCalls.incrementAndGet();
          return input;
        };

    var stale =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createExecutionBranch(
                    source.threadId(),
                    firstEnd,
                    null,
                    targetThreadId,
                    "stale",
                    opening,
                    AcceptancePreflight.IDENTITY));
    assertEquals("TURN_HEAD_CHANGED", stale.reason());

    TurnReceipt receipt =
        runtime.createExecutionBranch(
            source.threadId(), null, firstEnd, targetThreadId, "historical", opening, preflight);
    TurnReceipt replay =
        runtime.createExecutionBranch(
            source.threadId(),
            null,
            firstEnd,
            targetThreadId,
            "historical",
            opening,
            (session, input) -> {
              throw new AssertionError("creation replay must not run preflight");
            });

    assertNotNull(receipt);
    assertEquals(targetThreadId, receipt.threadId());
    assertEquals(receipt, replay);
    assertEquals(1, preflightCalls.get());
    assertEquals(
        firstEnd,
        store.transaction(tx -> tx.threads().find(targetThreadId).orElseThrow().headEntryId()));
  }

  @Test
  void branchReplayWithoutOriginalCommandRejectsInsteadOfUsingCurrentHead() {
    var source = seedThreadBaseline(store);
    UUID firstStart = new UUID(19, 1);
    UUID firstEnd = new UUID(19, 2);
    UUID secondStart = new UUID(19, 3);
    UUID secondEnd = new UUID(19, 4);
    seedClosedTurns(
        source.sessionId(),
        source.threadId(),
        source.rootEntryId(),
        firstStart,
        firstEnd,
        secondStart,
        secondEnd);
    UUID targetThread = new UUID(19, 5);
    UUID key = new UUID(19, 6);
    var opening = opening(key, "historical branch");
    runtime.createExecutionBranch(
        source.threadId(),
        null,
        firstEnd,
        targetThread,
        "historical",
        opening,
        AcceptancePreflight.IDENTITY);

    // Simulate a durable root whose command was never successfully retained.
    assertEquals(
        1, jdbc.update("delete from harness_thread_command where thread_id = ?", targetThread));
    DomainException failure =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createExecutionBranch(
                    source.threadId(),
                    null,
                    firstEnd,
                    targetThread,
                    "historical",
                    opening,
                    AcceptancePreflight.IDENTITY));

    assertEquals("IDEMPOTENCY_KEY_REUSED", failure.reason());
    var before = store.transaction(tx -> tx.threads().find(targetThread).orElseThrow());
    var unchanged = store.transaction(tx -> tx.threads().find(targetThread).orElseThrow());
    assertEquals(firstEnd, unchanged.headEntryId());
    assertEquals(before.nextCommandSequence(), unchanged.nextCommandSequence());
  }

  private void seedClosedTurns(
      UUID sessionId,
      UUID threadId,
      UUID rootEntryId,
      UUID firstStart,
      UUID firstEnd,
      UUID secondStart,
      UUID secondEnd) {
    store.transaction(
        tx -> {
          Instant now = tx.now();
          tx.entries()
              .insert(
                  new Entry(
                      firstStart, sessionId, rootEntryId, resolvedTurnStartPayload(threadId), now));
          insertTurnResult(tx, sessionId, firstStart, firstEnd, now);
          tx.entries()
              .insert(
                  new Entry(
                      secondStart, sessionId, firstEnd, resolvedTurnStartPayload(threadId), now));
          insertTurnResult(tx, sessionId, secondStart, secondEnd, now);
          tx.threads()
              .update(tx.threads().lock(threadId).orElseThrow().advanceHead(secondEnd, now));
          return null;
        });
  }

  private static void insertTurnResult(
      HarnessStore.Transaction tx, UUID session, UUID start, UUID end, Instant now) {
    UUID user = tx.nextId();
    UUID answer = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                user,
                session,
                start,
                new MessagePayload(AgentMessage.user("question"), null, null),
                now));
    tx.entries().insert(new Entry(answer, session, user, assistantPayload(), now));
    tx.entries()
        .insert(
            new Entry(
                end,
                session,
                answer,
                new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null, null),
                now));
  }

  private static OpeningTurn opening(UUID key, String text) {
    var agent = new TurnIdentity.AgentRef(new UUID(4, 1), ACTOR, "builtin");
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new OpeningTurn(
        ACTOR,
        key,
        null,
        message,
        agent,
        new TurnIdentity.Placement(new UUID(4, 2), new UUID(0L, 998L), "/test"),
        new UUID(0L, 999L));
  }

  private int count(String sql, UUID id) {
    return jdbc.queryForObject(sql, Integer.class, id);
  }
}
