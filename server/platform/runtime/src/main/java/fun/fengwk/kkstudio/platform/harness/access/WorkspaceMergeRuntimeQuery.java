package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Narrow JDBC facts for merge admission and completion; never performs host I/O. */
@Repository
public class WorkspaceMergeRuntimeQuery {
  private static final String THREAD_COLUMNS =
      "id, session_id, parent_thread_id, root_thread_id, kind, head_entry_id, execution_control";

  public record MergeThread(
      UUID id,
      UUID sessionId,
      @Nullable UUID parentThreadId,
      UUID rootThreadId,
      ThreadKind kind,
      UUID headEntryId,
      ThreadExecutionControl executionControl) {
    public boolean isPublicRoot() {
      return parentThreadId == null && rootThreadId.equals(id) && kind == ThreadKind.USER;
    }
  }

  public record TurnEnd(UUID entryId, TurnEndOutcome outcome, @Nullable String reason) {}

  private final JdbcClient jdbc;

  public WorkspaceMergeRuntimeQuery(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** Locks public Thread rows in database UUID order and returns their committed columns. */
  public List<MergeThread> lockThreads(Collection<UUID> threadIds) {
    return queryThreads(threadIds, " for update");
  }

  public List<MergeThread> findThreads(Collection<UUID> threadIds) {
    return queryThreads(threadIds, "");
  }

  private List<MergeThread> queryThreads(Collection<UUID> threadIds, String suffix) {
    if (threadIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            "select "
                + THREAD_COLUMNS
                + " from harness_thread where id in (:ids) order by id"
                + suffix)
        .param("ids", threadIds)
        .query(
            (rs, row) ->
                new MergeThread(
                    rs.getObject("id", UUID.class),
                    rs.getObject("session_id", UUID.class),
                    rs.getObject("parent_thread_id", UUID.class),
                    rs.getObject("root_thread_id", UUID.class),
                    ThreadKind.valueOf(rs.getString("kind")),
                    rs.getObject("head_entry_id", UUID.class),
                    ThreadExecutionControl.valueOf(rs.getString("execution_control"))))
        .list();
  }

  public Optional<TurnEnd> findTurnEnd(UUID ownerThreadId, UUID turnId) {
    return jdbc.sql(
            """
            select e.id as end_entry_id, e.payload ->> 'outcome' as outcome,
                   e.payload ->> 'reason' as reason
            from harness_entry s
            join harness_entry e on e.session_id = s.session_id and e.kind = 'TURN_END'
              and e.payload #>> '{turnStartEntryId}' = s.id::text
            where s.kind = 'TURN_START'
              and s.payload #>> '{ownerThreadId}' = cast(:thread as text)
              and s.payload #>> '{identity,turnId}' = cast(:turn as text)
            order by e.sequence desc limit 1
            """)
        .param("thread", Objects.requireNonNull(ownerThreadId, "ownerThreadId"))
        .param("turn", Objects.requireNonNull(turnId, "turnId"))
        .query(
            (rs, row) ->
                new TurnEnd(
                    rs.getObject("end_entry_id", UUID.class),
                    TurnEndOutcome.valueOf(rs.getString("outcome")),
                    rs.getString("reason")))
        .optional();
  }

  public boolean isCommandCancelled(UUID threadId, long commandSequence) {
    return jdbc.sql(
            """
            select cancelled_at is not null from harness_thread_command
            where thread_id = :thread and sequence = :sequence
            """)
        .param("thread", Objects.requireNonNull(threadId, "threadId"))
        .param("sequence", commandSequence)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }
}
