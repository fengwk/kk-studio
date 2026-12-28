package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persists explicit delegation control links; never owns a Run or Task lifecycle. */
@Repository
public class ChatSpaceDelegationLedger {
  private static final String COLUMNS =
      "source_thread_id, command_key, source_control_id, actor_user_id, space_id,"
          + " target_thread_id, target_sequence, target_control_id";

  public record Entry(
      UUID sourceThreadId,
      UUID commandKey,
      UUID sourceControlId,
      UUID actorId,
      UUID spaceId,
      UUID targetThreadId,
      long targetSequence,
      UUID targetControlId) {}

  private final JdbcClient jdbc;

  public ChatSpaceDelegationLedger(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(Entry entry) {
    jdbc.sql(
            """
        insert into chat_space_delegation (
          source_thread_id, command_key, source_control_id, actor_user_id, space_id,
          target_thread_id, target_sequence, target_control_id)
        values (:source, :key, :sourceControl, :actor, :space, :target, :sequence, :targetControl)
        on conflict (source_thread_id, command_key) do nothing
        """)
        .param("source", entry.sourceThreadId())
        .param("key", entry.commandKey())
        .param("sourceControl", entry.sourceControlId())
        .param("actor", entry.actorId())
        .param("space", entry.spaceId())
        .param("target", entry.targetThreadId())
        .param("sequence", entry.targetSequence())
        .param("targetControl", entry.targetControlId())
        .update();
  }

  public Optional<Entry> findByKey(UUID sourceThreadId, UUID commandKey) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation"
                + " where source_thread_id = :source and command_key = :key")
        .param("source", sourceThreadId)
        .param("key", commandKey)
        .query(this::map)
        .optional();
  }

  public boolean isDelegatedTarget(UUID targetThreadId) {
    return jdbc.sql(
            "select exists(select 1 from chat_space_delegation where target_thread_id = :id)")
        .param("id", targetThreadId)
        .query(Boolean.class)
        .single();
  }

  public List<Entry> listBySource(UUID sourceThreadId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation where source_thread_id = :source"
                + " order by created_at, target_thread_id, target_sequence")
        .param("source", sourceThreadId)
        .query(this::map)
        .list();
  }

  public Optional<Entry> findCommand(
      UUID sourceThreadId, UUID actorId, UUID targetThreadId, long sequence) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation where source_thread_id = :source"
                + " and actor_user_id = :actor and target_thread_id = :target"
                + " and target_sequence = :sequence")
        .param("source", sourceThreadId)
        .param("actor", actorId)
        .param("target", targetThreadId)
        .param("sequence", sequence)
        .query(this::map)
        .optional();
  }

  public Optional<Entry> findControl(
      UUID sourceThreadId, UUID actorId, UUID targetThreadId, UUID controlId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_delegation where source_thread_id = :source"
                + " and actor_user_id = :actor and target_thread_id = :target"
                + " and target_control_id = :control order by created_at, command_key limit 1")
        .param("source", sourceThreadId)
        .param("actor", actorId)
        .param("target", targetThreadId)
        .param("control", controlId)
        .query(this::map)
        .optional();
  }

  private Entry map(ResultSet rs, int row) throws SQLException {
    return new Entry(
        rs.getObject("source_thread_id", UUID.class),
        rs.getObject("command_key", UUID.class),
        rs.getObject("source_control_id", UUID.class),
        rs.getObject("actor_user_id", UUID.class),
        rs.getObject("space_id", UUID.class),
        rs.getObject("target_thread_id", UUID.class),
        rs.getLong("target_sequence"),
        rs.getObject("target_control_id", UUID.class));
  }
}
