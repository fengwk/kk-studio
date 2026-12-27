package fun.fengwk.kkstudio.platform.storage.persistence;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageUpload;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code storage_upload} 的 BLOB 仓库：预约、complete 绑定与过期回收。
 *
 * <p>状态由 {@code blob_id} 表达：null = PENDING，非 null = READY；清理候选先被列出，再以 cleanup lease 精确 claim
 * 单行，最后把对象 I/O 移到事务外。过期没有持久化权威列，由调用方换算 {@code expiryCutoff}。
 */
@Repository
public class StorageUploadRepository {

  private static final String COLUMNS =
      "id, owner_user_id, candidate_blob_id, blob_id, filename, declared_media_type, declared_size_bytes, "
          + "declared_sha256, original_width, original_height, stored_width, "
          + "stored_height, presigned_put_expires_at, cleanup_requested_at, cleanup_lease_token, "
          + "cleanup_lease_until, created_at";

  private static final String SELECT_BY_ID_SQL =
      "select " + COLUMNS + " from storage_upload where id = :id";

  private static final String INSERT_SQL =
      """
      insert into storage_upload (
          id, owner_user_id, candidate_blob_id, blob_id, filename, declared_media_type,
          declared_size_bytes, declared_sha256, original_width, original_height,
          stored_width, stored_height, presigned_put_expires_at, created_at
      ) values (
          :id, :ownerUserId, :candidateBlobId, :blobId, :filename, :declaredMediaType,
          :declaredSize, :declaredSha256, :originalWidth, :originalHeight,
          :storedWidth, :storedHeight, :presignedPutExpiresAt, :createdAt
      )
      """;

  private static final String CLAIM_BY_ID_SQL =
      """
      update storage_upload
      set updated_at = current_timestamp, cleanup_lease_token = :cleanupToken, cleanup_lease_until = :leaseUntil
      where id = :id
        and (cleanup_lease_token is null or cleanup_lease_until <= :now)
      returning
      """
          + COLUMNS;

  private static final RowMapper<StorageUpload> ROW_MAPPER = StorageUploadRepository::mapRow;

  private final JdbcClient jdbcClient;

  public StorageUploadRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  public boolean insert(StorageUpload upload) {
    return jdbcClient
            .sql(INSERT_SQL)
            .param("id", upload.getId())
            .param("ownerUserId", upload.getOwnerUserId())
            .param("candidateBlobId", upload.getCandidateBlobId())
            .param("blobId", upload.getBlobId())
            .param("filename", upload.getFilename())
            .param("declaredMediaType", upload.getDeclaredMediaType())
            .param("declaredSize", upload.getDeclaredSize())
            .param("declaredSha256", upload.getDeclaredSha256())
            .param("originalWidth", upload.getOriginalWidth())
            .param("originalHeight", upload.getOriginalHeight())
            .param("storedWidth", upload.getStoredWidth())
            .param("storedHeight", upload.getStoredHeight())
            .param(
                "presignedPutExpiresAt",
                PostgresJdbcTypes.toOffsetDateTime(ceilToMillis(upload.getPresignedPutExpiresAt())))
            .param("createdAt", PostgresJdbcTypes.toOffsetDateTime(upload.getCreatedAt()))
            .update()
        == 1;
  }

  /**
   * 仅当上传仍处于未绑定且未被清理请求/claim 的 PENDING 状态时，单调记录已签发预签名 PUT 的最晚到期时刻。 调用方必须在本调用提交成功后才允许把预签名 URL 返回给客户端。
   */
  public boolean recordPresignedPutExpiry(UUID id, Instant expiresAt) {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(expiresAt, "expiresAt");
    return jdbcClient
            .sql(
                """
                update storage_upload
                set updated_at = current_timestamp, presigned_put_expires_at = greatest(
                    coalesce(presigned_put_expires_at, '-infinity'::timestamptz),
                    :expiresAt
                )
                where id = :id
                  and blob_id is null
                  and cleanup_requested_at is null
                  and cleanup_lease_token is null
                """)
            .param("id", id)
            .param("expiresAt", PostgresJdbcTypes.toOffsetDateTime(ceilToMillis(expiresAt)))
            .update()
        == 1;
  }

