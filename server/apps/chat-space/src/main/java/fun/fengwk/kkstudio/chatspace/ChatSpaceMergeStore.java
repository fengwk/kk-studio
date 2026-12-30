package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatus;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Previous;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/** Owns all SQL reads and writes of {@code chat_space_merge} and merge occupancy counts. */
@Repository
public class ChatSpaceMergeStore {
  private static final String COLUMNS =
      "id, space_id, session_id, actor_user_id, source_thread_id, target_thread_id, "
          + "source_head_entry_id, target_head_entry_id, source_commit, target_before, target_after, "
          + "agent_id, instructions, status, control_id, prepare_attempt, reason, request_hash";

  public record Row(
      Long id,
      Long spaceId,
      Long sessionId,
      Long actor,
      Long sourceThreadId,
      Long targetThreadId,
      Long sourceHeadEntryId,
      Long targetHeadEntryId,
      @Nullable String sourceCommit,
      @Nullable String targetBefore,
      @Nullable String targetAfter,
      Long agentId,
      String instructions,
      ChatSpaceMergeStatus status,
      @Nullable Long controlId,
      int prepareAttempt,
      @Nullable String reason,
      String requestHash) {}

  private final JdbcClient jdbc;

  public ChatSpaceMergeStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public void insertPreparing(UUID idempotencyKey, Row row) {
    jdbc.sql(
            """
            insert into chat_space_merge
              (id, space_id, session_id, actor_user_id, idempotency_key, request_hash,
               source_thread_id, target_thread_id, source_head_entry_id,
               target_head_entry_id, agent_id, instructions, status)
            values (:id, :space, :session, :actor, :key, :hash, :source, :target,
                    :sourceHead, :targetHead, :agent, :instructions, 'PREPARING')
            """)
        .param("id", row.id())
        .param("space", row.spaceId())
        .param("session", row.sessionId())
        .param("actor", row.actor())
        .param("key", idempotencyKey)
        .param("hash", row.requestHash())
        .param("source", row.sourceThreadId())
        .param("target", row.targetThreadId())
        .param("sourceHead", row.sourceHeadEntryId())
        .param("targetHead", row.targetHeadEntryId())
        .param("agent", row.agentId())
        .param("instructions", row.instructions())
        .update();
  }

  public Optional<Row> findById(Long id) {
    return jdbc.sql("select " + COLUMNS + " from chat_space_merge where id = :id")
        .param("id", id)
        .query(ChatSpaceMergeStore::map)
        .optional();
  }

  public Optional<Row> lockById(Long id) {
    return jdbc.sql("select " + COLUMNS + " from chat_space_merge where id = :id for update")
        .param("id", id)
        .query(ChatSpaceMergeStore::map)
        .optional();
  }

