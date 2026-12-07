package fun.fengwk.kkstudio.platform.storage.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Registration;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** Persists TEMP publications only. The host-generated entry ID is also the receipt primary key. */
@Repository
public class TempUploadReceiptRepository {
  public static final int MAX_EXPIRY_BATCH = 16;
  private static final String SELECT_SQL =
      """
      select owner_user_id, chat_space_id, harness_session_id, create_request_hash, environment_id,
             cwd, managed_entry_id, filename, declared_media_type, declared_size, declared_sha256,
             expires_at, consumed_at is not null as consumed
      from storage_upload where upload_kind = 'TEMP' and id = :id
      """;
  private static final String ACTIVE = " and expires_at > statement_timestamp()";

  private final JdbcClient jdbc;

  public TempUploadReceiptRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public boolean insertIfNew(Registration registration) {
    Binding binding = registration.binding();
    return jdbc.sql(
                """
        insert into storage_upload (
            id, upload_kind, owner_user_id, chat_space_id, harness_session_id, create_request_hash,
            environment_id, cwd, managed_entry_id, filename, declared_media_type, declared_size,
            declared_sha256, created_at, expires_at
        ) select :id, 'TEMP', :owner, :space, :session, :createHash, :env, :cwd, :id, :filename,
            :mediaType, :size, :sha256, date_trunc('milliseconds', statement_timestamp()), :expiry
        where :expiry > statement_timestamp()
        on conflict (id) do nothing
        """)
            .param("id", registration.managedEntryId())
            .param("owner", binding.userId())
            .param("space", binding.chatSpaceId())
            .param("session", binding.harnessSessionId())
            .param("createHash", binding.createRequestHash())
            .param("env", binding.environmentId())
            .param("cwd", binding.cwd())
            .param("filename", registration.filename())
            .param("mediaType", registration.mediaType())
            .param("size", registration.sizeBytes())
            .param("sha256", registration.sha256())
            .param("expiry", PostgresJdbcTypes.toOffsetDateTime(registration.expiresAt()))
            .update()
        == 1;
  }

  public Optional<TempUploadReceipt> find(UUID id) {
    return find(SELECT_SQL, id);
  }

  public Optional<TempUploadReceipt> findActive(UUID id) {
    return find(SELECT_SQL + ACTIVE, id);
  }

  public Optional<TempUploadReceipt> lockActive(UUID id) {
    return find(SELECT_SQL + ACTIVE + " for update", id);
  }

  /** Call with the receipt row locked; sample the deadline after any wait for that lock. */
  public boolean markConsumed(UUID id, UUID sessionId) {
    return jdbc.sql(
                """
        update storage_upload set harness_session_id = :session,
            consumed_at = date_trunc('milliseconds', statement_timestamp())
        where upload_kind = 'TEMP' and id = :id and consumed_at is null
        """
                    + ACTIVE)
            .param("id", id)
            .param("session", sessionId)
            .update()
        == 1;
  }

  /** No host or object-store I/O. Both consumed and unused rows expire on the host's deadline. */
  public int deleteExpiredBatch() {
    return jdbc.sql(
            """
        delete from storage_upload where id in (
            select id from storage_upload
            where upload_kind = 'TEMP' and expires_at <= statement_timestamp()
            order by expires_at, id limit :limit for update skip locked
        )
        """)
        .param("limit", MAX_EXPIRY_BATCH)
        .update();
  }

  private Optional<TempUploadReceipt> find(String sql, UUID id) {
    return jdbc.sql(sql).param("id", id).query(TempUploadReceiptRepository::mapRow).optional();
  }

  private static TempUploadReceipt mapRow(ResultSet rs, int rowNum) throws SQLException {
    UUID sessionId = rs.getObject("harness_session_id", UUID.class);
    String createHash = rs.getString("create_request_hash");
    Binding binding =
        new Binding(
            rs.getObject("owner_user_id", UUID.class),
            rs.getObject("chat_space_id", UUID.class),
            createHash == null ? sessionId : null,
            createHash,
            rs.getObject("environment_id", UUID.class),
            rs.getString("cwd"));
    return new TempUploadReceipt(
        new Registration(
            binding,
            rs.getObject("managed_entry_id", UUID.class),
            rs.getString("filename"),
            rs.getString("declared_media_type"),
            rs.getLong("declared_size"),
            rs.getString("declared_sha256"),
            rs.getObject("expires_at", OffsetDateTime.class).toInstant()),
        rs.getBoolean("consumed") ? sessionId : null);
  }
}
