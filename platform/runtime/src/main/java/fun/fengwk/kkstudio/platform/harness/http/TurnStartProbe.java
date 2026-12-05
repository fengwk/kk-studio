package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.UUID;

/** Advisory read only: the kernel admits new requests and verifies exact idempotent replays. */
@Repository
public class TurnStartProbe {
  private final JdbcClient jdbc;

  public TurnStartProbe(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public boolean replayOrCheckHead(UUID thread, UUID key, UUID head) {
    return jdbc.sql(
            """
        select t.head_entry_id, exists (
          select 1 from harness_thread_command c where c.thread_id = t.id and c.idempotency_key = :key
        ) as replay
        from harness_thread t where t.id = :thread
        """)
        .param("key", key)
        .param("thread", thread)
        .query(
            (row, index) -> {
              if (row.getBoolean("replay")) {
                return true;
              }
              if (!head.equals(row.getObject("head_entry_id", UUID.class))) {
                throw DomainException.conflict(
                    "TURN_HEAD_CHANGED", "thread head no longer matches");
              }
              return false;
            })
        .optional()
        .orElseThrow(() -> DomainException.notFound("thread"));
  }
}
