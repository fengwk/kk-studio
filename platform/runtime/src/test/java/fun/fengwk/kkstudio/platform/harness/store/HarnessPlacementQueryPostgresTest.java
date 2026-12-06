package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.EnvironmentWorkFreshness;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

class HarnessPlacementQueryPostgresTest {
  private JdbcTemplate jdbc;
  private HarnessPlacementQuery query;

  @BeforeEach
  void setUp() {
    PostgresqlHarnessStoreFixture.reset();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    query = new HarnessPlacementQuery(JdbcClient.create(jdbc));
  }

  /** A cross-session descendant uses the actual root; an invalid root link cannot prove access. */
  @Test
  void resolvesCanonicalRootsAndRecognizesOnlyPurePluginSessions() {
    UUID pluginSession = session();
    UUID childSession = session();
    UUID mixedSession = session();
    UUID orphanSession = session();
    UUID pluginRoot = thread(pluginSession, "plugin-root", null, null, ThreadKind.PLUGIN_TASK);
    UUID child = thread(childSession, "child", pluginRoot, pluginRoot, ThreadKind.SUBAGENT);
    thread(mixedSession, "plugin-root", null, null, ThreadKind.PLUGIN_TASK);
    thread(mixedSession, "other-root", null, null, ThreadKind.USER);
    UUID invalid = thread(orphanSession, "invalid", null, child, ThreadKind.SUBAGENT);
    UUID missing = UUID.randomUUID();

    assertEquals(
        List.of(new ThreadRoot(child, pluginRoot, pluginSession, ThreadKind.PLUGIN_TASK)),
        query.threadRoots(List.of(child, invalid, missing)));
    assertTrue(query.isPluginTaskSession(pluginSession));
    assertFalse(query.isPluginTaskSession(mixedSession));
    assertFalse(query.isPluginTaskSession(childSession));
    assertFalse(query.isPluginTaskSession(orphanSession));
    assertFalse(query.isPluginTaskSession(missing));
  }

  /**
   * Recent Actor Threads derive attribution from the immutable turn identity and accepted queue.
   */
  @Test
  void listsRecentRootsByTurnIdentityAndAcceptedQueue() {
    UUID actor = UUID.randomUUID();
    UUID otherActor = UUID.randomUUID();
    UUID started = thread(session(), "started", null, null, ThreadKind.USER);
    UUID queued = thread(session(), "queued", null, null, ThreadKind.USER);
    UUID unrelated = thread(session(), "unrelated", null, null, ThreadKind.USER);
    UUID child = thread(session(), "child", started, started, ThreadKind.SUBAGENT);
    UUID turnStart = UUID.randomUUID();
    jdbc.update(
        """
        insert into harness_entry (id, session_id, parent_entry_id, entry_type, payload, created_at)
        select ?, session_id, head_entry_id, 'TURN_START',
          jsonb_build_object('ownerThreadId', cast(? as text), 'identity', jsonb_build_object('actorId', cast(? as text))), now()
        from harness_thread where id = ?
        """,
        turnStart,
        started,
        actor,
        started);
    jdbc.update(
        """
        insert into harness_thread_command
          (thread_id, sequence, command_type, submitted_by, payload, idempotency_key, request_hash, created_at)
        values (?, 1, 'USER_MESSAGE', null, jsonb_build_object('identity', jsonb_build_object('actorId', cast(? as text))), ?, repeat('a', 64), now())
        """,
        queued,
        actor,
        UUID.randomUUID());
    jdbc.update(
        """
        insert into harness_entry (id, session_id, parent_entry_id, entry_type, payload, created_at)
        select ?, session_id, head_entry_id, 'TURN_START',
          jsonb_build_object('ownerThreadId', cast(? as text), 'identity', jsonb_build_object('actorId', cast(? as text))), now()
        from harness_thread where id = ?
        """,
        UUID.randomUUID(),
        unrelated,
        otherActor,
        unrelated);

    assertEquals(
        Set.of(started, queued),
        new HashSet<>(
            query.recentActorThreads(actor, 10).stream()
                .map(HarnessPlacementQuery.ActorThread::id)
                .toList()));
    assertTrue(query.recentActorThreads(actor, 1).size() <= 1);
    assertFalse(
        query.recentActorThreads(actor, 10).stream()
            .anyMatch(row -> row.id().equals(child) || row.id().equals(unrelated)));
  }

