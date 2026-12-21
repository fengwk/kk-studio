package fun.fengwk.kkstudio.platform.orchestration;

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
            "select blob_id from temp_upload_archive where session_id = ? and temp_upload_id = ?")
        .params(session, receipt)
        .query(UUID.class)
        .optional();
  }

  /** Called under the Session placement lock after retaining the reference. */
  public void insert(UUID session, UUID receipt, UUID blob) {
    jdbc.sql(
            "insert into temp_upload_archive (session_id, temp_upload_id, blob_id) values (?, ?, ?)")
        .params(session, receipt, blob)
        .update();
  }
}
