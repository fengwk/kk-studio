package fun.fengwk.kkstudio.platform.storage.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public class StorageFileGrantRepository {

  private static final String FORMALLY_HELD =
      "b.ref_count > 0 and exists (select 1 from session_blob_ref r where r.blob_id = b.id)";

  private final JdbcClient jdbc;

  public StorageFileGrantRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Call after locking the blob. Write its row so older write snapshots cannot miss a grant. */
  public boolean markIssuedIfHeld(Long blobId) {
    return jdbc.sql(
                "update storage_blob b set updated_at = current_timestamp where b.id = :blobId and "
                    + FORMALLY_HELD)
            .param("blobId", blobId)
            .update()
        == 1;
  }

  public boolean insert(String tokenHash, Long blobId) {
    return jdbc.sql(
                """
        insert into storage_file_grant (token_hash, blob_id, created_at)
        values (:hash, :blobId, current_timestamp)
        on conflict (token_hash) do nothing
        """)
            .param("hash", tokenHash)
            .param("blobId", blobId)
            .update()
        == 1;
  }

  public List<Grant> resolve(Collection<String> tokenHashes) {
    return jdbc.sql(
            """
        select g.token_hash, g.blob_id from storage_file_grant g
        join storage_blob b on b.id = g.blob_id
        where g.token_hash in (:hashes) and
        """
                + " "
                + FORMALLY_HELD)
        .param("hashes", tokenHashes)
        .query(
            (rs, row) -> new Grant(rs.getString("token_hash"), rs.getObject("blob_id", Long.class)))
        .list();
  }

  /** Call with the blob locked after removing a formal reference. */
  public void revokeIfUnheld(Long blobId) {
    jdbc.sql(
            """
        delete from storage_file_grant g where g.blob_id = :blobId
          and not exists (select 1 from session_blob_ref r where r.blob_id = g.blob_id)
        """)
        .param("blobId", blobId)
        .update();
  }

  public record Grant(String tokenHash, Long blobId) {}
}
