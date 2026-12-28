package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.HarnessStoreDeletionContract;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;

class PostgresqlDeletionTest extends HarnessStoreDeletionContract {

  @Override
  protected HarnessStore createStore() {
    return PostgresqlHarnessStoreFixture.resetAndCreate();
  }

  /** ThreadStore.delete 原语级联删除已删 Thread 的控制快照但保留 Entry 行；直接核对保留的 Entry 行数。 */
  @Override
  protected int countRetainedSessionEntries(UUID sessionId) {
    return new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .queryForObject(
            "select count(*) from harness_entry where session_id = ?", Integer.class, sessionId);
  }
}
