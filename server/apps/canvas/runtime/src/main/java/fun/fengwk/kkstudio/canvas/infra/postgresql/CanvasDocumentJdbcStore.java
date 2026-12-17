package fun.fengwk.kkstudio.canvas.infra.postgresql;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** {@code canvas_document} 的原子 SQL 入口。 */
@Repository
public class CanvasDocumentJdbcStore {

  private static final String COLUMNS = "id, title, revision, created_at, updated_at";

  private static final RowMapper<CanvasDocumentDO> ROW_MAPPER =
      (resultSet, rowNumber) -> {
        CanvasDocumentDO document = new CanvasDocumentDO();
        document.setId(resultSet.getObject("id", UUID.class));
        document.setTitle(resultSet.getString("title"));
        document.setRevision(resultSet.getLong("revision"));
        document.setCreatedAt(resultSet.getObject("created_at", OffsetDateTime.class));
        document.setUpdatedAt(resultSet.getObject("updated_at", OffsetDateTime.class));
        return document;
      };

  private final JdbcClient jdbc;

  public CanvasDocumentJdbcStore(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  public int insert(CanvasDocumentDO document) {
    return jdbc.sql(
            """
            insert into canvas_document (id, title, revision, created_at, updated_at)
            values (:id, :title, 0, current_timestamp, current_timestamp)
            on conflict (id) do nothing
            """)
        .param("id", document.getId())
        .param("title", document.getTitle())
        .update();
  }

  List<CanvasDocumentDO> findByIds(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbc.sql("select " + COLUMNS + " from canvas_document where id in (:ids)")
        .param("ids", ids)
        .query(ROW_MAPPER)
        .list();
  }

  int rename(UUID id, String title) {
    return jdbc.sql(
            """
        update canvas_document set title = :title, updated_at = greatest(updated_at, clock_timestamp())
        where id = :id
        """)
        .param("id", id)
        .param("title", title)
        .update();
  }

  int rename(UUID id, String title, long expectedRevision) {
    return jdbc.sql(
            """
            update canvas_document
            set title = :title, updated_at = greatest(updated_at, clock_timestamp())
            where id = :id and revision = :expectedRevision
            """)
        .param("id", id)
        .param("title", title)
        .param("expectedRevision", expectedRevision)
        .update();
  }

  int deleteById(UUID id) {
    return jdbc.sql("delete from canvas_document where id = :id").param("id", id).update();
  }

  public Optional<CanvasDocumentDO> findById(UUID id) {
    return jdbc.sql("select " + COLUMNS + " from canvas_document where id = :id")
        .param("id", id)
        .query(ROW_MAPPER)
        .optional();
  }

  public Optional<CanvasDocumentDO> findByIdForUpdate(UUID id) {
    return jdbc.sql("select " + COLUMNS + " from canvas_document where id = :id for update")
        .param("id", id)
        .query(ROW_MAPPER)
        .optional();
  }

  /** CAS 推进同步位置：仅当当前 revision 等于 expected 时前进，返回受影响行数。 */
  public int advanceRevision(UUID id, long expectedRevision, long newRevision) {
    return jdbc.sql(
            """
            update canvas_document
            set revision = :newRevision, updated_at = greatest(updated_at, clock_timestamp())
            where id = :id and revision = :expectedRevision
            """)
        .param("id", id)
        .param("expectedRevision", expectedRevision)
        .param("newRevision", newRevision)
        .update();
  }
}
