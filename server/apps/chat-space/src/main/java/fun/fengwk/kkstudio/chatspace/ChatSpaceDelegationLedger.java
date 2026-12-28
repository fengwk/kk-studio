package fun.fengwk.kkstudio.chatspace;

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
      UUID sourceControlId,
      UUID commandKey,
      String requestHash,
      @Nullable UUID sourceThreadId,
      UUID actorId,
      UUID spaceId,
      UUID targetThreadId,
      long targetSequence,
      UUID targetControlId,
      boolean startsControl) {}

  private final JdbcClient jdbc;

  public ChatSpaceDelegationLedger(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(Entry entry) {
    jdbc.sql(
            """
        insert into chat_space_delegation (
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

  public Optional<Entry> findByKey(UUID sourceControlId, UUID commandKey) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation"
                + " where source_control_id = :source and command_key = :key")
        .param("source", sourceControlId)
        .param("key", commandKey)
        .query(this::map)
        .optional();
  }

  public boolean isDelegatedTargetControl(UUID targetControlId) {
    return jdbc.sql(
            "select exists(select 1 from chat_space_delegation where target_control_id = :id)")
        .param("id", targetControlId)
        .query(Boolean.class)
        .single();
  }

  public List<Entry> listBySourceControl(UUID sourceControlId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation where source_control_id = :source"
                + " order by created_at, target_thread_id, target_sequence")
        .param("source", sourceControlId)
        .query(this::map)
        .list();
  }

  public Optional<Entry> findCommand(
      UUID sourceControlId, UUID actorId, UUID targetThreadId, long sequence) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation where source_control_id = :source"
                + " and actor_user_id = :actor and target_thread_id = :target"
                + " and target_sequence = :sequence")
        .param("source", sourceControlId)
        .param("actor", actorId)
        .param("target", targetThreadId)
        .param("sequence", sequence)
        .query(this::map)
        .optional();
  }

  public Optional<Entry> findStoppableControl(
      UUID sourceControlId, UUID actorId, UUID targetThreadId, UUID controlId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation where source_control_id = :source"
                + " and actor_user_id = :actor and target_thread_id = :target"
                + " and target_control_id = :control and starts_control")
        .param("source", sourceControlId)
        .param("actor", actorId)
        .param("target", targetThreadId)
        .param("control", controlId)
        .query(this::map)
        .optional();
  }

  private Entry map(ResultSet rs, int row) throws SQLException {
    return new Entry(
        rs.getObject("source_control_id", UUID.class),
        rs.getObject("command_key", UUID.class),
        rs.getString("request_hash").trim(),
        rs.getObject("source_thread_id", UUID.class),
        rs.getObject("actor_user_id", UUID.class),
        rs.getObject("space_id", UUID.class),
        rs.getObject("target_thread_id", UUID.class),
        rs.getLong("target_sequence"),
        rs.getObject("target_control_id", UUID.class),
        rs.getBoolean("starts_control"));
  }
}
