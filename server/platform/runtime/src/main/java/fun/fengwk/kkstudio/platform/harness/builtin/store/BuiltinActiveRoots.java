package fun.fengwk.kkstudio.platform.harness.builtin.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.harness.store.DriverActivity;

import java.util.List;
import java.util.UUID;

@Repository
public class BuiltinActiveRoots implements DriverActivity {
  private final JdbcClient jdbc;

  public BuiltinActiveRoots(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<UUID> activeRootsAfter(UUID after, int limit) {
    return jdbc.sql(
            """
        select distinct t.root_thread_id from builtin_model_invocation m
        join harness_thread t on t.id = m.thread_id
        where m.status in ('READY', 'RUNNING') and t.root_thread_id > :after
        order by t.root_thread_id limit :limit
        """)
        .param("after", after)
        .param("limit", limit)
        .query(UUID.class)
        .list();
  }

  @Override
  public String waitingThreadsSql() {
    return "select null::uuid as thread_id where false";
  }
}