  public StorageUpload getById(UUID id) {
    return findOne(SELECT_BY_ID_SQL, id);
  }

  /** 按上传 ID 升序锁定给定行；空集合直接返回。 */
  public List<StorageUpload> lockByIds(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql("select " + COLUMNS + " from storage_upload where id in (:ids) order by id for update")
        .param("ids", ids)
        .query(ROW_MAPPER)
        .list();
  }

  /** 行级锁定读取（{@code for update}），用于 complete 绑定与 READY 消费。 */
  public StorageUpload getByIdForUpdate(UUID id) {
    return findOne(SELECT_BY_ID_SQL + " for update", id);
  }

  /** 仅锁定请求者自己的上传行，供免传复用与清理/消费串行化。 */
  public StorageUpload getOwnedByIdForUpdate(UUID id, UUID ownerUserId) {
    return jdbcClient
        .sql(SELECT_BY_ID_SQL + " and owner_user_id = :ownerUserId for update")
        .param("id", id)
        .param("ownerUserId", ownerUserId)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  /** CAS 标记显式清理请求；调用方必须在同一事务内按 READY 状态恰好 release 一次。 */
  public boolean markCleanupRequested(UUID id, Instant requestedAt) {
    return jdbcClient
            .sql(
                """
                update storage_upload
                set updated_at = current_timestamp, cleanup_requested_at = :requestedAt
                where id = :id
                  and cleanup_requested_at is null
                  and cleanup_lease_token is null
                """)
            .param("id", id)
            .param("requestedAt", PostgresJdbcTypes.toOffsetDateTime(requestedAt))
            .update()
        == 1;
  }

  /** 仅当仍未被清理请求/claim、且未过期（{@code created_at > expiryCutoff}）的 PENDING 时绑定 blob。 */
  public boolean setBlobIdIfNull(UUID id, UUID blobId, Instant expiryCutoff) {
    return jdbcClient
            .sql(
                """
                update storage_upload
                set updated_at = current_timestamp, blob_id = :blobId
                where id = :id
                  and blob_id is null
                  and cleanup_requested_at is null
                  and cleanup_lease_token is null
                  and created_at > :expiryCutoff
                """)
            .param("blobId", blobId)
            .param("id", id)
            .param("expiryCutoff", PostgresJdbcTypes.toOffsetDateTime(expiryCutoff))
            .update()
        == 1;
  }

  /**
   * 列出当下可清理的 upload id（显式 cleanup request 或已过期，且没有有效 cleanup lease）：只读快照，不写入、不加行锁； 调用方必须在持有该 upload
   * 操作锁后重新读取当下事实再 claim，绝不据旧快照处理。
   *
   * <p>{@code expiryCutoff} 是同一份 upload TTL 快照换算出的 {@code now - TTL}；{@code created_at <=
   * expiryCutoff} 即过期。
   */
  public List<UUID> listCleanupCandidateIds(int limit, Instant now, Instant expiryCutoff) {
    return jdbcClient
        .sql(
            """
            select id
            from (
              (select id, created_at as due_at
               from storage_upload
               where cleanup_lease_token is null and cleanup_requested_at is null
                 and created_at <= :expiryCutoff
               order by due_at, id limit :limit)
              union all
              (select id, cleanup_requested_at as due_at
               from storage_upload
               where cleanup_lease_token is null and cleanup_requested_at is not null
               order by due_at, id limit :limit)
              union all
              (select id, coalesce(cleanup_requested_at, created_at) as due_at
               from storage_upload
               where cleanup_lease_token is not null and cleanup_lease_until <= :now
               order by due_at, id limit :limit)
            ) candidates
            order by due_at, id
            limit :limit
            """)
        .param("limit", limit)
        .param("now", PostgresJdbcTypes.toOffsetDateTime(now))
        .param("expiryCutoff", PostgresJdbcTypes.toOffsetDateTime(expiryCutoff))
        .query(UUID.class)
        .list();
  }

  /** 按 id claim 指定清理事实；不能抢占有效 lease。 */
  public StorageUpload claimById(UUID id, Instant now, Instant leaseUntil, UUID cleanupToken) {
    return jdbcClient
        .sql(CLAIM_BY_ID_SQL)
        .param("cleanupToken", cleanupToken)
        .param("leaseUntil", PostgresJdbcTypes.toOffsetDateTime(leaseUntil))
        .param("id", id)
        .param("now", PostgresJdbcTypes.toOffsetDateTime(now))
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  /** token-fenced 删除 PENDING 清理事实。 */
  public boolean finalizePending(UUID id, UUID cleanupToken) {
    return jdbcClient
            .sql(
                """
                delete from storage_upload
                where id = :id and blob_id is null and cleanup_lease_token = :cleanupToken
                """)
            .param("id", id)
            .param("cleanupToken", cleanupToken)
            .update()
        == 1;
  }

  /** token/blob-fenced 删除 READY 清理事实；成功后调用方在同一短事务 release blob。 */
  public boolean finalizeReady(UUID id, UUID blobId, UUID cleanupToken) {
    return jdbcClient
            .sql(
                """
                delete from storage_upload
                where id = :id and blob_id = :blobId and cleanup_lease_token = :cleanupToken
                """)
            .param("id", id)
            .param("blobId", blobId)
            .param("cleanupToken", cleanupToken)
            .update()
        == 1;
  }

  private StorageUpload findOne(String sql, UUID id) {
    return jdbcClient.sql(sql).param("id", id).query(ROW_MAPPER).optional().orElse(null);
  }

  private static StorageUpload mapRow(ResultSet rs, int rowNum) throws SQLException {
    StorageUpload upload = new StorageUpload();
    upload.setId(rs.getObject("id", UUID.class));
    upload.setOwnerUserId(rs.getObject("owner_user_id", UUID.class));
    upload.setCandidateBlobId(rs.getObject("candidate_blob_id", UUID.class));
    upload.setBlobId(rs.getObject("blob_id", UUID.class));
    upload.setFilename(rs.getString("filename"));
    upload.setDeclaredMediaType(rs.getString("declared_media_type"));
    upload.setDeclaredSize(rs.getLong("declared_size_bytes"));
    upload.setDeclaredSha256(rs.getString("declared_sha256"));
    upload.setOriginalWidth(rs.getObject("original_width", Integer.class));
    upload.setOriginalHeight(rs.getObject("original_height", Integer.class));
    upload.setStoredWidth(rs.getObject("stored_width", Integer.class));
    upload.setStoredHeight(rs.getObject("stored_height", Integer.class));
    upload.setPresignedPutExpiresAt(
        PostgresJdbcTypes.toInstant(
            rs.getObject("presigned_put_expires_at", OffsetDateTime.class)));
    upload.setCleanupRequestedAt(
        PostgresJdbcTypes.toInstant(rs.getObject("cleanup_requested_at", OffsetDateTime.class)));
    upload.setCleanupToken(rs.getObject("cleanup_lease_token", UUID.class));
    upload.setCleanupUntil(
        PostgresJdbcTypes.toInstant(rs.getObject("cleanup_lease_until", OffsetDateTime.class)));
    upload.setCreatedAt(
        PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    return upload;
  }

  /** 向上取整到毫秒边界，匹配 {@code timestamptz(3)} 且绝不把签名过期时刻截短。 */
  private static Instant ceilToMillis(Instant value) {
    if (value == null) {
      return null;
    }
    int subMilliNanos = value.getNano() % 1_000_000;
    if (subMilliNanos == 0) {
      return value;
    }
    return value.truncatedTo(ChronoUnit.MILLIS).plusMillis(1L);
  }
}
