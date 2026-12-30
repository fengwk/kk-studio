package fun.fengwk.kkstudio.platform.temp;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Snapshot;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** Persists Server receipts for host-managed TEMP publications. */
@Repository
public class TempUploadReceiptRepository {
  public static final int MAX_EXPIRY_BATCH = 16;
  private static final String SELECT_SQL =
      """
      select id, managed_entry_id, owner_user_id, space_id, target_session_id, target_thread_id, creation_key_hash,
             consumed_session_id, consumed_thread_id, environment_id,
             cwd, filename, declared_media_type, size_bytes, sha256,
             expires_at, consumed_at is not null as consumed,
             expires_at > statement_timestamp() as active
      from temp_upload
      """;
  private static final String BY_ID = SELECT_SQL + " where id = :id";
  private static final String ACTIVE = " and expires_at > statement_timestamp()";

  private final JdbcClient jdbc;

  public TempUploadReceiptRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public boolean insertIfNew(Long id, Registration registration) {
    Binding binding = registration.binding();
    return jdbc.sql(
                """
        insert into temp_upload (
            id, managed_entry_id, owner_user_id, space_id, target_session_id, target_thread_id, creation_key_hash,
            environment_id, cwd, filename, declared_media_type, size_bytes,
            sha256, created_at, expires_at
        ) select :id, :managedEntryId, :ownerUserId, :spaceId, :targetSessionId, :targetThreadId, :creationKeyHash, :environmentId, :cwd, :filename,
            :mediaType, :size, :sha256, date_trunc('milliseconds', statement_timestamp()), :expiry
        where :expiry > statement_timestamp()
        on conflict (environment_id, managed_entry_id) do nothing
        """)
            .param("id", id)
            .param("managedEntryId", registration.managedEntryId())
            .param("ownerUserId", binding.userId())
            .param("spaceId", binding.spaceId())
            .param("targetSessionId", binding.targetSessionId())
            .param("targetThreadId", binding.targetThreadId())
            .param("creationKeyHash", binding.creationKeyHash())
            .param("environmentId", binding.environmentId())
            .param("cwd", binding.cwd())
            .param("filename", registration.filename())
            .param("mediaType", registration.mediaType())
            .param("size", registration.sizeBytes())
            .param("sha256", registration.sha256())
            .param("expiry", PostgresJdbcTypes.toOffsetDateTime(registration.expiresAt()))
            .update()
        == 1;
  }

  public Optional<TempUploadReceipt> findActiveByEntry(Long environmentId, UUID managedEntryId) {
    return jdbc.sql(
            SELECT_SQL
                + " where environment_id = :environmentId and managed_entry_id = :entryId"
                + ACTIVE)
        .param("environmentId", environmentId)
        .param("entryId", managedEntryId)
        .query(TempUploadReceiptRepository::mapRow)
        .optional();
  }

  public Optional<TempUploadReceipt> find(Long id) {
    return find(BY_ID, id);
  }

  public Optional<Snapshot> findSnapshot(Long id) {
    return jdbc.sql(BY_ID)
        .param("id", id)
        .query((rs, rowNum) -> new Snapshot(mapRow(rs, rowNum), rs.getBoolean("active")))
        .optional();
  }

  public Optional<TempUploadReceipt> findActive(Long id) {
    return find(BY_ID + ACTIVE, id);
  }

  public Optional<TempUploadReceipt> lockActive(Long id) {
    return find(BY_ID + ACTIVE + " for update", id);
  }

  /** Call with the receipt row locked; sample the deadline after any wait for that lock. */
  public boolean markConsumed(Long id, Long sessionId, Long rootThreadId) {
    return jdbc.sql(
                """
        update temp_upload set consumed_session_id = :sessionId, consumed_thread_id = :threadId,
            updated_at = current_timestamp, consumed_at = date_trunc('milliseconds', statement_timestamp())
        where id = :id and consumed_at is null and consumed_session_id is null
        """
                    + ACTIVE)
            .param("id", id)
            .param("sessionId", sessionId)
            .param("threadId", rootThreadId)
            .update()
        == 1;
  }

  /** No host or object-store I/O. Both consumed and unused rows expire on the host's deadline. */
  public int deleteExpiredBatch() {
    return jdbc.sql(
            """
        delete from temp_upload where id in (
            select id from temp_upload
            where expires_at <= statement_timestamp()
            order by expires_at, id limit :limit for update skip locked
        )
        """)
        .param("limit", MAX_EXPIRY_BATCH)
        .update();
  }

  private Optional<TempUploadReceipt> find(String sql, Long id) {
    return jdbc.sql(sql).param("id", id).query(TempUploadReceiptRepository::mapRow).optional();
  }

  private static TempUploadReceipt mapRow(ResultSet rs, int rowNum) throws SQLException {
    Long targetSessionId = rs.getObject("target_session_id", Long.class);
    Long targetThreadId = rs.getObject("target_thread_id", Long.class);
    String creationKeyHash = rs.getString("creation_key_hash");
    Binding binding =
        new Binding(
            rs.getObject("owner_user_id", Long.class),
            rs.getObject("space_id", Long.class),
            targetSessionId,
            targetThreadId,
            creationKeyHash,
            rs.getObject("environment_id", Long.class),
            rs.getString("cwd"));
    return new TempUploadReceipt(
        rs.getObject("id", Long.class),
        new Registration(
            binding,
            rs.getObject("managed_entry_id", UUID.class),
            rs.getString("filename"),
            rs.getString("declared_media_type"),
            rs.getLong("size_bytes"),
            rs.getString("sha256"),
            rs.getObject("expires_at", OffsetDateTime.class).toInstant()),
        rs.getObject("consumed_session_id", Long.class),
        rs.getObject("consumed_thread_id", Long.class));
  }
}
