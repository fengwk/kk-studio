package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;

class PostgresqlThreadYoloMappingTest {

  private static final UUID USER_ID = new UUID(1, 1);

  private HarnessStore store;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into studio_user (id, username, password_hash, role) values (?, 'yolo-owner', 'x', 'USER')",
            USER_ID);
  }

  @Test
  void rejectsYoloOwnerOnChildThreadRows() {
    var root = seedThreadBaseline(store);
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());

    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                """
                insert into harness_thread (
                    id, session_id, parent_thread_id, head_entry_id, request_hash, name,
                    root_thread_id, yolo_enabled_by_user_id, kind, max_output_tokens, allow_auto_compaction, execution_control,
                    input_through_sequence, next_command_sequence, version, created_at, updated_at
                ) values (?, ?, ?, ?, repeat('2', 64), 'child', ?, ?, 'SUBAGENT',
                    null, true, 'RUNNABLE', 0, 1, 0, current_timestamp, current_timestamp)
                """,
                new UUID(1, 2),
                root.sessionId(),
                root.threadId(),
                root.rootEntryId(),
                root.threadId(),
                USER_ID));
  }

  @Test
  void insertsAndLoadsYoloEnablerUuid() {
    var root = seedThreadBaseline(store);

    UUID threadId =
        store.transaction(
            tx -> {
              UUID id = tx.nextId();
              var now = tx.now();
              tx.threads()
                  .insert(
                      new ThreadState(
                          id,
                          root.sessionId(),
                          null,
                          root.rootEntryId(),
                          "1".repeat(64),
                          "enabled-root",
                          id,
                          USER_ID,
                          ThreadKind.USER,
                          ThreadConstraints.NONE,
                          ThreadExecutionControl.RUNNABLE,
                          0,
                          1,
                          0,
                          now,
                          now));
              return id;
            });

    var loaded = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
    assertEquals(USER_ID, loaded.yoloEnabledBy());
    assertTrue(loaded.yoloEnabled());
  }

  @Test
  void mapsYoloEnablerToAndFromPostgresql() {
    UUID threadId = seedThreadBaseline(store).threadId();

    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          tx.threads().update(thread.setRootYolo(USER_ID, tx.now()));
          return null;
        });

    var enabled = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
    assertEquals(USER_ID, enabled.yoloEnabledBy());
    assertTrue(enabled.yoloEnabled());

    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          tx.threads().update(thread.setRootYolo(null, tx.now()));
          return null;
        });

    var disabled = store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
    assertNull(disabled.yoloEnabledBy());
    assertFalse(disabled.yoloEnabled());
  }
}
