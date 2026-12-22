package fun.fengwk.kkstudio.platform.harness.store;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Narrow product read model; JDBC participates in the caller's Spring snapshot. */
@Repository
public class HarnessPlacementQuery {
  private final JdbcClient jdbc;

  public HarnessPlacementQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record SessionTitle(UUID id, String title) {}

  public record PublicThread(UUID id, UUID sessionId, UUID rootId, String title, long version) {}

  /** Recent user execution roots with a durable turn identity attributable to this Actor. */
  public List<UUID> recentActorThreads(UUID actorId, int limit) {
    return jdbc.sql(
            """
        with activity as (
          select cast(e.payload #>> '{ownerThreadId}' as uuid) as thread_id,
            e.session_id, max(e.created_at) as last_activity
          from harness_entry e
          where e.kind = 'TURN_START'
            and e.payload #>> '{identity,actorId}' = cast(:actor as text)
          group by 1, 2
          union all
          select c.thread_id, cast(null as uuid), max(c.created_at)
          from harness_thread_command c
          where c.cancelled_at is null
            and c.payload #>> '{identity,actorId}' = cast(:actor as text)
          group by c.thread_id
        )
        select t.id
        from activity a
        cross join lateral (
          -- One primary-key lookup per activity group; do not scan the Thread table.
          select id, session_id, kind, parent_thread_id, root_thread_id
          from harness_thread where id = a.thread_id
          limit 1
        ) t
        where t.kind = 'USER' and t.parent_thread_id is null and t.id = t.root_thread_id
          and (a.session_id is null or a.session_id = t.session_id)
        group by t.id
        order by max(a.last_activity) desc, t.id
        limit :limit
        """)
        .param("actor", actorId)
        .param("limit", limit)
        .query(UUID.class)
        .list();
  }

  /** Durable terminal facts for an actor-owned execution step. */
  public record OwnedExecution(
      UUID turnId, UUID endEntryId, TurnEndOutcome outcome, Instant endedAt) {}

  /** Latest closed turn owned by each named Thread and attributable to this Actor. */
  public Map<UUID, OwnedExecution> latestOwnedExecutions(UUID actorId, Collection<UUID> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    return jdbc.sql(
            """
        select t.id, latest.*
        from harness_thread t
        cross join lateral (
          select s.payload #>> '{identity,turnId}' as turn_id, e.id as end_entry_id,
            e.payload ->> 'outcome' as outcome, e.created_at as ended_at
          from harness_entry s
          join lateral (
            select id, payload, created_at from harness_entry
            where kind = 'TURN_END' and payload #>> '{turnStartEntryId}' = cast(s.id as text)
              and session_id = s.session_id
            limit 1
          ) e on true
          where s.session_id = t.session_id and s.kind = 'TURN_START'
            and s.payload #>> '{identity,actorId}' = cast(:actor as text)
            and s.payload #>> '{ownerThreadId}' = cast(t.id as text)
          order by s.sequence desc
          limit 1
        ) latest
        where t.id in (:ids)
        """)
        .param("actor", actorId)
        .param("ids", threadIds)
        .query(
            rs -> {
              Map<UUID, OwnedExecution> outcomes = new HashMap<>();
              while (rs.next()) {
                outcomes.put(
                    rs.getObject("id", UUID.class),
                    new OwnedExecution(
                        UUID.fromString(rs.getString("turn_id")),
                        rs.getObject("end_entry_id", UUID.class),
                        TurnEndOutcome.valueOf(rs.getString("outcome")),
                        rs.getTimestamp("ended_at").toInstant()));
              }
              return Map.copyOf(outcomes);
            });
  }

  public record ThreadRoot(UUID threadId, UUID rootId, UUID sessionId, ThreadKind kind) {}