  /**
   * Future and leased Work contributes to its canonical root/environment scope, with strict keyset
   * paging.
   */
  @Test
  void groupsFreshnessByRootAndEnvironmentAndPagesWithNullablePredicates() {
    UUID rootA = thread(session(), "root-a", null, null, ThreadKind.USER);
    UUID child = thread(session(), "child", rootA, rootA, ThreadKind.SUBAGENT);
    UUID rootB = thread(session(), "root-b", null, null, ThreadKind.USER);
    UUID envA = environment(1);
    UUID envB = environment(2);
    Instant now =
        jdbc.queryForObject("select transaction_timestamp()", Timestamp.class)
            .toInstant()
            .truncatedTo(ChronoUnit.MILLIS);
    Instant lease = now.plusSeconds(120);
    Instant future = now.plusSeconds(600);

    work(child, envA, now.minusSeconds(1), lease);
    work(rootA, envA, now.plusSeconds(400), null);
    work(rootA, envB, future, null);
    work(rootB, envA, future, null);

    var first = new EnvironmentWorkFreshness(rootA, envA, lease);
    var second = new EnvironmentWorkFreshness(rootA, envB, future);
    var other = new EnvironmentWorkFreshness(rootB, envA, future);
    var all = query.environmentWorkFreshness(null, null, 10);
    assertEquals(3, all.size());
    assertTrue(all.containsAll(List.of(first, second, other)));
    assertEquals(List.of(first), query.environmentWorkFreshness(rootA, null, 1));
    assertEquals(List.of(second), query.environmentWorkFreshness(rootA, first, 10));
    assertEquals(
        all.subList(1, all.size()), query.environmentWorkFreshness(null, all.getFirst(), 10));
  }

  private UUID session() {
    UUID id = UUID.randomUUID();
    jdbc.update("insert into harness_session (id, name, created_at) values (?, 'Test', now())", id);
    jdbc.update(
        """
        insert into harness_entry (id, session_id, entry_type, payload, created_at)
        values (?, ?, 'ROOT', '{}'::jsonb, now())
        """,
        id,
        id);
    return id;
  }

  private UUID thread(UUID sessionId, String name, UUID parent, UUID root, ThreadKind kind) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        insert into harness_thread (id, session_id, parent_thread_id, head_entry_id,
            creation_request_hash, name, root_thread_id, kind, constraints, execution_control,
            next_command_sequence, version, created_at, updated_at)
        values (?, ?, ?, ?, repeat('a', 64), ?, ?, ?, '{}'::jsonb, 'RUNNABLE', 1, 0, now(), now())
        """,
        id,
        sessionId,
        parent,
        sessionId,
        name,
        root == null ? id : root,
        kind.name());
    return id;
  }

  private UUID environment(int index) {
    UUID id = new UUID(0L, index);
    UUID ownerId = EnvironmentTestFixtures.insertOwner(jdbc);
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, daemon_config)
        values (?, ?, ?, ?, '{}'::jsonb)
        """,
        id,
        ownerId,
        "environment-" + index,
        Integer.toString(index).repeat(64));
    return id;
  }

  private void work(UUID threadId, UUID environmentId, Instant availableAt, Instant leaseUntil) {
    UUID assistant = UUID.randomUUID();
    UUID invocation = UUID.randomUUID();
    jdbc.update(
        """
        insert into harness_entry (id, session_id, parent_entry_id, entry_type, payload, created_at)
        select ?, session_id, head_entry_id, 'MESSAGE', '{}'::jsonb, now()
        from harness_thread where id = ?
        """,
        assistant,
        threadId);
    jdbc.update(
        """
        insert into harness_tool_invocation (id, thread_id, turn_start_entry_id, assistant_entry_id,
            call_index, call, status, attempt, created_at, updated_at)
        select ?, id, head_entry_id, ?, 0, '{}'::jsonb, 'READY', 0, now(), now()
        from harness_thread where id = ?
        """,
        invocation,
        assistant,
        threadId);
    jdbc.update(
        """
        insert into durable_work (target_type, target_id, available_at, wake_version, lease_token,
            lease_until, required_environment_id) values ('TOOL', ?, ?, 1, ?, ?, ?)
        """,
        invocation,
        Timestamp.from(availableAt),
        leaseUntil == null ? null : UUID.randomUUID(),
        leaseUntil == null ? null : Timestamp.from(leaseUntil),
        environmentId);
  }
}
