package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentItemDTO;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentToolDTO;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads what native subagents did. Branches of a session share its history, so they also share the
 * subagents; the caller authorizes the Thread.
 */
@Repository
public class LocalSubagentQuery {
  private static final RowMapper<LocalSubagentDTO> SUBAGENT = LocalSubagentQuery::subagent;
  private final JdbcTemplate jdbc;

  public LocalSubagentQuery(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public List<LocalSubagentDTO> list(UUID threadId) {
    return jdbc.query(
        """
        select s.* from local_subagent s
        join harness_thread t on t.session_id = s.session_id
        where t.id = ? order by s.created_at, s.run_id, s.subagent_id
        """,
        SUBAGENT,
        threadId);
  }

  public Optional<LocalSubagentContentDTO> content(
      UUID threadId, UUID runId, String subagentId, long afterRevision) {
    return jdbc
        .query(
            """
            select s.* from local_subagent s
            join harness_thread t on t.session_id = s.session_id
            where t.id = ? and s.run_id = ? and s.subagent_id = ?
            """,
            SUBAGENT,
            threadId,
            runId,
            subagentId)
        .stream()
        .findFirst()
        .map(subagent -> content(subagent, runId, afterRevision));
  }

  private LocalSubagentContentDTO content(
      LocalSubagentDTO subagent, UUID runId, long afterRevision) {
    var latest = new long[] {afterRevision};
    var items =
        jdbc.query(
            """
            select item_index, revision, kind, content from local_subagent_item
            where run_id = ? and subagent_id = ? and revision > ? order by item_index
            """,
            (rs, row) -> {
              latest[0] = Math.max(latest[0], rs.getLong("revision"));
              return item(rs);
            },
            runId,
            subagent.subagentId(),
            afterRevision);
    return new LocalSubagentContentDTO(subagent, latest[0], items);
  }

  private static LocalSubagentItemDTO item(ResultSet rs) throws SQLException {
    var kind = LocalSubagentItemDTO.Kind.valueOf(rs.getString("kind"));
    var content = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, rs.getString("content"));
    boolean tool = kind == LocalSubagentItemDTO.Kind.TOOL;
    return new LocalSubagentItemDTO(
        rs.getInt("item_index"),
        kind,
        tool ? null : content.required("text").asString(),
        tool ? HarnessJson.STRICT_DECIMAL.treeToValue(content, LocalSubagentToolDTO.class) : null);
  }

  private static LocalSubagentDTO subagent(ResultSet rs, int row) throws SQLException {
    return new LocalSubagentDTO(
        rs.getString("run_id"),
        rs.getString("subagent_id"),
        rs.getString("parent_id"),
        rs.getString("tool_call_id"),
        rs.getString("title"),
        LocalSubagentDTO.Status.valueOf(rs.getString("status")),
        rs.getBoolean("incomplete"),
        instant(rs, "created_at"),
        instant(rs, "ended_at"));
  }

  private static @Nullable Instant instant(ResultSet rs, String column) throws SQLException {
    var value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
