package fun.fengwk.kkstudio.platform.storage.persistence;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * {@code storage_blob} 的 JdbcClient 仓库：去重、引用计数与两阶段删除的原子操作。
 *
 * <p>引用计数是 blob 生命周期的唯一事实：正数表示可保留，零表示待删除。条件 UPDATE 由数据库行锁串行化并发 retain/release，应用层不持有长事务；去重插入或
 * retain 由正引用部分唯一索引的 {@code on conflict do update} 原子完成。
 */
@Repository
public class StorageBlobRepository {

  private static final String COLUMNS =
      "id, sha256, size_bytes, media_type, width, height, duration_ms, ref_count, "
          + "created_at, updated_at";

  private static final String INSERT_ACTIVE_SQL =
      """
      insert into storage_blob (
          id, sha256, size_bytes, media_type, width, height, duration_ms,
          ref_count, created_at, updated_at
      ) values (
          :id, :sha256, :sizeBytes, :mediaType, :width, :height, :durationMs,
          1, current_timestamp, current_timestamp
      )
      on conflict (sha256, size_bytes) where ref_count > 0
      do update set ref_count = storage_blob.ref_count + 1, updated_at = current_timestamp
      returning id
      """;

  private static final RowMapper<StorageBlob> ROW_MAPPER = StorageBlobRepository::mapRow;

  private final JdbcClient jdbcClient;

  public StorageBlobRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  public Map<UUID, StorageBlob> getByIds(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    return jdbcClient
        .sql("select " + COLUMNS + " from storage_blob where id in (:ids)")
        .param("ids", ids)
        .query(ROW_MAPPER)
        .list()
        .stream()
        .collect(Collectors.toMap(StorageBlob::getId, Function.identity()));
  }

