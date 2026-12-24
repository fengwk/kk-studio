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

  private static final String CURRENT_IDENTITY_CTE =
      """
      with recursive path as (
        select t.id thread_id, e.id, e.parent_entry_id, e.kind, e.payload, 0 depth
        from harness_thread t join harness_entry e on e.id=t.head_entry_id
        where t.id in (:ids)
        union all
        select p.thread_id, e.id, e.parent_entry_id, e.kind, e.payload, p.depth+1
        from path p join harness_entry e on e.id=p.parent_entry_id
        where p.kind <> 'TURN_START'
      ), latest as (
        select distinct on (thread_id) thread_id, payload
        from path where kind='TURN_START' order by thread_id, depth
      ), queued as (
        select distinct on (thread_id) thread_id, payload
        from harness_thread_command where thread_id in (:ids)
          and applied_entry_id is null and cancelled_at is null
          and kind in ('USER_MESSAGE', 'CUSTOM_MESSAGE')
        order by thread_id, sequence
      ), identity as (
        select t.id, coalesce(q.payload->'identity', l.payload->'identity') facts
        from harness_thread t left join latest l on l.thread_id=t.id
        left join queued q on q.thread_id=t.id where t.id in (:ids)
      )
      """;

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
          thread_id, entry_id, parent_entry_id, kind, payload, boundary, depth
        ) as (
          select t.id, e.id, e.parent_entry_id, e.kind, e.payload,
                 e.kind in ('TURN_START', 'TURN_END'), 0
          from harness_thread t
          join harness_entry e on e.id = t.head_entry_id
          where t.id in (:threadIds) and t.execution_control = 'RUNNABLE'
          union all
          select entry_path.thread_id, parent.id, parent.parent_entry_id, parent.kind,
                 parent.payload, parent.kind in ('TURN_START', 'TURN_END'), entry_path.depth + 1
          from entry_path
          join harness_entry parent on parent.id = entry_path.parent_entry_id
          where not entry_path.boundary
        ),
        current_boundary as (
          select distinct on (thread_id) thread_id, entry_id, kind, payload
          from entry_path
          where boundary
          order by thread_id, depth
        ),
        current_start as (
          select b.thread_id, s.payload
          from current_boundary b
          join harness_entry s
            on b.kind = 'TURN_END'
           and b.payload ->> 'continueModel' = 'true'
           and s.id = (b.payload ->> 'turnStartEntryId')::uuid
           and s.kind = 'TURN_START'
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
            and c.kind in ('USER_MESSAGE', 'CUSTOM_MESSAGE')
            and c.payload #>> '{identity,actorId}' is not null
          order by c.thread_id, c.sequence
        ),
        current_actor as (
          select t.id as thread_id,
                 case
                   when b.kind = 'TURN_START'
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

  /**
   * One bulk query resolves each Thread's current reference Agent without matching Agent names. A
   * Thread without turn identity (stopped before its first turn) uses its branch settings.
   */
  public Map<UUID, UUID> currentAgentIds(Collection<UUID> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    Map<UUID, UUID> agentIds = new LinkedHashMap<>();
    jdbc.sql(
            CURRENT_IDENTITY_CTE
                + """
                , branch as (
                  select distinct on (thread_id) thread_id, payload #>> '{settings,agentId}' agent_id
                  from path where kind in ('ROOT', 'SETTINGS', 'TURN_START')
                  order by thread_id, depth
                )
                select i.id, coalesce(i.facts #>> '{agent,agentId}', b.agent_id) agent_id
                from identity i join branch b on b.thread_id=i.id
                """)
        .param("ids", threadIds)
        .query(
            (rs, row) ->
                Map.entry(
                    rs.getObject("id", UUID.class), UUID.fromString(rs.getString("agent_id"))))
        .list()
        .forEach(entry -> agentIds.put(entry.getKey(), entry.getValue()));
    return Map.copyOf(agentIds);
  }

  /** One bulk query resolves frozen local execution placement without matching Agent names. */
  public Map<UUID, String> agentEnvironmentNames(Collection<UUID> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    Map<UUID, String> names = new LinkedHashMap<>();
    jdbc.sql(
            CURRENT_IDENTITY_CTE
                + """
                select i.id, e.name from identity i
                join environment e on e.id=case
                  when i.facts #>> '{agent,driverId}'='local'
                    then (i.facts #>> '{placement,environmentId}')::uuid
                  end
                """)
        .param("ids", threadIds)
        .query((rs, row) -> Map.entry(rs.getObject("id", UUID.class), rs.getString("name")))
        .list()
        .forEach(entry -> names.put(entry.getKey(), entry.getValue()));
    return Map.copyOf(names);
  }
}
