package fun.fengwk.kkstudio.platform.temp;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/** Resolves archived history attachments independently of the expiring Temp receipt. */
@Repository
public class TempUploadArchiveRepository {
  private final JdbcClient jdbc;

  public TempUploadArchiveRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Long> find(Long session, Long receipt) {
    return jdbc.sql(
            "select blob_id from temp_upload_archive where session_id = ? and temp_upload_id = ?")
        .params(session, receipt)
        .query(Long.class)
        .optional();
  }

  /** Called under the Session placement lock after retaining the reference. */
  public void insert(Long session, Long receipt, Long blob) {
    jdbc.sql(
            "insert into temp_upload_archive (session_id, temp_upload_id, blob_id) values (?, ?, ?)")
        .params(session, receipt, blob)
        .update();
  }
}
