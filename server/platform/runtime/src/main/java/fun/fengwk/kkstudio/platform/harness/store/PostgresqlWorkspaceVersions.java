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
  public Optional<String> findCommit(UUID sessionId, UUID turnEndEntryId) {
    return jdbc.sql(
            """
            select commit_id from workspace_checkpoint
            where session_id = :sessionId and turn_end_entry_id = :turnEndEntryId
              and commit_id is not null
            """)
        .param("sessionId", Objects.requireNonNull(sessionId, "sessionId"))
        .param("turnEndEntryId", Objects.requireNonNull(turnEndEntryId, "turnEndEntryId"))
        .query(String.class)
        .optional();
  }

  @Override
  public Optional<String> findMissingReason(UUID sessionId, UUID turnEndEntryId) {
    return jdbc.sql(
            """
            select unavailable_reason from workspace_checkpoint
            where session_id = :sessionId and turn_end_entry_id = :turnEndEntryId
              and unavailable_reason is not null
            """)
        .param("sessionId", Objects.requireNonNull(sessionId, "sessionId"))
        .param("turnEndEntryId", Objects.requireNonNull(turnEndEntryId, "turnEndEntryId"))
        .query(String.class)
        .optional();
  }
}
