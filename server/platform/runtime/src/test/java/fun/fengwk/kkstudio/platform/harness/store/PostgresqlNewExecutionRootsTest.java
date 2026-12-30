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
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class PostgresqlNewExecutionRootsTest {

  private static final Long ACTOR = TestIds.id(10000L + 1);

  private HarnessStore store;
  private HarnessRuntime runtime;
  private JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        "insert into user_account (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
        ACTOR);
    jdbc.execute(
        "create table test_session_placement (session_id bigint primary key references harness_session(id))");
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, sessionId, path, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
  }

  /** The session FK placement and the accepted opening Work join the caller's outer transaction. */
  @Test
  void createSessionRollsBackPlacementAndOpeningTurnWithOuterTransaction() {
    Long sessionId = TestIds.id(30000L + 1);
    Long threadId = TestIds.id(30000L + 2);
    var opening = opening(TestIds.key(30000L + 3), "opening session");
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
    Long firstStart = TestIds.id(90000L + 1);
    Long firstEnd = TestIds.id(90000L + 2);
    Long secondStart = TestIds.id(90000L + 3);
    Long secondEnd = TestIds.id(90000L + 4);
    seedClosedTurns(
        source.sessionId(),
        source.threadId(),
        source.rootEntryId(),
        firstStart,
        firstEnd,
        secondStart,
        secondEnd);

    // The target is numerically lower than the source, exercising canonical acquisition of both
    // tree
    // locks.
    Long targetThreadId = 2L;
    var currentHeadReceipt =
        runtime.createExecutionBranch(
            source.threadId(),
            secondEnd,
            null,
            TestIds.id(1),
            "current-head",
            opening(TestIds.key(30000L + 5), "current-head branch"),
            AcceptancePreflight.IDENTITY);
    assertEquals(TestIds.id(1), currentHeadReceipt.threadId());

    var opening = opening(TestIds.key(30000L + 4), "opening branch");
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
    Long firstStart = TestIds.id(190000L + 1);
    Long firstEnd = TestIds.id(190000L + 2);
    Long secondStart = TestIds.id(190000L + 3);
    Long secondEnd = TestIds.id(190000L + 4);
    seedClosedTurns(
        source.sessionId(),
        source.threadId(),
        source.rootEntryId(),
        firstStart,
        firstEnd,
        secondStart,
        secondEnd);
    Long targetThread = TestIds.id(190000L + 5);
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
    var before = store.transaction(tx -> tx.threads().find(targetThread).orElseThrow());
    assertEquals(firstEnd, before.headEntryId());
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
    var unchanged = store.transaction(tx -> tx.threads().find(targetThread).orElseThrow());
    assertEquals(firstEnd, unchanged.headEntryId());
    assertEquals(before.nextCommandSequence(), unchanged.nextCommandSequence());
  }

  private void seedClosedTurns(
      Long sessionId,
      Long threadId,
      Long rootEntryId,
      Long firstStart,
      Long firstEnd,
      Long secondStart,
      Long secondEnd) {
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
      HarnessStore.Transaction tx, Long session, Long start, Long end, Instant now) {
    Long user = tx.nextId();
    Long answer = tx.nextId();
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
                new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null),
                now));
  }

  private static OpeningTurn opening(UUID key, String text) {
    var agent = new TurnIdentity.AgentRef(TestIds.id(40000L + 1), ACTOR, "builtin");
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new OpeningTurn(
        ACTOR,
        key,
        null,
        message,
        agent,
        new TurnIdentity.Placement(TestIds.id(40002), TestIds.id(998), "/test"),
        TestIds.id(999));
  }

  private int count(String sql, Long id) {
    return jdbc.queryForObject(sql, Integer.class, id);
  }
}
