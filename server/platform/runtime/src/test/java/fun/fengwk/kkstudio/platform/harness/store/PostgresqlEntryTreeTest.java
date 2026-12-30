package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.runtime.store.testing.HarnessStoreEntryTreeContract;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

class PostgresqlEntryTreeTest extends HarnessStoreEntryTreeContract {

  @Override
  protected HarnessStore createStore() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    for (long id : new long[] {3, 4}) {
      jdbc.update(
          "insert into user_account(id, username, password_hash, role) values (?, ?, 'x', 'USER')",
          TestIds.id(id),
          "yolo-" + id);
    }
    return store;
  }
}
