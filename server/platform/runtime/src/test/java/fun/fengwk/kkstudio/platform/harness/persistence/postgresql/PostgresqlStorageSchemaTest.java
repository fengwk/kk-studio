package fun.fengwk.kkstudio.platform.harness.persistence.postgresql;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.applyBaseline;
import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.assertTransactionConstraintViolation;
import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.newConnection;
import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.resetDatabase;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

/**
 * {@code storage_blob}/{@code storage_upload} 的 schema 约束与注释完整性。
 *
 * @author fengwk
 */
class PostgresqlStorageSchemaTest extends PostgresSchemaSupport {

  @BeforeEach
  void setup() throws SQLException {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    }
  }

  /** Blob facts 保留原有格式、非负、媒体、尺寸与时长校验。 */
  @Test
  void storageBlobRejectsInvalidFacts() throws SQLException {
    String sha256 = "a".repeat(64);
    try (Connection conn = newConnection()) {
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_blob_sha256",
          () -> insertBlob(conn, nextTestId(), "xyz", 1L, "image/png", 1L));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_blob_size_nonneg",
          () -> insertBlob(conn, nextTestId(), sha256, -1L, "image/png", 1L));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_blob_media_type_nonblank",
          () -> insertBlob(conn, nextTestId(), sha256, 1L, "  ", 1L));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_blob_dimensions_pair",
          () -> insertBlob(conn, nextTestId(), sha256, 1L, "image/png", 1L, 640, null));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_blob_dimensions_positive",
          () -> insertBlob(conn, nextTestId(), sha256, 1L, "image/png", 1L, 0, 0));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_blob_duration_positive",
          () -> insertBlob(conn, nextTestId(), sha256, 1L, "image/png", 1L, 0L));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_blob_ref_count_nonnegative",
          () -> insertBlob(conn, nextTestId(), sha256, 1L, "image/png", -1L));
    }
  }

  /**
   * Deduplication applies only to positive-reference rows; zero-reference content can be
   * reinserted.
   */
  @Test
  void storageBlobDedupAppliesOnlyToPositiveReferences() throws SQLException {
    String sha256 = "b".repeat(64);
    Long first = nextTestId();
    Long second = nextTestId();
    try (Connection conn = newConnection()) {
      insertBlob(conn, first, sha256, 10L, "image/png", 1L);
      assertTransactionConstraintViolation(
          conn,
          "uk_storage_blob_positive_hash",
          () -> insertBlob(conn, second, sha256, 10L, "image/png", 1L));
      // 零引用行不参与去重，新引用可使用新的 blob 行。
      insertBlob(conn, nextTestId(), sha256, 10L, "image/png", 0L);
      assertEquals(
          2L, queryLong(conn, "select count(*) from storage_blob where sha256 = '" + sha256 + "'"));
    }
  }

  /** 清扫只索引零引用行，同一毫秒的候选按 ID 稳定排序。 */
  @Test
  void storageBlobSweepIndexMatchesTheBoundedScan() throws SQLException {
    try (Connection conn = newConnection()) {
      assertEquals(
          1L,
          queryLong(
              conn,
              """
              select count(*) from pg_indexes
              where schemaname = 'public' and tablename = 'storage_blob'
                and indexdef like '%(updated_at, id) WHERE (ref_count = 0)'
              """));
    }
  }

  /** 上传行的声明字段与过期约束必须被数据库拒绝。 */
  @Test
  void storageUploadRejectsInvalidDeclarations() throws SQLException {
    String sha256 = "c".repeat(64);
    try (Connection conn = newConnection()) {
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_upload_filename_nonblank",
          () -> insertUpload(conn, nextTestId(), "  ", "image/png", 1L, sha256));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_upload_media_type_nonblank",
          () -> insertUpload(conn, nextTestId(), "a.png", "", 1L, sha256));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_upload_size_nonneg",
          () -> insertUpload(conn, nextTestId(), "a.png", "image/png", -1L, sha256));
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_upload_sha256",
          () -> insertUpload(conn, nextTestId(), "a.png", "image/png", 1L, "not-a-hash"));
      insertUpload(conn, nextTestId(), "lease.png", "image/png", 1L, sha256);
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_upload_cleanup_pair",
          () ->
              execute(
                  conn,
                  "update storage_upload set cleanup_lease_token ="
                      + " '00000000-0000-0000-0000-0000000000c1'"
                      + " where filename = 'lease.png'"));
    }
  }

  /** 计数 FK 必须为 RESTRICT：被 READY 上传引用的 blob 不可删除，且不会级联删除上传行。 */
  @Test
  void storageUploadBlobForeignKeyRestrictsNotCascades() throws SQLException {
    String sha256 = "d".repeat(64);
    Long blobId = nextTestId();
    Long uploadId = nextTestId();
    try (Connection conn = newConnection()) {
      insertBlob(conn, blobId, sha256, 5L, "image/png", 1L);
      insertUpload(conn, uploadId, "a.png", "image/png", 5L, sha256, blobId);

      assertTransactionConstraintViolation(
          conn, "fk_storage_upload_blob", () -> deleteBlob(conn, blobId));

      assertEquals(
          1L,
          queryLong(conn, "select count(*) from storage_upload where id = '" + uploadId + "'"),
          "RESTRICT must never cascade-delete the referencing upload row");
      assertEquals(
          1L,
          queryLong(conn, "select count(*) from storage_blob where id = '" + blobId + "'"),
          "RESTRICT must keep the referenced blob row");
    }
  }

  /** Deleting a Blob checks every reference, so each one needs an index led by its column. */
  @Test
  void everyBlobReferenceIsIndexed() throws SQLException {
    try (Connection conn = newConnection();
        Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                """
                select c.conrelid::regclass || '.' || a.attname from pg_constraint c
                join pg_attribute a on a.attrelid = c.conrelid and a.attnum = c.conkey[1]
                where c.contype = 'f' and c.confrelid = 'storage_blob'::regclass
                  and not exists (select 1 from pg_index i
                    where i.indrelid = c.conrelid and i.indkey[0] = c.conkey[1])
                order by 1
                """)) {
      Set<String> unindexed = new HashSet<>();
      while (rs.next()) {
        unindexed.add(rs.getString(1));
      }
      assertEquals(Set.of(), unindexed);
    }
  }

  /** 涉及 session_id 的唯一索引只用于主键、定时任务和工作区的复合外键。 */
  @Test
  void sessionIdHasOnlyIdentityScheduleAndWorkspaceUniqueIndexes() throws SQLException {
    try (Connection conn = newConnection()) {
      assertEquals(
          3L,
          queryLong(
              conn,
              "select count(*) from pg_index i join pg_attribute a on a.attrelid = i.indrelid"
                  + " and a.attnum = any(i.indkey) where i.indrelid = 'chat_space_session'::regclass"
                  + " and i.indisunique and a.attname = 'session_id'"));
      assertEquals(
          1L,
          queryLong(
              conn,
              "select count(*) from pg_constraint where conrelid = 'chat_space_session'::regclass"
                  + " and pg_get_constraintdef(oid) = 'PRIMARY KEY (session_id)'"));
      assertEquals(
          1L,
          queryLong(
              conn,
              "select count(*) from pg_constraint where conrelid = 'chat_space_session'::regclass"
                  + " and conname = 'uk_chat_space_session_space'"
                  + " and pg_get_constraintdef(oid) = 'UNIQUE (space_id, session_id)'"));
      assertEquals(
          1L,
          queryLong(
              conn,
              "select count(*) from pg_constraint where conrelid = 'chat_space_session'::regclass"
                  + " and conname = 'uk_chat_space_session_mode'"
                  + " and pg_get_constraintdef(oid) = 'UNIQUE (session_id, workspace_mode)'"));
    }
  }

  /** 对象清理记录以 key 为主键：空 key、空 retirable_at 与非幂等重复登记都必须被数据库拒绝。 */
  @Test
  void storageObjectCleanupRejectsInvalidKeysAndStaysUniquePerKey() throws SQLException {
    try (Connection conn = newConnection()) {
      assertTransactionConstraintViolation(
          conn,
          "ck_storage_object_cleanup_key_nonblank",
          () ->
              execute(
                  conn,
                  "insert into storage_object_cleanup (key, next_attempt_at, retirable_at)"
                      + " values ('  ', current_timestamp, current_timestamp)"));
      execute(
          conn,
          "insert into storage_object_cleanup (key, next_attempt_at, retirable_at)"
              + " values ('uploads/a/original', current_timestamp,"
              + " current_timestamp + interval '30 minutes')");
      assertTransactionConstraintViolation(
          conn,
          "pk_storage_object_cleanup",
          () ->
              execute(
                  conn,
                  "insert into storage_object_cleanup (key, next_attempt_at, retirable_at)"
                      + " values ('uploads/a/original', current_timestamp, current_timestamp)"));
      assertEquals(1L, queryLong(conn, "select count(*) from storage_object_cleanup"));
    }
  }

  /** Checks table comments, every storage_blob column, documented fields and business indexes. */
  @Test
  void storageTablesAndDocumentedFieldsHaveComments() throws SQLException {
    try (Connection conn = newConnection()) {
      assertEquals(
          1L,
          queryLong(conn, commentCount("storage_blob", 0)),
          "storage_blob table comment is missing");
      assertEquals(
          10L,
          queryLong(conn, commentCount("storage_blob", 1)),
          "every storage_blob column must be commented");
      assertEquals(
          1L,
          queryLong(conn, commentCount("storage_upload", 0)),
          "storage_upload table comment is missing");
      assertEquals(
          Set.of(
              "id",
              "candidate_blob_id",
              "blob_id",
              "filename",
              "declared_media_type",
              "declared_size_bytes",
              "declared_sha256",
              "presigned_put_expires_at",
              "cleanup_requested_at",
              "cleanup_lease_token",
              "cleanup_lease_until",
              "created_at",
              "updated_at",
              "owner_user_id",
              "original_width",
              "original_height",
              "stored_width",
              "stored_height"),
          documentedColumnNames(conn, "storage_upload"),
          "documented storage_upload columns must match the current contract");
      assertEquals(
          1L,
          queryLong(conn, commentCount("storage_object_cleanup", 0)),
          "storage_object_cleanup table comment is missing");
      assertEquals(
          5L,
          queryLong(conn, commentCount("storage_object_cleanup", 1)),
          "every storage_object_cleanup column must be commented");
    }
    for (String index :
        new String[] {
          "uk_storage_blob_positive_hash",
          "idx_storage_blob_deleting",
          "uk_storage_upload_candidate",
          "idx_storage_upload_blob",
          "idx_storage_upload_cleanup_expiry",
          "idx_storage_upload_cleanup_requested",
          "idx_storage_upload_cleanup_retry",
          "idx_storage_image_model_view_blob",
          "idx_storage_object_cleanup_due"
        }) {
      try (Connection conn = newConnection()) {
        assertEquals(
            1L,
            queryLong(
                conn,
                "select count(*) from pg_description d"
                    + " join pg_class c on c.oid = d.objoid"
                    + " join pg_namespace n on n.oid = c.relnamespace"
                    + " where n.nspname = 'public' and c.relname = '"
                    + index
                    + "' and d.objsubid = 0"),
            "index comment is missing: " + index);
      }
    }
  }

  private static Set<String> documentedColumnNames(Connection conn, String table)
      throws SQLException {
    Set<String> columns = new HashSet<>();
    try (PreparedStatement statement =
        conn.prepareStatement(
            "select a.attname from pg_description d"
                + " join pg_class c on c.oid = d.objoid"
                + " join pg_namespace n on n.oid = c.relnamespace"
                + " join pg_attribute a on a.attrelid = c.oid and a.attnum = d.objsubid"
                + " where n.nspname = 'public' and c.relname = ?"
                + " and d.objsubid > 0 and a.attnum > 0"
                + " and d.description is not null and btrim(d.description) <> ''"
                + " order by a.attnum")) {
      statement.setString(1, table);
      try (ResultSet resultSet = statement.executeQuery()) {
        while (resultSet.next()) {
          columns.add(resultSet.getString(1));
        }
      }
    }
    return Set.copyOf(columns);
  }

  private static String commentCount(String table, int columnComment) {
    return "select count(*) from pg_description d"
        + " join pg_class c on c.oid = d.objoid"
        + " join pg_namespace n on n.oid = c.relnamespace"
        + " where n.nspname = 'public' and c.relname = '"
        + table
        + "' and d.objsubid "
        + (columnComment == 0 ? "= 0" : "> 0")
        + " and d.description is not null and btrim(d.description) <> ''";
  }

  private static void insertBlob(
      Connection conn, Long id, String sha256, long size, String mediaType, long refCount)
      throws SQLException {
    insertBlob(conn, id, sha256, size, mediaType, refCount, null, null, null);
  }

  private static void insertBlob(
      Connection conn,
      Long id,
      String sha256,
      long size,
      String mediaType,
      long refCount,
      Integer width,
      Integer height)
      throws SQLException {
    insertBlob(conn, id, sha256, size, mediaType, refCount, width, height, null);
  }

  private static void insertBlob(
      Connection conn,
      Long id,
      String sha256,
      long size,
      String mediaType,
      long refCount,
      Long durationMs)
      throws SQLException {
    insertBlob(conn, id, sha256, size, mediaType, refCount, null, null, durationMs);
  }

  private static void insertBlob(
      Connection conn,
      Long id,
      String sha256,
      long size,
      String mediaType,
      long refCount,
      Integer width,
      Integer height,
      Long durationMs)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "insert into storage_blob (id, sha256, size_bytes, media_type, width, height,"
                + " duration_ms, ref_count) values (?, ?, ?, ?, ?, ?, ?, ?)")) {
      ps.setObject(1, id);
      ps.setString(2, sha256);
      ps.setLong(3, size);
      ps.setString(4, mediaType);
      ps.setObject(5, width);
      ps.setObject(6, height);
      ps.setObject(7, durationMs);
      ps.setLong(8, refCount);
      ps.executeUpdate();
    }
  }

  private static void insertUpload(
      Connection conn, Long id, String filename, String mediaType, long size, String sha256)
      throws SQLException {
    insertUpload(conn, id, filename, mediaType, size, sha256, null);
  }

  private static void insertUpload(
      Connection conn,
      Long id,
      String filename,
      String mediaType,
      long size,
      String sha256,
      Long blobId)
      throws SQLException {
    // 过期事实是 created_at + 当前 upload TTL，非持久列；因此这里只写声明字段与 created_at。
    try (PreparedStatement ps =
        conn.prepareStatement(
            "insert into storage_upload (id, candidate_blob_id, blob_id, filename,"
                + " declared_media_type, declared_size_bytes, declared_sha256, created_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, current_timestamp)")) {
      ps.setObject(1, id);
      ps.setObject(2, nextTestId());
      ps.setObject(3, blobId);
      ps.setString(4, filename);
      ps.setString(5, mediaType);
      ps.setLong(6, size);
      ps.setString(7, sha256);
      ps.executeUpdate();
    }
  }

  private static void deleteBlob(Connection conn, Long id) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("delete from storage_blob where id = ?")) {
      ps.setObject(1, id);
      ps.executeUpdate();
    }
  }

  private static void execute(Connection conn, String sql) throws SQLException {
    try (Statement statement = conn.createStatement()) {
      statement.executeUpdate(sql);
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }
}
