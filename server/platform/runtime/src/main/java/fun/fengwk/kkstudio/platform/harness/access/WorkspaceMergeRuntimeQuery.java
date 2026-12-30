package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Narrow read-only JDBC facts for merge path and execution checks; locks use
 * ThreadOperationAdmission.
 */
@Repository
public class WorkspaceMergeRuntimeQuery {
  private static final String THREAD_COLUMNS =
      "id, session_id, parent_thread_id, root_thread_id, kind, head_entry_id, execution_control";
  private static final String PATH_CTE =
      """
      with recursive path as (
          select e.session_id, e.id, e.parent_entry_id, e.sequence, e.kind, e.payload
          from harness_thread t
          join harness_entry e on e.id = t.head_entry_id and e.session_id = t.session_id
          where t.id = :target
          union all
          select p.session_id, p.id, p.parent_entry_id, p.sequence, p.kind, p.payload
          from path c
          join harness_entry p on p.session_id = c.session_id and p.id = c.parent_entry_id
          where p.sequence < c.sequence
      )
      """;

  public record MergeThread(
      Long id,
      Long sessionId,
      @Nullable Long parentThreadId,
      Long rootThreadId,
      ThreadKind kind,
      Long headEntryId,
      ThreadExecutionControl executionControl) {
    public boolean isPublicRoot() {
      return parentThreadId == null && rootThreadId.equals(id) && kind == ThreadKind.USER;
    }
  }

  public record MergeCommand(
      boolean applied,
      boolean cancelled,
      @Nullable Long appliedEntryId,
      @Nullable UUID stopRequestId) {}

  /**
   * A STOP, TURN_END, COMPACTION_END or NATIVE_TERMINAL boundary on the target branch's current
   * canonical path.
   */
  public record PathBoundary(
      Long entryId,
      String kind,
      @Nullable String outcome,
      @Nullable String reason,
      @Nullable Long checkpointEntryId) {}

  private final JdbcClient jdbc;

