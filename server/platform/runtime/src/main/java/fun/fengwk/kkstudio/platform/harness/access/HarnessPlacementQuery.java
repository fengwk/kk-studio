package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Narrow product read model; JDBC participates in the caller's Spring snapshot. */
@Repository
public class HarnessPlacementQuery {
  private final JdbcClient jdbc;

  public HarnessPlacementQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record SessionTitle(Long id, String title) {}

  public record PublicThread(Long id, Long sessionId, Long rootId, String title) {}

  /** Recent user execution roots with a durable turn identity attributable to this Actor. */
  public List<Long> recentActorThreads(Long actorId, int limit) {
    return jdbc.sql(
            """
        with activity as (
          select cast(e.payload #>> '{ownerThreadId}' as bigint) as thread_id,
            e.session_id, max(e.created_at) as last_activity
          from harness_entry e
          join harness_control_authorization a
            on a.control_id = cast(e.payload ->> 'identity' as bigint)
           and a.session_id = e.session_id
           and a.thread_id = cast(e.payload ->> 'ownerThreadId' as bigint)
          where e.kind in ('TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH')
            and e.payload ->> 'identity' is not null
            and a.actor_id = :actor
          group by 1, 2
          union all
          select c.thread_id, cast(null as bigint), max(c.created_at)
          from harness_thread_command c
          join harness_thread ct on ct.id = c.thread_id
          join harness_control_authorization a
            on a.control_id = cast(c.payload ->> 'identity' as bigint)
           and a.session_id = ct.session_id and a.thread_id = ct.id
          where c.applied_entry_id is null
            and c.cancelled_at is null
            and c.payload ->> 'identity' is not null
            and a.actor_id = :actor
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
        .query(Long.class)
        .list();
  }

  /** Durable terminal facts for an actor-owned Turn, positioned by its start Entry. */
  public record OwnedExecution(
      Long turnStartEntryId, Long endEntryId, TurnEndOutcome outcome, Instant endedAt) {}

  /**
   * Latest closed Turn or never-started native execution owned by each named Thread and
   * attributable to this Actor.
   */
  public Map<Long, OwnedExecution> latestOwnedExecutions(Long actorId, Collection<Long> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    return jdbc.sql(
            """
        select t.id, latest.*
        from harness_thread t
        cross join lateral (
          select s.id as turn_start_entry_id, e.id as end_entry_id,
            case when e.kind = 'TURN_END' then e.payload ->> 'outcome'
                 when e.payload ->> 'status' = 'SUCCEEDED' then 'COMPLETED'
                 else e.payload ->> 'status' end as outcome,
            e.created_at as ended_at
          from harness_entry s
          join harness_control_authorization a
            on a.control_id = cast(s.payload ->> 'identity' as bigint)
           and a.session_id = s.session_id and a.thread_id = t.id
          join lateral (
            (select id, kind, payload, created_at from harness_entry
             where s.kind = 'TURN_START' and kind = 'TURN_END'
               and payload #>> '{turnStartEntryId}' = cast(s.id as text)
               and session_id = s.session_id
             order by sequence desc limit 1)
            union all
            (select id, kind, payload, created_at from harness_entry
             where s.kind = 'NATIVE_LAUNCH' and kind = 'NATIVE_TERMINAL'
               and payload ->> 'identity' is not null
               and cast(payload ->> 'identity' as bigint) = a.control_id
               and session_id = s.session_id and sequence > s.sequence
             order by sequence limit 1)
          ) e on true
          where s.session_id = t.session_id and s.kind in ('TURN_START', 'NATIVE_LAUNCH')
            and s.payload ->> 'identity' is not null
            and a.actor_id = :actor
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
              Map<Long, OwnedExecution> outcomes = new HashMap<>();
              while (rs.next()) {
                outcomes.put(
                    rs.getObject("id", Long.class),
                    new OwnedExecution(
                        rs.getObject("turn_start_entry_id", Long.class),
                        rs.getObject("end_entry_id", Long.class),
                        TurnEndOutcome.valueOf(rs.getString("outcome")),
                        rs.getTimestamp("ended_at").toInstant()));
              }
              return Map.copyOf(outcomes);
            });
  }

  public record ThreadRoot(Long threadId, Long rootId, Long sessionId, ThreadKind kind) {}