  /**
   * 按 ID 升序锁定给定 Blob 行及它们全部派生视图 Blob 行。
   *
   * <p>锁强度与引用计数更新一致：阻塞其他计数写入，但不与外键检查的 {@code KEY SHARE} 冲突，因此引用行的插入不受锁序约束。
   */
  public void lockByIdsAndImageViews(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            """
            with recursive requested(id) as (
                select id from storage_blob where id in (:ids)
                union
                select v.view_blob_id from storage_image_model_view v
                join requested r on v.source_blob_id = r.id
            )
            select b.id from storage_blob b
            join requested r on r.id = b.id
            order by b.id
            for no key update of b
            """)
        .param("ids", ids)
        .query(UUID.class)
        .list();
  }

  public StorageBlob getById(UUID id) {
    return jdbcClient
        .sql("select " + COLUMNS + " from storage_blob where id = :id")
        .param("id", id)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  public ImageModelView getImageModelView(UUID sourceBlobId, ImageInputTier tier) {
    return jdbcClient
        .sql(
            "select source_blob_id, image_tier, view_blob_id, original_width, original_height, "
                + "display_width, display_height from storage_image_model_view "
                + "where source_blob_id = :sourceBlobId and image_tier = :imageTier")
        .param("sourceBlobId", sourceBlobId)
        .param("imageTier", tier.wireName())
        .query(
            (rs, rowNum) ->
                new ImageModelView(
                    rs.getObject("source_blob_id", UUID.class),
                    ImageInputTier.fromWireName(rs.getString("image_tier")),
                    rs.getObject("view_blob_id", UUID.class),
                    rs.getInt("original_width"),
                    rs.getInt("original_height"),
                    rs.getInt("display_width"),
                    rs.getInt("display_height")))
        .optional()
        .orElse(null);
  }

  /** 在锁住 ACTIVE 原始 blob 后注册唯一档位视图；成功时由调用方持有一份 view blob 引用。 */
  public boolean insertImageModelView(ImageModelView view) {
    UUID sourceBlobId = view.sourceBlobId();
    boolean sourceActive =
        jdbcClient
            .sql(
                "select id from storage_blob where id = :sourceBlobId and ref_count > 0 "
                    + "for no key update")
            .param("sourceBlobId", sourceBlobId)
            .query(UUID.class)
            .optional()
            .isPresent();
    if (!sourceActive) {
      throw new IllegalStateException("source image blob is no longer active: " + sourceBlobId);
    }
    return jdbcClient
        .sql(
            "insert into storage_image_model_view (source_blob_id, image_tier, view_blob_id, "
                + "original_width, original_height, display_width, display_height) "
                + "values (:sourceBlobId, :imageTier, :viewBlobId, :originalWidth, "
                + ":originalHeight, :displayWidth, :displayHeight) "
                + "on conflict (source_blob_id, image_tier) do nothing returning source_blob_id")
        .param("sourceBlobId", sourceBlobId)
        .param("imageTier", view.tier().wireName())
        .param("viewBlobId", view.viewBlobId())
        .param("originalWidth", view.originalWidth())
        .param("originalHeight", view.originalHeight())
        .param("displayWidth", view.displayWidth())
        .param("displayHeight", view.displayHeight())
        .query(UUID.class)
        .optional()
        .isPresent();
  }

  /** Source进入 DELETING 时移除其视图关系并返回各 relation 所拥有的 view blob 引用。 */
  public List<UUID> deleteImageModelViews(UUID sourceBlobId) {
    return jdbcClient
        .sql(
            "delete from storage_image_model_view where source_blob_id = :sourceBlobId "
                + "returning view_blob_id")
        .param("sourceBlobId", sourceBlobId)
        .query(UUID.class)
        .list();
  }

  /** 原子插入候选或 retain 同内容的 ACTIVE 行，返回实际取得引用的 blob id。 */
  public UUID retainOrInsertActive(StorageBlob blob) {
    return bindBlob(jdbcClient.sql(INSERT_ACTIVE_SQL), blob).query(UUID.class).single();
  }

  /** 原子 retain：仅当行仍有正引用时 {@code ref_count + 1}，否则返回 false。 */
  public boolean incrementRefCount(UUID id) {
    return jdbcClient
            .sql(
                """
                update storage_blob
                set ref_count = ref_count + 1, updated_at = current_timestamp
                where id = :id and ref_count > 0
                """)
            .param("id", id)
            .update()
        == 1;
  }

  /** 原子 release：仅当 {@code ref_count > 0} 时减一；零引用即派生为 DELETING。 */
  public boolean releaseOnce(UUID id) {
    return jdbcClient
            .sql(
                """
                update storage_blob
                set ref_count = ref_count - 1, updated_at = current_timestamp
                where id = :id and ref_count > 0
                """)
            .param("id", id)
            .update()
        == 1;
  }

  /** 删除零引用行：仅在 S3 对象已删除后调用。 */
  public boolean deleteDeleting(UUID id) {
    return jdbcClient
            .sql("delete from storage_blob where id = :id and ref_count = 0")
            .param("id", id)
            .update()
        == 1;
  }

  /** 列出可清扫的 DELETING 行；仍被上传行引用的 Blob 等待 finalize，不占用清扫批次。 */
  public List<UUID> listDeletingIds(int limit) {
    return jdbcClient
        .sql(
            """
            select b.id from storage_blob b
            where b.ref_count = 0
              and not exists (select 1 from storage_upload u
                              where u.blob_id = b.id)
            order by b.updated_at limit :limit
            """)
        .param("limit", limit)
        .query(UUID.class)
        .list();
  }

  private JdbcClient.StatementSpec bindBlob(JdbcClient.StatementSpec statement, StorageBlob blob) {
    return statement
        .param("id", blob.getId())
        .param("sha256", blob.getSha256())
        .param("sizeBytes", blob.getSizeBytes())
        .param("mediaType", blob.getMediaType())
        .param("width", blob.getWidth())
        .param("height", blob.getHeight())
        .param("durationMs", blob.getDurationMs());
  }

  private static StorageBlob mapRow(ResultSet rs, int rowNum) throws SQLException {
    StorageBlob blob = new StorageBlob();
    blob.setId(rs.getObject("id", UUID.class));
    blob.setSha256(rs.getString("sha256"));
    blob.setSizeBytes(rs.getLong("size_bytes"));
    blob.setMediaType(rs.getString("media_type"));
    blob.setWidth(nullableLong(rs, "width"));
    blob.setHeight(nullableLong(rs, "height"));
    blob.setDurationMs(nullableLong(rs, "duration_ms"));
    blob.setRefCount(rs.getLong("ref_count"));
    blob.setCreatedAt(
        PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    blob.setUpdatedAt(
        PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    return blob;
  }

  public record ImageModelView(
      UUID sourceBlobId,
      ImageInputTier tier,
      UUID viewBlobId,
      int originalWidth,
      int originalHeight,
      int displayWidth,
      int displayHeight) {}

  /** {@code width}/{@code height}/{@code duration_ms} 可空，必须保留 NULL 语义而不是退化为 0。 */
  private static Long nullableLong(ResultSet rs, String column) throws SQLException {
    long value = rs.getLong(column);
    return rs.wasNull() ? null : value;
  }
}
