package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Reads workspace checkpoint associations from the caller's JDBC context. */
@Repository
public class PostgresqlWorkspaceVersions implements WorkspaceVersions {
  private final JdbcClient jdbc;

  public PostgresqlWorkspaceVersions(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  @Override
  public Optional<Snapshot> findSnapshot(UUID sessionId, UUID turnEndEntryId) {
    return jdbc.sql(
            """
            select commit_id, unavailable_reason from workspace_checkpoint
            where session_id = :sessionId and turn_end_entry_id = :turnEndEntryId
            """)
        .param("sessionId", Objects.requireNonNull(sessionId, "sessionId"))
        .param("turnEndEntryId", Objects.requireNonNull(turnEndEntryId, "turnEndEntryId"))
        .query(
            (rs, rowNum) ->
                new Snapshot(rs.getString("commit_id"), rs.getString("unavailable_reason")))
        .optional();
  }

  @Override
  public boolean isPending(UUID threadId) {
    return Boolean.TRUE.equals(
        jdbc.sql(
                "select exists (select 1 from workspace_checkpoint where thread_id = :threadId and "
                    + WorkspaceCheckpoints.PENDING_PREDICATE
                    + ")")
            .param("threadId", Objects.requireNonNull(threadId, "threadId"))
            .query(Boolean.class)
            .optional()
            .orElse(false));
  }
}