  /** Only existing targets with an existing canonical root have a product scope. */
  public List<ThreadRoot> threadRoots(Collection<Long> threadIds) {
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
                    rs.getObject("thread_id", Long.class),
                    rs.getObject("root_id", Long.class),
                    rs.getObject("session_id", Long.class),
                    ThreadKind.valueOf(rs.getString("kind"))))
        .list();
  }

  /** Same READY scope as interaction freshness, including leased and future work. */
  public List<Long> interactionRootsForEnvironment(Long environmentId) {
    return jdbc.sql(
            """
        select distinct t.root_thread_id
        from durable_work w
        join harness_tool_invocation i on w.target_kind = 'TOOL' and w.target_id = i.id
        join harness_thread t on t.id = i.thread_id
        where i.status = 'READY' and w.route_key = :environment
        """)
        .param("environment", environmentId)
        .query(Long.class)
        .list();
  }

  public record EnvironmentWorkFreshness(
      Long rootId, Long environmentId, @Nullable Instant workChangeAt) {}

  /** Includes future/leased READY work, not just work that can be claimed now. */
  public List<EnvironmentWorkFreshness> environmentWorkFreshness(
      @Nullable Long rootFilter, @Nullable EnvironmentWorkFreshness after, int limit) {
    return jdbc.sql(
            """
        select t.root_thread_id, w.route_key,
               least(
                 min(w.available_at) filter (where w.available_at > transaction_timestamp()),
                 min(w.lease_until) filter (where w.lease_until > transaction_timestamp())
               ) as change_at
        from harness_tool_invocation i
        join harness_thread t on t.id = i.thread_id
        join durable_work w on w.target_kind = 'TOOL' and w.target_id = i.id
        where i.status = 'READY' and w.route_key is not null
          and (cast(:rootFilter as bigint) is null or t.root_thread_id = :rootFilter)
          and (cast(:afterRoot as bigint) is null
               or (t.root_thread_id, w.route_key) > (:afterRoot, :afterEnvironment))
        group by t.root_thread_id, w.route_key
        order by t.root_thread_id, w.route_key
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
                  rs.getObject("root_thread_id", Long.class),
                  rs.getObject("route_key", Long.class),
                  changeAt == null ? null : changeAt.toInstant());
            })
        .list();
  }

  public record ThreadControlRow(
      Long id,
      String kind,
      Long sessionId,
      @Nullable Long parentThreadId,
      Long rootThreadId,
      String executionControl,
      long version) {}

  public Optional<ThreadControlRow> threadControlRow(Long threadId) {
    return jdbc.sql(
            "select id, kind, session_id, parent_thread_id, root_thread_id, execution_control, version"
                + " from harness_thread where id = :id")
        .param("id", threadId)
        .query(
            (rs, row) ->
                new ThreadControlRow(
                    rs.getObject("id", Long.class),
                    rs.getString("kind"),
                    rs.getObject("session_id", Long.class),
                    rs.getObject("parent_thread_id", Long.class),
                    rs.getObject("root_thread_id", Long.class),
                    rs.getString("execution_control"),
                    rs.getLong("version")))
        .optional();
  }

  public record OpenTurnRow(
      Long controlId, Long agentId, Long actorId, Long ownerThreadId, int delegationDepth) {}

  /**
   * Current open model turn or native launch on the Thread head, without taking locks or store
   * snapshots.
   */
  public Optional<OpenTurnRow> openTurnRow(Long threadId) {
    return jdbc.sql(
            """
        with recursive chain as (
          select e.id, e.parent_entry_id, e.session_id, t.id as thread_id, e.kind,
            e.payload, 0 as depth, b.owned_boundary as boundary
          from harness_thread t
          join harness_entry e on e.id = t.head_entry_id and e.session_id = t.session_id
          cross join lateral (
            select case
              when e.kind in ('TURN_START', 'NATIVE_LAUNCH', 'NATIVE_TERMINAL', 'STOP')
                then e.payload #>> '{ownerThreadId}' = cast(t.id as text)
              when e.kind = 'TURN_END' then exists (
                select 1 from harness_entry ts
                where ts.id = cast(e.payload ->> 'turnStartEntryId' as bigint)
                  and ts.session_id = e.session_id and ts.kind = 'TURN_START'
                  and ts.payload #>> '{ownerThreadId}' = cast(t.id as text))
              else false end as owned_boundary
          ) b
          where t.id = :thread
          union all
          select e.id, e.parent_entry_id, e.session_id, c.thread_id, e.kind,
            e.payload, c.depth + 1, b.owned_boundary as boundary
          from chain c
          join harness_entry e on e.id = c.parent_entry_id and e.session_id = c.session_id
          cross join lateral (
            select case
              when e.kind in ('TURN_START', 'NATIVE_LAUNCH', 'NATIVE_TERMINAL', 'STOP')
                then e.payload #>> '{ownerThreadId}' = cast(c.thread_id as text)
              when e.kind = 'TURN_END' then exists (
                select 1 from harness_entry ts
                where ts.id = cast(e.payload ->> 'turnStartEntryId' as bigint)
                  and ts.session_id = e.session_id and ts.kind = 'TURN_START'
                  and ts.payload #>> '{ownerThreadId}' = cast(c.thread_id as text))
              else false end as owned_boundary
          ) b
          where not c.boundary
        )
        select a.control_id, a.agent_id, a.actor_id,
          cast(c.payload #>> '{ownerThreadId}' as bigint) as owner_thread_id,
          cardinality(a.delegation_path) as delegation_depth
        from chain c
        join harness_thread t on t.id = c.thread_id and t.session_id = c.session_id
        join harness_control_authorization a
          on a.control_id = cast(c.payload ->> 'identity' as bigint)
         and a.session_id = t.session_id and a.thread_id = t.id
        join harness_thread anchor
          on anchor.session_id = a.session_id and anchor.id = a.thread_id
         and anchor.root_thread_id = t.root_thread_id
        where c.boundary and c.kind in ('TURN_START', 'NATIVE_LAUNCH')
          and c.payload #>> '{ownerThreadId}' = cast(t.id as text)
        order by c.depth limit 1
        """)
        .param("thread", threadId)
        .query(
            (rs, row) ->
                new OpenTurnRow(
                    rs.getObject("control_id", Long.class),
                    rs.getObject("agent_id", Long.class),
                    rs.getObject("actor_id", Long.class),
                    rs.getObject("owner_thread_id", Long.class),
                    rs.getInt("delegation_depth")))
        .optional();
  }

  public record CommandProgress(
      long sequence, String state, @Nullable Long appliedEntryId, @Nullable Long controlId) {}

  public Optional<CommandProgress> commandBySequence(Long threadId, long sequence) {
    return commandProgress(
        "c.thread_id = :thread and c.sequence = :sequence", threadId, sequence, null, null);
  }

  public Optional<CommandProgress> commandByKey(Long threadId, CommandKeyKind keyKind, UUID key) {
    return commandProgress(
        "c.thread_id = :thread and c.key_kind = :keyKind and c.idempotency_key = :key",
        threadId,
        null,
        keyKind,
        key);
  }

  private Optional<CommandProgress> commandProgress(
      String condition,
      Long threadId,
      @Nullable Long sequence,
      @Nullable CommandKeyKind keyKind,
      @Nullable UUID key) {
    var query =
        jdbc.sql(
                """
            select c.sequence, c.applied_entry_id,
              case when c.applied_entry_id is not null then 'APPLIED'
                   when c.cancelled_at is not null then 'CANCELLED' else 'QUEUED' end as state,
              a.control_id as control_id
            from harness_thread_command c
            join harness_thread t on t.id = c.thread_id
            left join harness_entry e on e.id = c.applied_entry_id and e.session_id = t.session_id
            left join harness_control_authorization a
              on a.control_id = cast(
                   case when c.applied_entry_id is null then c.payload ->> 'identity'
                        when e.kind in ('TURN_START', 'NATIVE_LAUNCH', 'NATIVE_TERMINAL')
                          then e.payload ->> 'identity'
                        else null end as bigint)
             and a.session_id = t.session_id and a.thread_id = t.id
            where %s
            """
                    .formatted(condition))
            .param("thread", threadId);
    if (sequence != null) {
      query = query.param("sequence", sequence);
    }
    if (key != null) {
      query = query.param("keyKind", Objects.requireNonNull(keyKind).name()).param("key", key);
    }
    return query
        .query(
            (rs, row) ->
                new CommandProgress(
                    rs.getLong("sequence"),
                    rs.getString("state"),
                    rs.getObject("applied_entry_id", Long.class),
                    rs.getObject("control_id", Long.class)))
        .optional();
  }

  /** 在当前事务内以外键强度锁定 Session 行，与 Session 深删除互斥。 */
  public void lockSession(Long sessionId) {
    jdbc.sql("select id from harness_session where id = :id for key share")
        .param("id", sessionId)
        .query(Long.class)
        .optional();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public String lockSessionTitle(Long sessionId) {
    return jdbc.sql("select title from harness_session where id = :id for update")
        .param("id", sessionId)
        .query(String.class)
        .single();
  }

  public List<SessionTitle> sessions(Collection<Long> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbc.sql("select id, title from harness_session where id in (:ids)")
        .param("ids", ids)
        .query(SessionTitle.class)
        .list();
  }

  public List<PublicThread> threads(Collection<Long> sessionIds) {
    if (sessionIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
        select id, session_id, root_thread_id as root_id, name as title
        from harness_thread
        where session_id in (:ids) and kind = 'USER' and parent_thread_id is null
          and root_thread_id = id
        order by created_at, id
        """)
        .param("ids", sessionIds)
        .query(PublicThread.class)
        .list();
  }

  public record ThreadTitle(Long id, String title) {}

  /** Public user Thread summaries only; the caller supplies an authorized Session. */
  public List<ThreadTitle> publicThreadPage(Long session, @Nullable Long after, int limit) {
    return jdbc.sql(
            """
            select id, name as title from harness_thread
            where session_id = :session and kind = 'USER' and parent_thread_id is null
              and root_thread_id = id and (cast(:after as bigint) is null or id > :after)
            order by id limit :limit
            """)
        .param("session", session)
        .param("after", after)
        .param("limit", limit)
        .query(ThreadTitle.class)
        .list();
  }
}