  /** Only existing targets with an existing canonical root have a product scope. */
  public List<ThreadRoot> threadRoots(Collection<UUID> threadIds) {
    if (threadIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
        select t.id as thread_id, r.id as root_id, r.session_id, r.kind
        from harness_thread t join harness_thread r on r.id = t.root_thread_id
        where t.id in (:ids) and r.root_thread_id = r.id and r.parent_thread_id is null
        """)
        .param("ids", threadIds)
        .query(
            (rs, row) ->
                new ThreadRoot(
                    rs.getObject("thread_id", UUID.class),
                    rs.getObject("root_id", UUID.class),
                    rs.getObject("session_id", UUID.class),
                    ThreadKind.valueOf(rs.getString("kind"))))
        .list();
  }

  public record EnvironmentWorkFreshness(
      UUID rootId, UUID environmentId, @Nullable Instant workChangeAt) {}

  /** Includes future/leased READY work, not just work that can be claimed now. */
  public List<EnvironmentWorkFreshness> environmentWorkFreshness(
      @Nullable UUID rootFilter, @Nullable EnvironmentWorkFreshness after, int limit) {
    return jdbc.sql(
            """
        select t.root_thread_id, w.required_environment_id,
               least(
                 min(w.available_at) filter (where w.available_at > transaction_timestamp()),
                 min(w.lease_until) filter (where w.lease_until > transaction_timestamp())
               ) as change_at
        from harness_tool_invocation i
        join harness_thread t on t.id = i.thread_id
        join durable_work w on w.target_kind = 'TOOL' and w.target_id = i.id
        where i.status = 'READY' and w.required_environment_id is not null
          and (cast(:rootFilter as uuid) is null or t.root_thread_id = :rootFilter)
          and (cast(:afterRoot as uuid) is null
               or (t.root_thread_id, w.required_environment_id) > (:afterRoot, :afterEnvironment))
        group by t.root_thread_id, w.required_environment_id
        order by t.root_thread_id, w.required_environment_id
        limit :limit
        """)
        .param("rootFilter", rootFilter)
        .param("afterRoot", after == null ? null : after.rootId())
        .param("afterEnvironment", after == null ? null : after.environmentId())
        .param("limit", limit)
        .query(
            (rs, row) -> {
              var changeAt = rs.getTimestamp("change_at");
              return new EnvironmentWorkFreshness(
                  rs.getObject("root_thread_id", UUID.class),
                  rs.getObject("required_environment_id", UUID.class),
                  changeAt == null ? null : changeAt.toInstant());
            })
        .list();
  }

  public List<SessionTitle> sessions(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbc.sql("select id, title from harness_session where id in (:ids)")
        .param("ids", ids)
        .query(SessionTitle.class)
        .list();
  }

  public List<PublicThread> threads(Collection<UUID> sessionIds) {
    if (sessionIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
        select id, session_id, root_thread_id as root_id, name as title, version
        from harness_thread where session_id in (:ids) and kind = 'USER' and parent_thread_id is null
        order by created_at, id
        """)
        .param("ids", sessionIds)
        .query(PublicThread.class)
        .list();
  }

  public record BranchTitle(UUID id, String title) {}

  /** Public branch summaries only; the caller supplies an authorized Session. */
  public List<BranchTitle> publicBranchPage(UUID session, @Nullable UUID after, int limit) {
    return jdbc.sql(
            """
            select id, name as title from harness_thread
            where session_id = :session and kind = 'USER' and parent_thread_id is null
              and root_thread_id = id and (cast(:after as uuid) is null or id > :after)
            order by id limit :limit
            """)
        .param("session", session)
        .param("after", after)
        .param("limit", limit)
        .query(BranchTitle.class)
        .list();
  }

  /** Durable inputs and open turns remain obligations even if their Work is between transitions. */
  public boolean hasPendingInputOrTurn(UUID root) {
    return jdbc.sql(
            """
        with recursive members as (
          select id, head_entry_id, input_through_sequence
          from harness_thread where root_thread_id = :root
        ), tails(thread_id, kind, parent_entry_id, payload) as (
          select m.id, e.kind, e.parent_entry_id, e.payload
          from members m join harness_entry e on e.id = m.head_entry_id
          union all
          select t.thread_id, e.kind, e.parent_entry_id, e.payload
          from tails t join harness_entry e on e.id = t.parent_entry_id
          where t.kind in ('NOTIFICATION', 'SETTINGS', 'NATIVE_COMPACTION', 'FORK', 'SYSTEM')
        )
        select exists (
          select 1 from members m join harness_thread_command c on c.thread_id = m.id
          where c.cancelled_at is null and (c.applied_entry_id is null or
             (c.kind = 'NOTIFICATION' and c.sequence > m.input_through_sequence))
        ) or exists (
          select 1 from tails t
          where t.kind not in ('ROOT','TURN_END','NOTIFICATION','SETTINGS',
             'NATIVE_COMPACTION','FORK','SYSTEM')
          or (t.kind = 'TURN_END' and t.payload ->> 'continueModel' = 'true' and exists (
            select 1 from harness_entry s
            where s.id = cast(t.payload ->> 'turnStartEntryId' as uuid)
              and s.payload ->> 'ownerThreadId' = cast(t.thread_id as text)
          ))
        )
        """)
        .param("root", root)
        .query(Boolean.class)
        .single();
  }
}
