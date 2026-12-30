package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bulk projection of the current reference Agent and frozen environment for threads. */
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
        where p.kind not in ('TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH')
      ), latest as (
        select distinct on (thread_id) thread_id, payload
        from path where kind in ('TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH') order by thread_id, depth
      ), queued as (
        select distinct on (thread_id) thread_id, payload
        from harness_thread_command where thread_id in (:ids)
          and applied_entry_id is null and cancelled_at is null
          and kind in ('USER_MESSAGE', 'CUSTOM_MESSAGE')
        order by thread_id, sequence
      ), identity as (
        select t.id, t.parent_thread_id as parent_id, t.kind as kind, t.root_thread_id as root_id, cast(coalesce(q.payload->>'identity', l.payload->>'identity') as bigint) as control_id
        from harness_thread t left join latest l on l.thread_id=t.id
        left join queued q on q.thread_id=t.id where t.id in (:ids)
      )
      """;

  /**
   * One bulk query resolves each Thread's current reference Agent without matching Agent names. A
   * Thread without turn identity (stopped before its first turn) uses its branch settings.
   */
  public Map<Long, Long> currentAgentIds(Collection<Long> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, Long> agentIds = new LinkedHashMap<>();
    jdbc.sql(
            CURRENT_IDENTITY_CTE
                + """
                , branch as (
                  select distinct on (thread_id) thread_id, payload #>> '{settings,agentId}' agent_id
                  from path where kind in ('ROOT', 'SETTINGS', 'TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH')
                  order by thread_id, depth
                )
                select i.id, coalesce(cast(case when anchor.id is not null then a.agent_id end as text), b.agent_id) agent_id
                from identity i
                left join harness_control_authorization a on a.control_id = i.control_id
                left join harness_thread anchor on anchor.session_id = a.session_id and anchor.id = a.thread_id and (anchor.id = i.id or (i.kind = 'COMPACTION' and anchor.id = i.parent_id and anchor.root_thread_id = i.root_id))
                join branch b on b.thread_id=i.id
                """)
        .param("ids", threadIds)
        .query(
            (rs, row) ->
                Map.entry(
                    rs.getObject("id", Long.class),
                    DecimalLongs.parsePositive(rs.getString("agent_id"), "agentId")))
        .list()
        .forEach(entry -> agentIds.put(entry.getKey(), entry.getValue()));
    return Map.copyOf(agentIds);
  }

  /** Frozen placement may differ from the current session binding. */
  public Collection<Long> placementEnvironments(Long threadId) {
    return jdbc.sql(
            CURRENT_IDENTITY_CTE
                + """
        select a.environment_id from identity i
        join harness_control_authorization a on a.control_id = i.control_id
        join harness_thread anchor on anchor.session_id = a.session_id and anchor.id = a.thread_id and (anchor.id = i.id or (i.kind = 'COMPACTION' and anchor.id = i.parent_id and anchor.root_thread_id = i.root_id))
        where a.driver_id='local' and a.environment_id is not null
        """)
        .param("ids", List.of(threadId))
        .query(Long.class)
        .list();
  }

  /** One bulk query resolves frozen local execution placement without matching Agent names. */
  public Map<Long, String> agentEnvironmentNames(Collection<Long> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, String> names = new LinkedHashMap<>();
    jdbc.sql(
            CURRENT_IDENTITY_CTE
                + """
                select i.id, e.name from identity i
                join harness_control_authorization a on a.control_id = i.control_id
                join harness_thread anchor on anchor.session_id = a.session_id and anchor.id = a.thread_id and (anchor.id = i.id or (i.kind = 'COMPACTION' and anchor.id = i.parent_id and anchor.root_thread_id = i.root_id))
                join environment e on e.id=case
                  when a.driver_id='local' then a.environment_id
                end
                """)
        .param("ids", threadIds)
        .query((rs, row) -> Map.entry(rs.getObject("id", Long.class), rs.getString("name")))
        .list()
        .forEach(entry -> names.put(entry.getKey(), entry.getValue()));
    return Map.copyOf(names);
  }
}
