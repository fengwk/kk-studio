package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.command;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.runtime.store.testing.HarnessStoreCommandContract;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;

class PostgresqlCommandTest extends HarnessStoreCommandContract {

  @Override
  protected HarnessStore createStore() {
    return PostgresqlHarnessStoreFixture.resetAndCreate();
  }

  @Test
  void commandKeyKindScopesReplayAndUniqueness() {
    HarnessStore store = createStore();
    Long threadId = seedThreadBaseline(store).threadId();
    var key = TestIds.key(101);
    var external = command(threadId, 1, key);
    var queued = command(threadId, 2, key);
    var internal =
        new ThreadCommand(
            threadId,
            queued.sequence(),
            queued.type(),
            queued.payload(),
            key,
            queued.requestHash(),
            null,
            null,
            null,
            queued.createdAt(),
            null,
            CommandKeyKind.SCHEDULE);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(threadId);
          tx.commands().insert(List.of(external, internal));
          assertEquals(external, tx.commands().findByIdempotencyKey(threadId, key).orElseThrow());
          assertEquals(
              internal,
              tx.commands()
                  .findByIdempotencyKey(threadId, CommandKeyKind.SCHEDULE, key)
                  .orElseThrow());
          assertTrue(
              tx.commands()
                  .findByIdempotencyKey(threadId, CommandKeyKind.JOB_RESULT, key)
                  .isEmpty());
          assertThrows(
              IllegalArgumentException.class,
              () -> tx.commands().insert(List.of(command(threadId, 3, key))));
        });
  }

  @Test
  void appliedCommandClearsPayloadColumn() {
    HarnessStore store = createStore();
    Baseline baseline = seedThreadBaseline(store);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          new TurnStartPayload(
                              TurnStartReason.INPUT, branchSettings(), baseline.threadId()),
                          Instant.ofEpochMilli(2000)));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).getFirst();
          tx.commands().update(List.of(queued.markApplied(turnStartEntryId)));
        });
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    assertEquals(
        ThreadCommandType.USER_MESSAGE,
        store.transaction(
            tx ->
                tx.commands()
                    .findByIdempotencyKey(baseline.threadId(), TestIds.key(1))
                    .orElseThrow()
                    .type()));
    assertTrue(
        jdbc.queryForObject(
            "select payload is null from harness_thread_command"
                + " where thread_id = ? and sequence = 1",
            Boolean.class,
            baseline.threadId()));
  }
}
