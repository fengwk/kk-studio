package fun.fengwk.kkstudio.platform.storage.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** Resolves archived history attachments independently of the expiring Temp receipt. */
@Repository
public class SessionTempArchiveRepository {
  private final JdbcClient jdbc;

  public SessionTempArchiveRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<UUID> find(UUID session, UUID receipt) {
    return jdbc.sql(
            "select blob_id from session_temp_archive where session_id = ? and receipt_id = ?")
        .params(session, receipt)
        .query(UUID.class)
        .optional();
  }

  /** Called under the Session placement lock after retaining the reference. */
  public void insert(UUID session, UUID receipt, UUID blob) {
    jdbc.sql("insert into session_temp_archive (session_id, receipt_id, blob_id) values (?, ?, ?)")
        .params(session, receipt, blob)
        .update();
  }
}
