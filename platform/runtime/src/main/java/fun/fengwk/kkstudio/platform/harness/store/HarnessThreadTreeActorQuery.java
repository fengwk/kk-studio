package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Read-only bulk projection of the current accepted or open-turn Actor for public tree nodes. */
@Repository
public class HarnessThreadTreeActorQuery {

  private final JdbcClient jdbc;

  public HarnessThreadTreeActorQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Reads all Actors in one query. The caller supplies public nodes and owns the repeatable-read
   * transaction shared with the Runtime tree projection.
   */
  public Map<UUID, UUID> currentActors(Collection<UUID> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    Map<UUID, UUID> actors = new LinkedHashMap<>();
    jdbc.sql(
            """
        with recursive entry_path(
          thread_id, entry_id, parent_entry_id, entry_type, payload, boundary, depth
        ) as (
          select t.id, e.id, e.parent_entry_id, e.entry_type, e.payload,
                 e.entry_type in ('TURN_START', 'TURN_END'), 0
          from harness_thread t
          join harness_entry e on e.id = t.head_entry_id
          where t.id in (:threadIds) and t.execution_control = 'RUNNABLE'
          union all
          select entry_path.thread_id, parent.id, parent.parent_entry_id, parent.entry_type,
                 parent.payload, parent.entry_type in ('TURN_START', 'TURN_END'), entry_path.depth + 1
          from entry_path
          join harness_entry parent on parent.id = entry_path.parent_entry_id
          where not entry_path.boundary
        ),
        current_boundary as (
          select distinct on (thread_id) thread_id, entry_id, entry_type, payload
          from entry_path
          where boundary
          order by thread_id, depth
        ),
        current_start as (
          select b.thread_id, s.payload
          from current_boundary b
          join harness_entry s
            on b.entry_type = 'TURN_END'
           and b.payload ->> 'continueModel' = 'true'
           and s.id::text = b.payload ->> 'turnStartEntryId'
           and s.entry_type = 'TURN_START'
           and s.payload ->> 'ownerThreadId' = b.thread_id::text
        ),
        queued_actor as (
          select distinct on (c.thread_id) c.thread_id,
                 c.payload #>> '{identity,actorId}' as actor_id
          from harness_thread_command c
          join harness_thread t on t.id = c.thread_id
          where c.thread_id in (:threadIds)
            and t.execution_control = 'RUNNABLE'
            and c.applied_entry_id is null and c.cancelled_at is null
            and c.command_type in ('USER_MESSAGE', 'CUSTOM_MESSAGE')
            and c.payload #>> '{identity,actorId}' is not null
          order by c.thread_id, c.sequence
        ),
        current_actor as (
          select t.id as thread_id,
                 case
                   when b.entry_type = 'TURN_START'
                     then case when b.payload ->> 'ownerThreadId' = t.id::text
                               then b.payload #>> '{identity,actorId}' end
                   when s.payload is not null then s.payload #>> '{identity,actorId}'
                   else q.actor_id
                 end as actor_id
          from harness_thread t
          left join current_boundary b on b.thread_id = t.id
          left join current_start s on s.thread_id = t.id
          left join queued_actor q on q.thread_id = t.id
          where t.id in (:threadIds)
        )
        select thread_id, actor_id from current_actor where actor_id is not null
        """)
        .param("threadIds", threadIds)
        .query(
            (rs, row) ->
                Map.entry(
                    rs.getObject("thread_id", UUID.class),
                    UUID.fromString(rs.getString("actor_id"))))
        .list()
        .forEach(entry -> actors.put(entry.getKey(), entry.getValue()));
    return Map.copyOf(actors);
  }
}
