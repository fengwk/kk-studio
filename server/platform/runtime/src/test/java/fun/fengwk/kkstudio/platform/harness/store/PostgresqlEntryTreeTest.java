package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.runtime.store.testing.HarnessStoreEntryTreeContract;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;

class PostgresqlEntryTreeTest extends HarnessStoreEntryTreeContract {

  @Override
  protected HarnessStore createStore() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    for (long id : new long[] {3, 4}) {
      jdbc.update(
          "insert into studio_user(id, username, password_hash, role) values (?, ?, 'x', 'USER')",
          new UUID(0, id),
          "yolo-" + id);
    }
    return store;
  }
}