  public WorkspaceMergeRuntimeQuery(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** Plain read used only while caller holds canonical ThreadOperationAdmission locks. */
  public List<MergeThread> findThreads(Collection<Long> threadIds) {
    if (threadIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            "select " + THREAD_COLUMNS + " from harness_thread where id in (:ids) order by id")
        .param("ids", threadIds)
        .query(
            (rs, row) ->
                new MergeThread(
                    rs.getObject("id", Long.class),
                    rs.getObject("session_id", Long.class),
                    rs.getObject("parent_thread_id", Long.class),
                    rs.getObject("root_thread_id", Long.class),
                    ThreadKind.valueOf(rs.getString("kind")),
                    rs.getObject("head_entry_id", Long.class),
                    ThreadExecutionControl.valueOf(rs.getString("execution_control"))))
        .list();
  }

  public Optional<MergeCommand> findCommand(Long targetThreadId, UUID commandKey) {
    return jdbc.sql(
            """
            select applied_entry_id, cancelled_at is not null as cancelled, stop_request_id
            from harness_thread_command
            where thread_id = :target and key_kind = 'MERGE' and idempotency_key = :commandKey
            """)
        .param("target", Objects.requireNonNull(targetThreadId, "targetThreadId"))
        .param("commandKey", Objects.requireNonNull(commandKey, "commandKey"))
        .query(
            (rs, row) -> {
              Long appliedEntryId = rs.getObject("applied_entry_id", Long.class);
              return new MergeCommand(
                  appliedEntryId != null,
                  rs.getBoolean("cancelled"),
                  appliedEntryId,
                  rs.getObject("stop_request_id", UUID.class));
            })
        .optional();
  }

  /** Resolves a Stop receipt's boundary only when that boundary lies on the target current path. */
  public Optional<PathBoundary> findStopBoundary(Long targetThreadId, UUID stopRequestId) {
    return jdbc.sql(
            PATH_CTE
                + """
                select b.id as entry_id, b.kind,
                       case when b.kind = 'TURN_END' then b.payload ->> 'outcome' else 'STOPPED' end as outcome,
                       b.payload ->> 'reason' as reason, cp.checkpoint_entry_id
                from harness_thread_stop_receipt r
                join path b on b.id = r.stop_boundary_entry_id
                left join lateral (
                    select t.id as checkpoint_entry_id from path t
                    where t.kind = 'TURN_END' and t.sequence <= b.sequence
                    order by t.sequence desc limit 1
                ) cp on true
                where r.thread_id = :target and r.stop_request_id = :stopRequest
                """)
        .param("target", Objects.requireNonNull(targetThreadId, "targetThreadId"))
        .param("stopRequest", Objects.requireNonNull(stopRequestId, "stopRequestId"))
        .query(WorkspaceMergeRuntimeQuery::mapBoundary)
        .optional();
  }

  /**
   * Latest merge control boundary on the target current path only. Continuation turns share the
   * accepted control identity, and later non-model STOP entries outrank earlier TURN_END results.
   * Unrelated branches' CANCELLED/HISTORY_CUT entries are excluded by the path CTE.
   */
  public Optional<PathBoundary> findLatestControlBoundary(Long targetThreadId, Long controlId) {
    return jdbc.sql(
            PATH_CTE
                + """
                , merge_starts as (
                    select p.id, p.sequence from path p
                    where p.kind in ('TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH')
                      and p.payload #>> '{ownerThreadId}' = cast(:target as text)
                      and p.payload ->> 'identity' = cast(:control as text)
                ), candidates as (
                    select e.sequence as seq, e.id as entry_id, e.kind,
                           e.payload ->> 'outcome' as outcome, e.payload ->> 'reason' as reason
                    from path e
                    where e.kind in ('TURN_END', 'COMPACTION_END')
                      and exists (
                        select 1 from merge_starts m
                        where cast(m.id as text) = coalesce(
                            e.payload ->> 'turnStartEntryId', e.payload ->> 'compactionStartEntryId')
                      )
                    union all
                    select e.sequence, e.id, e.kind,
                           case e.payload ->> 'status' when 'SUCCEEDED' then 'COMPLETED'
                                else e.payload ->> 'status' end,
                           e.payload #>> '{error,code}'
                    from path e
                    where e.kind = 'NATIVE_TERMINAL'
                      and e.payload #>> '{ownerThreadId}' = cast(:target as text)
                      and e.payload ->> 'identity' = cast(:control as text)
                    union all
                    select s.sequence, s.id, 'STOP', 'STOPPED', s.payload ->> 'reason'
                    from path s
                    where s.kind = 'STOP'
                      and s.sequence > (select min(m.sequence) from merge_starts m)
                )
                select b.entry_id, b.kind, b.outcome, b.reason, cp.checkpoint_entry_id
                from candidates b
                left join lateral (
                    select t.id as checkpoint_entry_id from path t
                    where t.kind = 'TURN_END' and t.sequence <= b.seq
                    order by t.sequence desc limit 1
                ) cp on true
                order by b.seq desc limit 1
                """)
        .param("target", Objects.requireNonNull(targetThreadId, "targetThreadId"))
        .param("control", Objects.requireNonNull(controlId, "controlId"))
        .query(WorkspaceMergeRuntimeQuery::mapBoundary)
        .optional();
  }

  public boolean isOnTargetPath(Long targetThreadId, Long entryId) {
    return jdbc.sql(PATH_CTE + "select 1 from path where id = :entry")
        .param("target", Objects.requireNonNull(targetThreadId, "targetThreadId"))
        .param("entry", Objects.requireNonNull(entryId, "entryId"))
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  private static PathBoundary mapBoundary(ResultSet rs, int row) throws SQLException {
    return new PathBoundary(
        rs.getObject("entry_id", Long.class),
        rs.getString("kind"),
        rs.getString("outcome"),
        rs.getString("reason"),
        rs.getObject("checkpoint_entry_id", Long.class));
  }
}
