package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persists explicit per-control delegation links; never owns a Run or Task lifecycle. */
@Repository
public class ChatSpaceDelegationLedger {
  private static final String COLUMNS =
      "source_control_id, command_key, request_hash, source_thread_id, actor_user_id, space_id,"
          + " target_thread_id, target_sequence, target_control_id, starts_control";

  public record Entry(
      Long sourceControlId,
      UUID commandKey,
      String requestHash,
      @Nullable Long sourceThreadId,
      Long actorId,
      Long spaceId,
      Long targetThreadId,
      long targetSequence,
      Long targetControlId,
      boolean startsControl) {}

  private final JdbcClient jdbc;

  public ChatSpaceDelegationLedger(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Serializes admission for this source control until the business transaction ends. */
  void lockSourceControl(Long sourceControlId) {
    jdbc.sql("select 1 from pg_advisory_xact_lock(hashtextextended(:key, 0))")
        .param("key", "chat-space-delegation:" + sourceControlId)
        .query(Integer.class)
        .single();
  }

  public void insert(Entry entry) {
    jdbc.sql(
            """
        insert into space_command_dispatch (
          source_control_id, command_key, request_hash, source_thread_id, actor_user_id, space_id,
          target_thread_id, target_sequence, target_control_id, starts_control)
        values (:sourceControl, :key, :hash, :sourceThread, :actor, :space, :target, :sequence,
          :targetControl, :startsControl)
        """)
        .param("sourceControl", entry.sourceControlId())
        .param("key", entry.commandKey())
        .param("hash", entry.requestHash())
        .param("sourceThread", entry.sourceThreadId())
        .param("actor", entry.actorId())
        .param("space", entry.spaceId())
        .param("target", entry.targetThreadId())
        .param("sequence", entry.targetSequence())
        .param("targetControl", entry.targetControlId())
        .param("startsControl", entry.startsControl())
        .update();
  }

  public Optional<Entry> findByKey(Long sourceControlId, UUID commandKey) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from space_command_dispatch"
                + " where source_control_id = :source and command_key = :key")
        .param("source", sourceControlId)
        .param("key", commandKey)
        .query(this::map)
        .optional();
  }

  public boolean isDelegatedTargetControl(Long targetControlId) {
    return jdbc.sql(
            "select exists(select 1 from space_command_dispatch where target_control_id = :id)")
        .param("id", targetControlId)
        .query(Boolean.class)
        .single();
  }

  public List<Entry> listBySourceControl(Long sourceControlId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from space_command_dispatch where source_control_id = :source"
                + " order by created_at, target_thread_id, target_sequence")
        .param("source", sourceControlId)
        .query(this::map)
        .list();
  }

  private Entry map(ResultSet rs, int row) throws SQLException {
    return new Entry(
        rs.getObject("source_control_id", Long.class),
        rs.getObject("command_key", UUID.class),
        rs.getString("request_hash").trim(),
        rs.getObject("source_thread_id", Long.class),
        rs.getObject("actor_user_id", Long.class),
        rs.getObject("space_id", Long.class),
        rs.getObject("target_thread_id", Long.class),
        rs.getLong("target_sequence"),
        rs.getObject("target_control_id", Long.class),
        rs.getBoolean("starts_control"));
  }
}
