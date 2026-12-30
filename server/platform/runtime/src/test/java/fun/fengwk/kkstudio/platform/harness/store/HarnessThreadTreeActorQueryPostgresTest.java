package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Verifies frozen environment names used by public tree nodes. */
class HarnessThreadTreeActorQueryPostgresTest {

  private static final Long SESSION_ID = id(1);
  private static final Long THREAD_ID = id(2);
  private static final Long ROOT_ENTRY_ID = id(3);
  private static final Long TURN_START_ID = id(4);
  private static final Long ASSISTANT_ENTRY_ID = id(5);
  private static final Long TURN_ACTOR_ID = id(8);
  private static final Long TURN_AUTH_ID = id(9);

  private JdbcTemplate jdbc;
  private HarnessThreadTreeActorQuery query;

  @BeforeEach
  void setUp() {
    PostgresqlHarnessStoreFixture.reset();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    query = new HarnessThreadTreeActorQuery(JdbcClient.create(jdbc));
    seedThread();
  }

  @Test
  void projectsFrozenLocalEnvironmentFromAuthorizationSnapshot() {
    Long environment = id(80);
    Long agentId = id(81);
    jdbc.update(
        "insert into user_account(id,username,password_hash,role) values (?,'environment-owner','test-hash','USER')",
        TURN_ACTOR_ID);
    jdbc.update(
        "insert into environment(id,owner_user_id,name,config) values (?,?,'archlinux','{}'::jsonb)",
        environment,
        TURN_ACTOR_ID);
    jdbc.update(
        """
        insert into harness_control_authorization (
          control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
          environment_id, environment_owner_id, cwd, delegation_path,
          authorization_epoch)
        values (?, ?, ?, ?, ?, ?, ?, 'local', ?, ?, '/work', '{}'::bigint[], 1)
        """,
        TURN_AUTH_ID,
        SESSION_ID,
        THREAD_ID,
        TURN_ACTOR_ID,
        id(82),
        agentId,
        TURN_ACTOR_ID,
        environment,
        TURN_ACTOR_ID);
    jdbc.update(
        "update harness_entry set payload=jsonb_set(payload,'{identity}',to_jsonb(cast(? as text))) where id=?",
        TURN_AUTH_ID.toString(),
        TURN_START_ID);
    assertEquals(List.of(environment), query.placementEnvironments(THREAD_ID));
    assertEquals(
        "archlinux", query.agentEnvironmentNames(List.of(THREAD_ID, id(99))).get(THREAD_ID));
    assertEquals(Map.of(THREAD_ID, agentId), query.currentAgentIds(List.of(THREAD_ID)));
    jdbc.update("update environment set name='mi-ubuntu' where id=?", environment);
    assertEquals("mi-ubuntu", query.agentEnvironmentNames(List.of(THREAD_ID)).get(THREAD_ID));
    jdbc.update(
        "update harness_control_authorization set driver_id='builtin' where control_id=?",
        TURN_AUTH_ID);
    assertTrue(query.placementEnvironments(THREAD_ID).isEmpty());
    assertTrue(query.agentEnvironmentNames(List.of(THREAD_ID)).isEmpty());
    assertTrue(query.agentEnvironmentNames(List.of()).isEmpty());
  }

  private void seedThread() {
    Timestamp now = Timestamp.from(Instant.parse("2026-01-01T00:00:00Z"));
    jdbc.update(
        "insert into harness_session(id, title, created_at) values (?, 'session', ?)",
        SESSION_ID,
        now);
    jdbc.update(
        "insert into harness_entry(id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at) "
            + "values (?, ?, null, 'ROOT', '{}'::jsonb, 0, 0, ?)",
        ROOT_ENTRY_ID,
        SESSION_ID,
        now);
    jdbc.update(
        "insert into harness_entry(id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at) "
            + "values (?, ?, ?, 'TURN_START', ?::jsonb, 1, 0, ?)",
        TURN_START_ID,
        SESSION_ID,
        ROOT_ENTRY_ID,
        "{\"reason\":\"INPUT\",\"ownerThreadId\":\""
            + THREAD_ID
            + "\",\"identity\":\""
            + TURN_AUTH_ID
            + "\"}",
        now);
    jdbc.update(
        "insert into harness_entry(id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at) "
            + "values (?, ?, ?, 'MESSAGE', '{}'::jsonb, 1, 0, ?)",
        ASSISTANT_ENTRY_ID,
        SESSION_ID,
        TURN_START_ID,
        now);
    jdbc.update(
        """
        insert into harness_thread(
          id, session_id, parent_thread_id, head_entry_id, request_hash, name,
          root_thread_id, yolo_enabled_by_user_id, kind, max_output_tokens, execution_control,
          input_through_sequence, next_command_sequence, version, created_at, updated_at
        ) values (?, ?, null, ?, repeat('0', 64), 'main', ?, null, 'USER',
                  null,
                  'RUNNABLE', 0, 1, 0, ?, ?)
        """,
        THREAD_ID,
        SESSION_ID,
        ASSISTANT_ENTRY_ID,
        THREAD_ID,
        now,
        now);
  }

  private static Long id(long value) {
    return TestIds.id(value);
  }
}
