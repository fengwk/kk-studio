package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

/** Ordered rebuild confirmation facts under the caller's public-root admission locks. */
@Repository
public class WorkspaceThreadHeads {
  public record Head(Long id, @Nullable Long headEntryId) {}

  private final JdbcClient jdbc;

  public WorkspaceThreadHeads(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public List<Head> findThreads(Collection<Long> threadIds) {
    if (threadIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql("select id, head_entry_id from harness_thread where id in (:ids) order by id")
        .param("ids", threadIds)
        .query(
            (rs, row) ->
                new Head(rs.getObject("id", Long.class), rs.getObject("head_entry_id", Long.class)))
        .list();
  }
}