  public Optional<Row> findByKey(Long spaceId, UUID key) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_merge where space_id = :space and idempotency_key = :key")
        .param("space", spaceId)
        .param("key", key)
        .query(ChatSpaceMergeStore::map)
        .optional();
  }

  public Optional<Row> findLatest(Long spaceId, Long sessionId, Long threadId, boolean active) {
    String predicate =
        active
            ? "and status in ('PREPARING', 'EXECUTING')"
            : "and status in ('COMPLETED', 'STOPPED', 'FAILED')";
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_merge where space_id = :space and session_id = :session"
                + " and (source_thread_id = :thread or target_thread_id = :thread) "
                + predicate
                + " order by created_at desc, id desc limit 1")
        .param("space", spaceId)
        .param("session", sessionId)
        .param("thread", threadId)
        .query(ChatSpaceMergeStore::map)
        .optional();
  }

  public void setSnapshots(Long id, String sourceCommit, String targetBefore) {
    jdbc.sql(
            """
            update chat_space_merge
            set source_commit = :sourceCommit, target_before = :targetBefore,
                updated_at = current_timestamp
            where id = :id and status = 'PREPARING'
            """)
        .param("sourceCommit", sourceCommit)
        .param("targetBefore", targetBefore)
        .param("id", id)
        .update();
  }

  public int markExecuting(Long id, Long controlId) {
    return jdbc.sql(
            """
            update chat_space_merge
            set status = 'EXECUTING', control_id = :control, updated_at = current_timestamp
            where id = :id and status = 'PREPARING'
            """)
        .param("control", controlId)
        .param("id", id)
        .update();
  }

  public void setPrepareAttempt(Long id, int attempt) {
    jdbc.sql(
            """
            update chat_space_merge
            set prepare_attempt = :attempt, updated_at = current_timestamp
            where id = :id and status = 'PREPARING'
            """)
        .param("attempt", attempt)
        .param("id", id)
        .update();
  }

  public int failPreparing(Long id, String reason) {
    return jdbc.sql(
            """
            update chat_space_merge
            set status = 'FAILED', reason = :reason, updated_at = current_timestamp
            where id = :id and status = 'PREPARING'
            """)
        .param("reason", reason)
        .param("id", id)
        .update();
  }

  public int settleExecuting(
      Long id, ChatSpaceMergeStatus status, @Nullable String targetAfter, @Nullable String reason) {
    return jdbc.sql(
            """
            update chat_space_merge
            set status = :status, target_after = :targetAfter, reason = :reason,
                updated_at = current_timestamp
            where id = :id and status = 'EXECUTING'
            """)
        .param("status", status.name())
        .param("targetAfter", targetAfter)
        .param("reason", reason)
        .param("id", id)
        .update();
  }

  public boolean hasOccupancy(Long operationId, Long sourceThreadId, Long targetThreadId) {
    long total =
        jdbc.sql("select count(*) from chat_space_thread_operation where operation_id = :operation")
            .param("operation", operationId)
            .query(Long.class)
            .single();
    long matching =
        jdbc.sql(
                """
                select count(*) from chat_space_thread_operation
                where operation_id = :operation and kind = :kind
                  and (thread_id = :source or thread_id = :target)
                """)
            .param("operation", operationId)
            .param("kind", ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE)
            .param("source", sourceThreadId)
            .param("target", targetThreadId)
            .query(Long.class)
            .single();
    return total == 2 && matching == 2;
  }

  public Optional<Previous> previous(
      Long sourceThreadId, Long targetThreadId, Long excludeMergeId) {
    return jdbc.sql(
            """
            select source_commit, target_before, target_after, status from chat_space_merge
            where source_thread_id = :source and target_thread_id = :target and id <> :id
              and status in ('COMPLETED', 'STOPPED', 'FAILED')
              and source_commit is not null and target_before is not null
            order by created_at desc, id desc limit 1
            """)
        .param("source", sourceThreadId)
        .param("target", targetThreadId)
        .param("id", excludeMergeId)
        .query(
            (rs, index) ->
                new Previous(
                    rs.getString("source_commit"),
                    rs.getString("target_before"),
                    rs.getString("target_after"),
                    rs.getString("status")))
        .optional();
  }

  private static Row map(ResultSet rs, int row) throws SQLException {
    return new Row(
        rs.getObject("id", Long.class),
        rs.getObject("space_id", Long.class),
        rs.getObject("session_id", Long.class),
        rs.getObject("actor_user_id", Long.class),
        rs.getObject("source_thread_id", Long.class),
        rs.getObject("target_thread_id", Long.class),
        rs.getObject("source_head_entry_id", Long.class),
        rs.getObject("target_head_entry_id", Long.class),
        rs.getString("source_commit"),
        rs.getString("target_before"),
        rs.getString("target_after"),
        rs.getObject("agent_id", Long.class),
        rs.getString("instructions"),
        ChatSpaceMergeStatus.valueOf(rs.getString("status")),
        rs.getObject("control_id", Long.class),
        rs.getInt("prepare_attempt"),
        rs.getString("reason"),
        rs.getString("request_hash"));
  }
}
