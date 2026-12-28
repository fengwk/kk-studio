package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.CommandProgress;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.EnvironmentWorkFreshness;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.OpenTurnRow;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadTitle;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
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
  void resolvesCanonicalRootsAcrossSessions() {
    UUID userSession = session();
    UUID childSession = session();
    UUID orphanSession = session();
    UUID userRoot = thread(userSession, "main", null, null, ThreadKind.USER);
    UUID child = thread(childSession, "child", userRoot, userRoot, ThreadKind.SUBAGENT);
    UUID invalid = thread(orphanSession, "invalid", null, child, ThreadKind.SUBAGENT);
    UUID missing = UUID.randomUUID();

    assertEquals(
        List.of(new ThreadRoot(child, userRoot, userSession, ThreadKind.USER)),
        query.threadRoots(List.of(child, invalid, missing)));
  }

  /**
   * Attribution uses the Actor's own activity, not the Thread's head, submitter, or last writer.
   */
  @Test
  void listsRecentRootsByTurnIdentityAndInputs() {
    UUID actor = UUID.randomUUID();
    UUID otherActor = UUID.randomUUID();
    UUID sharedSession = session();
    UUID started = thread(sharedSession, "started", null, null, ThreadKind.USER);
    UUID branch = thread(sharedSession, "branch", null, null, ThreadKind.USER);
    UUID queued = thread(session(), "queued", null, null, ThreadKind.USER);
    UUID applied = thread(session(), "applied", null, null, ThreadKind.USER);
    UUID cancelled = thread(session(), "cancelled", null, null, ThreadKind.USER);
    UUID unrelated = thread(session(), "unrelated", null, null, ThreadKind.USER);
    UUID child = thread(session(), "child", started, started, ThreadKind.SUBAGENT);
    turnStart(sharedSession, started, actor, 1);
    turnStart(sharedSession, started, otherActor, 9);
    turnStart(sharedSession, branch, actor, 2);
    turnStart(sharedSession, unrelated, actor, 9); // Owner must belong to the same Session.
    turnStart(sessionOf(child), child, actor, 9);
    command(branch, actor, 1, 0, null, false);
    command(queued, actor, 1, 4, null, false);
    UUID appliedStart = turnStart(sessionOf(applied), applied, actor, 3);
    command(applied, actor, 1, 0, appliedStart, false);
    command(cancelled, actor, 1, 8, null, true);
    command(unrelated, otherActor, 1, 9, null, false);

    // Applied commands carry no payload identity, so only queued commands contribute here.
    assertEquals(List.of(queued, applied, branch, started), recentIds(actor, 50));
    assertEquals(List.of(queued), recentIds(actor, 1));
    assertEquals(List.of(), recentIds(UUID.randomUUID(), 50));
  }

  /**
   * Public directory queries select user execution roots, never child Threads or shared-history
   * links.
   */
  @Test
  void pagesOnlyPublicThreadsAndIgnoresInternalChildren() {
    UUID session = session();
    UUID first = new UUID(0, 1);
    UUID second = new UUID(0, 2);
    insertThread(first, session, "main", null, null, ThreadKind.USER);
    insertThread(second, session, "Alternative", null, null, ThreadKind.USER);
    UUID child = thread(session, "Child", first, first, ThreadKind.SUBAGENT);

    assertEquals(List.of(new ThreadTitle(first, "main")), query.publicThreadPage(session, null, 1));
    assertEquals(
        List.of(new ThreadTitle(second, "Alternative")),
        query.publicThreadPage(session, first, 10));
    assertTrue(query.publicThreadPage(session, second, 10).isEmpty());

    var projected = query.threads(List.of(session));
    assertEquals(
        Set.of(first, second),
        new HashSet<>(projected.stream().map(HarnessPlacementQuery.PublicThread::id).toList()));
    assertTrue(projected.stream().noneMatch(item -> item.id().equals(child)));
  }

  /** Truncate after deduplicating roots, ordered by timestamp and then PostgreSQL UUID order. */
  @Test
  void limitsToFiftyDistinctRootsInStableActivityOrder() {
    UUID actor = UUID.randomUUID();
    UUID session = session();
    List<UUID> order = new ArrayList<>();
    for (int i = 53; i > 0; i--) {
      UUID id = new UUID(0, i);
      insertThread(id, session, "thread-" + i, null, null, ThreadKind.USER);
      command(id, actor, 1, i == 53 ? 2 : 1, null, false);
      order.addFirst(id);
    }
    UUID latest = order.removeLast();
    order.addFirst(latest);
    turnStart(session, latest, actor, 2);
    command(latest, actor, 2, 2, null, false);

    assertEquals(order.subList(0, 50), recentIds(actor, 50));
  }

  @Test
  void rejectsReferencesBorrowedFromAnotherRootInTheSameSession() {
    UUID actor = UUID.randomUUID();
    UUID session = session();
    UUID source = thread(session, "source", null, null, ThreadKind.USER);
    UUID target = thread(session, "target", null, null, ThreadKind.USER);
    turnStart(session, target, actor, 1);
    command(target, actor, 1, 2, null, false);
    assertEquals(List.of(target), recentIds(actor, 50));
    assertEquals(
        2,
        jdbc.update(
            "update harness_control_authorization set thread_id = ? where thread_id = ?",
            source,
            target));
    assertTrue(recentIds(actor, 50).isEmpty());
  }

  @Test
  void openTurnUsesIdentityReferenceAndAuthoritativeAuthorization() {
    UUID session = session();
    UUID owner = thread(session, "owner", null, null, ThreadKind.USER);
    UUID actor = UUID.randomUUID();
    UUID agent = UUID.randomUUID();
    UUID control = UUID.randomUUID();
    scopedAuthorization(control, session, owner, actor, agent, "{}");
    UUID start = turnStartWithControl(session, session, owner, control);
    UUID message = appendPayload(session, start, "MESSAGE", "{\"text\":\"working\"}");
    setHead(owner, message);

    assertEquals(
        Optional.of(new OpenTurnRow(control, agent, actor, owner, 0)), query.openTurnRow(owner));

    UUID d1 = UUID.randomUUID();
    UUID d2 = UUID.randomUUID();
    jdbc.update(
        "update harness_control_authorization set delegation_path = cast(? as uuid[]) where control_id = ?",
        "{" + d1 + "," + d2 + "}",
        control);
    assertEquals(
        Optional.of(new OpenTurnRow(control, agent, actor, owner, 2)), query.openTurnRow(owner));

    UUID end = UUID.randomUUID();
    jdbc.update(
        """
        insert into harness_entry (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
        values (?, ?, ?, 'TURN_END', jsonb_build_object('turnStartEntryId', cast(? as text)), 1, 0)
        """,
        end,
        session,
        message,
        start.toString());
    setHead(owner, end);
    assertTrue(query.openTurnRow(owner).isEmpty());

    UUID stopped = thread(session, "stopped", null, null, ThreadKind.USER);
    UUID olderControl = UUID.randomUUID();
    scopedAuthorization(olderControl, session, stopped, actor, agent, "{}");
    UUID older = turnStartWithControl(session, session, stopped, olderControl);
    UUID stop =
        appendPayload(
            session,
            older,
            "STOP",
            "{\"reason\":\"USER_STOP\",\"ownerThreadId\":\"" + stopped + "\"}");
    setHead(stopped, stop);
    assertTrue(query.openTurnRow(stopped).isEmpty());
  }

  @Test
  void openTurnTerminatesAtOwnBoundaryAndRejectsBorrowedOrInternalChildAuth() {
    UUID session = session();
    UUID rootA = thread(session, "root-a", null, null, ThreadKind.USER);
    UUID rootB = thread(session, "root-b", null, null, ThreadKind.USER);
    UUID child = thread(session, "child", rootA, rootA, ThreadKind.SUBAGENT);
    UUID actor = UUID.randomUUID();
    UUID agent = UUID.randomUUID();

    UUID ownControl = UUID.randomUUID();
    scopedAuthorization(ownControl, session, rootA, actor, agent, "{}");
    UUID ownStart = turnStartWithControl(session, session, rootA, ownControl);

    UUID otherControl = UUID.randomUUID();
    scopedAuthorization(otherControl, session, rootB, actor, agent, "{}");
    UUID nonOwnedStart = turnStartWithControl(session, ownStart, rootB, otherControl);
    jdbc.update(
        "update harness_entry set payload = jsonb_set(payload, '{ownerThreadId}', to_jsonb(cast(? as text))) where id = ?",
        rootB.toString(),
        nonOwnedStart);
    setHead(rootA, nonOwnedStart);
    assertEquals(
        Optional.of(new OpenTurnRow(ownControl, agent, actor, rootA, 0)), query.openTurnRow(rootA));

    // A TURN_START naming rootA as owner but borrowing rootB's authorization is a boundary and
    // must not walk through to the older open turn or return rootB's control.
    UUID borrowedRoot = turnStartWithControl(session, nonOwnedStart, rootA, otherControl);
    setHead(rootA, borrowedRoot);
    assertTrue(query.openTurnRow(rootA).isEmpty());

    // Borrowing an internal child Thread's authorization is rejected as well.
    UUID childControl = UUID.randomUUID();
    scopedAuthorization(childControl, session, child, actor, agent, "{}");
    UUID borrowedChild = turnStartWithControl(session, ownStart, rootA, childControl);
    setHead(rootA, borrowedChild);
    assertTrue(query.openTurnRow(rootA).isEmpty());

    // An internal child Thread borrowing the root's authorization cannot be reported open.
    UUID childHead = turnStartWithControl(session, session, child, ownControl);
    setHead(child, childHead);
    assertTrue(query.openTurnRow(child).isEmpty());
  }

  @Test
  void commandProgressUsesAuthoritativeReferenceForQueuedAndAppliedButNotMessage() {
    UUID session = session();
    UUID owner = thread(session, "owner", null, null, ThreadKind.USER);
    UUID actor = UUID.randomUUID();
    UUID agent = UUID.randomUUID();

    UUID queuedControl = UUID.randomUUID();
    scopedAuthorization(queuedControl, session, owner, actor, agent, "{}");
    UUID queuedKey = UUID.randomUUID();
    jdbc.update(
        """
        insert into harness_thread_command (thread_id, sequence, kind, payload, idempotency_key, request_hash)
        values (?, 1, 'USER_MESSAGE', jsonb_build_object('identity', cast(? as text)), ?, repeat('a', 64))
        """,
        owner,
        queuedControl.toString(),
        queuedKey);
    assertEquals(
        Optional.of(new CommandProgress(1L, "QUEUED", null, queuedControl)),
        query.commandByKey(owner, queuedKey));
    assertEquals(
        Optional.of(new CommandProgress(1L, "QUEUED", null, queuedControl)),
        query.commandBySequence(owner, 1L));

    UUID appliedControl = UUID.randomUUID();
    scopedAuthorization(appliedControl, session, owner, actor, agent, "{}");
    UUID appliedStart = turnStartWithControl(session, session, owner, appliedControl);
    jdbc.update(
        """
        insert into harness_thread_command (thread_id, sequence, kind, payload, idempotency_key, request_hash, applied_entry_id)
        values (?, 2, 'USER_MESSAGE', null, ?, repeat('b', 64), ?)
        """,
        owner,
        UUID.randomUUID(),
        appliedStart);
    assertEquals(
        Optional.of(new CommandProgress(2L, "APPLIED", appliedStart, appliedControl)),
        query.commandBySequence(owner, 2L));

    // APPLIED MESSAGE entries may carry arbitrary fields; control identity is never guessed there.
    UUID decoyControl = UUID.randomUUID();
    scopedAuthorization(decoyControl, session, owner, actor, agent, "{}");
    UUID message =
        appendPayload(
            session,
            appliedStart,
            "MESSAGE",
            "{\"identity\":\"" + decoyControl + "\",\"turnId\":\"" + decoyControl + "\"}");
    jdbc.update(
        """
        insert into harness_thread_command (thread_id, sequence, kind, payload, idempotency_key, request_hash, applied_entry_id)
        values (?, 3, 'USER_MESSAGE', null, ?, repeat('c', 64), ?)
        """,
        owner,
        UUID.randomUUID(),
        message);
    var messageProgress = query.commandBySequence(owner, 3L);
    assertTrue(messageProgress.isPresent());
    assertEquals("APPLIED", messageProgress.get().state());
    assertEquals(null, messageProgress.get().controlId());
  }

  private UUID turnStartWithControl(UUID session, UUID parent, UUID owner, UUID control) {
    return appendPayload(
        session,
        parent,
        "TURN_START",
        "{\"reason\":\"INPUT\",\"ownerThreadId\":\""
            + owner
            + "\",\"identity\":\""
            + control
            + "\"}");
  }

  private UUID appendPayload(UUID session, UUID parent, String kind, String json) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        insert into harness_entry (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
        values (?, ?, ?, ?, cast(? as jsonb), 1, 0)
        """,
        id,
        session,
        parent,
        kind,
        json);
    return id;
  }

  private void setHead(UUID thread, UUID entry) {
    jdbc.update("update harness_thread set head_entry_id = ? where id = ?", entry, thread);
  }

  private void scopedAuthorization(
      UUID control, UUID session, UUID anchor, UUID actor, UUID agent, String path) {
    jdbc.update(
        "insert into studio_user(id,username,password_hash,role) values (?,?,'test-hash','USER') on conflict (id) do nothing",
        actor,
        "u" + actor.toString().replace("-", "").substring(0, 31));
    jdbc.update(
        """
        insert into harness_control_authorization (
          control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
          delegation_path, authorization_epoch)
        values (?, ?, ?, ?, ?, ?, ?, 'builtin', cast(? as uuid[]), 0)
        """,
        control,
        session,
        anchor,
        actor,
        UUID.randomUUID(),
        agent,
        actor,
        path);
  }

  private List<UUID> recentIds(UUID actor, int limit) {
    return query.recentActorThreads(actor, limit);
  }

  private UUID sessionOf(UUID thread) {
    return jdbc.queryForObject(
        "select session_id from harness_thread where id = ?", UUID.class, thread);
  }

  private UUID turnStart(UUID session, UUID owner, UUID actor, int second) {
    UUID startId = UUID.randomUUID();
    UUID controlId = UUID.randomUUID();
    authorization(controlId, sessionOf(owner), owner, actor);
    jdbc.update(
        """
        insert into harness_entry (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at)
        values (?, ?, ?, 'TURN_START',
          jsonb_build_object('reason', 'INPUT', 'ownerThreadId', cast(? as text),
              'identity', cast(? as text)),
          1, 0, timestamptz '2026-01-01 00:00:00Z' + ? * interval '1 second')
        """,
        startId,
        session,
        session,
        owner,
        controlId.toString(),
        second);
    return startId;
  }

  private void command(
      UUID thread, UUID actor, int sequence, int second, UUID appliedEntry, boolean cancelled) {
    UUID controlId = UUID.randomUUID();
    authorization(controlId, sessionOf(thread), thread, actor);
    jdbc.update(
        """
        insert into harness_thread_command
          (thread_id, sequence, kind, payload, idempotency_key, request_hash, created_at,
           applied_entry_id, stop_request_id, cancelled_at)
        values (?, ?, 'USER_MESSAGE',
          case when cast(? as uuid) is null
            then jsonb_build_object('identity', cast(? as text))
          end,
          ?, repeat('a', 64), timestamptz '2026-01-01 00:00:00Z' + ? * interval '1 second',
          ?, ?, ?)
        """,
        thread,
        sequence,
        appliedEntry,
        controlId.toString(),
        UUID.randomUUID(),
        second,
        appliedEntry,
        cancelled ? UUID.randomUUID() : null,
        cancelled ? Timestamp.from(Instant.EPOCH) : null);
  }

  private void authorization(UUID controlId, UUID session, UUID threadId, UUID actor) {
    jdbc.update(
        "insert into studio_user(id,username,password_hash,role) values (?,?,'test-hash','USER') on conflict (id) do nothing",
        actor,
        "u" + actor.toString().replace("-", "").substring(0, 31));
    jdbc.update(
        """
        insert into harness_control_authorization (
          control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
          delegation_path, authorization_epoch)
        values (?, ?, ?, ?, ?, ?, ?, 'builtin', '{}'::uuid[], 0)
        """,
        controlId,
        session,
        threadId,
        actor,
        UUID.randomUUID(),
        UUID.randomUUID(),
        actor);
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

    var roots = query.interactionRootsForEnvironment(envA);
    assertEquals(2, roots.size());
    assertTrue(roots.containsAll(List.of(rootA, rootB)));
    assertEquals(List.of(rootA), query.interactionRootsForEnvironment(envB));
    assertTrue(query.interactionRootsForEnvironment(environment(3)).isEmpty());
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
    jdbc.update(
        "insert into harness_session (id, title, created_at) values (?, 'Test', now())", id);
    jdbc.update(
        """
        insert into harness_entry (id, session_id, kind, payload, path_turn_count, path_tool_call_count, created_at)
        values (?, ?, 'ROOT', '{}'::jsonb, 0, 0, now())
        """,
        id,
        id);
    return id;
  }

  private UUID thread(UUID sessionId, String name, UUID parent, UUID root, ThreadKind kind) {
    UUID id = UUID.randomUUID();
    insertThread(id, sessionId, name, parent, root, kind);
    return id;
  }

  private void insertThread(
      UUID id, UUID sessionId, String name, UUID parent, UUID root, ThreadKind kind) {
    jdbc.update(
        """
insert into harness_thread (id, session_id, parent_thread_id, head_entry_id, request_hash, name, root_thread_id, kind, max_output_tokens, execution_control, next_command_sequence, version, created_at, updated_at) values (?, ?, ?, ?, case when ? = 'USER' then repeat('a', 64) else null end, ?, ?, ?, null, 'RUNNABLE', 1, 0, now(), now())
""",
        id,
        sessionId,
        parent,
        sessionId,
        kind.name(),
        name,
        root == null ? id : root,
        kind.name());
  }

  private UUID environment(int index) {
    UUID id = new UUID(0L, index);
    UUID ownerId = EnvironmentTestFixtures.insertOwner(jdbc);
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, config)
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
        insert into harness_entry (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at)
        select ?, session_id, head_entry_id, 'MESSAGE', '{}'::jsonb, 0, 0, now()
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
        insert into durable_work (target_kind, target_id, available_at, wake_version, lease_token,
            lease_until, route_key) values ('TOOL', ?, ?, 1, ?, ?, ?)
        """,
        invocation,
        Timestamp.from(availableAt),
        leaseUntil == null ? null : UUID.randomUUID(),
        leaseUntil == null ? null : Timestamp.from(leaseUntil),
        environmentId);
  }
}
