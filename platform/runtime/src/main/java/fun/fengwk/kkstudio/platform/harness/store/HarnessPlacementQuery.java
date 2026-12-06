package fun.fengwk.kkstudio.platform.harness.store;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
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

  public record ActorThread(
      UUID id, UUID sessionId, String title, long version, Instant updatedAt) {}

  /** Recent user execution roots with a durable turn identity attributable to this Actor. */
  public List<ActorThread> recentActorThreads(UUID actorId, int limit) {
    return jdbc.sql(
            """
        select t.id, t.session_id, t.name as title, t.version, t.updated_at
        from harness_thread t
        cross join lateral (
          select max(activity.at) as last_actor_activity
          from (
            select e.created_at as at
            from harness_entry e
            where e.session_id = t.session_id and e.entry_type = 'TURN_START'
              and e.payload #>> '{ownerThreadId}' = cast(t.id as text)
              and e.payload #>> '{identity,actorId}' = cast(:actor as text)
            union all
            select c.created_at as at
            from harness_thread_command c
            where c.thread_id = t.id and c.cancelled_at is null
              and c.payload #>> '{identity,actorId}' = cast(:actor as text)
          ) activity
        ) recent
        where t.kind = 'USER' and t.parent_thread_id is null and t.id = t.root_thread_id
          and recent.last_actor_activity is not null
        order by recent.last_actor_activity desc, t.id
        limit :limit
        """)
        .param("actor", actorId)
        .param("limit", limit)
        .query(
            (rs, row) ->
                new ActorThread(
                    rs.getObject("id", UUID.class),
                    rs.getObject("session_id", UUID.class),
                    rs.getString("title"),
                    rs.getLong("version"),
                    rs.getTimestamp("updated_at").toInstant()))
        .list();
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

  /** Session-only access requires a plugin root in the Session and no unrelated execution tree. */
  public boolean isPluginTaskSession(UUID sessionId) {
    return jdbc.sql(
            """
        select exists (
          select 1 from harness_thread r
          where r.session_id = :session and r.id = r.root_thread_id
            and r.parent_thread_id is null and r.kind = 'PLUGIN_TASK'
            and not exists (
              select 1 from harness_thread t where t.session_id = r.session_id and t.root_thread_id <> r.id
            )
        )
        """)
        .param("session", sessionId)
        .query(Boolean.class)
        .single();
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
        join durable_work w on w.target_type = 'TOOL' and w.target_id = i.id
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
    return jdbc.sql("select id, name as title from harness_session where id in (:ids)")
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
        ), tails(thread_id, entry_type, parent_entry_id, payload) as (
          select m.id, e.entry_type, e.parent_entry_id, e.payload
          from members m join harness_entry e on e.id = m.head_entry_id
          union all
          select t.thread_id, e.entry_type, e.parent_entry_id, e.payload
          from tails t join harness_entry e on e.id = t.parent_entry_id
          where t.entry_type in ('NOTIFICATION', 'SETTINGS', 'NATIVE_COMPACTION', 'FORK', 'SYSTEM')
        )
        select exists (
          select 1 from members m join harness_thread_command c on c.thread_id = m.id
          where c.cancelled_at is null and (c.applied_entry_id is null or
             (c.command_type = 'NOTIFICATION' and c.sequence > m.input_through_sequence))
        ) or exists (
          select 1 from tails t
          where t.entry_type not in ('ROOT','TURN_END','NOTIFICATION','SETTINGS',
             'NATIVE_COMPACTION','FORK','SYSTEM')
          or (t.entry_type = 'TURN_END' and t.payload ->> 'continueModel' = 'true' and exists (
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

  public Optional<PublicThread> thread(UUID id) {
    return jdbc.sql(
            """
        select id, session_id, root_thread_id as root_id, name as title, version
        from harness_thread where id = :id and kind = 'USER' and parent_thread_id is null
        """)
        .param("id", id)
        .query(PublicThread.class)
        .optional();
  }
}
