package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.HarnessStoreInvocationContract;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

class PostgresqlInvocationTest extends HarnessStoreInvocationContract {

  @Test
  void modelResultEntryIsUniqueAcrossTurns() {
    Long firstResult = seedCancelledModelResult(TestIds.id(5));
    Long secondId = TestIds.id(6);
    Long secondResult = seedCancelledModelResult(secondId);
    // Store 的归属和路径检查会先拒绝跨回合挂接，直接隔离数据库唯一约束。
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    assertThrows(
        DuplicateKeyException.class,
        () ->
            jdbc.update(
                "update builtin_model_invocation set result_entry_id = ? where id = ?",
                firstResult,
                secondId));
    assertEquals(
        secondResult,
        jdbc.queryForObject(
            "select result_entry_id from builtin_model_invocation where id = ?",
            Long.class,
            secondId));
  }

  @Override
  protected HarnessStore createStore() {
    return PostgresqlHarnessStoreFixture.resetAndCreate();
  }
}
