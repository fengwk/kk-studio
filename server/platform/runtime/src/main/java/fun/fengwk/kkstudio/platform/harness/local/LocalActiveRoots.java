package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.harness.store.DriverActivity;

import java.util.List;
import java.util.UUID;

@Repository
public class LocalActiveRoots implements DriverActivity {
  private final JdbcClient jdbc;

  public LocalActiveRoots(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<UUID> activeRootsAfter(UUID after, int limit) {
    return jdbc.sql(
            """
        select distinct t.root_thread_id from local_turn_execution x
        join harness_thread t on t.id = x.thread_id
        where x.terminal_status is null and t.root_thread_id > :after
        order by t.root_thread_id limit :limit
        """)
        .param("after", after)
        .param("limit", limit)
        .query(UUID.class)
        .list();
  }

  @Override
  public String waitingThreadsSql() {
    return """
      select thread_id from local_turn_execution
      where terminal_status is null and journal ->> 'stop' is distinct from 'true'
        and journal #>> '{checkpoint,waiting}' = 'true'
      """;
  }
}
