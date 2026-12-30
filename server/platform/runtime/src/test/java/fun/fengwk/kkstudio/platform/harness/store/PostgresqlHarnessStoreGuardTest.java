package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Builtin private view 的 owner thread 与事务生命周期守卫。
 *
 * <p>本测试使用不访问数据库的 transaction manager，直接验证 view 在触达 SQL 之前 fail closed；真实 JDBC 同连接行为由 PostgreSQL
 * 集成测试覆盖。
 */
class PostgresqlHarnessStoreGuardTest {

  private static final PlatformTransactionManager NOOP_TRANSACTIONS =
      new PlatformTransactionManager() {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
          return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {}

        @Override
        public void rollback(TransactionStatus status) {}
      };

  @Test
  void privateViewChecksOwnerThreadAndRejectsEscapedUse() throws Exception {
    PostgresqlBuiltinHarnessStore store = newStore();
    BuiltinStore[] escaped = new BuiltinStore[1];

    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      store.transaction(
          tx -> {
            BuiltinStore builtin = tx.driverStorage(BuiltinExecution.DRIVER, BuiltinStore.class);
            assertSame(builtin, tx.driverStorage(BuiltinExecution.DRIVER, BuiltinStore.class));
            escaped[0] = builtin;

            assertThrows(
                IllegalArgumentException.class,
                () -> tx.driverStorage("missing", BuiltinStore.class));
            Future<?> crossThread =
                executor.submit(() -> builtin.findModelInvocation(nextFixtureId()));
            ExecutionException failure = assertThrows(ExecutionException.class, crossThread::get);
            assertSame(IllegalStateException.class, failure.getCause().getClass());
            return null;
          });
    }

    // The private view must reject use after its owning transaction has completed.
    assertThrows(
        IllegalStateException.class, () -> escaped[0].findModelInvocation(nextFixtureId()));
  }

  @Test
  void dispatchesStorageByDriverAndWorkTypeWithoutSharingPrivateViews() {
    var type = WorkTargetType.driver("LOCAL_EXECUTION", true, 30);
    var factory = new PostgresqlDriverStorageFactory("local", Set.of(type), tx -> new LocalView());
    var dataSource = new DriverManagerDataSource();
    var store =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            NOOP_TRANSACTIONS,
            PostgresqlHarnessStoreFixture::nextFixtureId,
            PostgresqlHarnessStoreFixture.notificationBus(dataSource),
            List.of(factory));
    LocalView previous =
        store.transaction(
            tx -> {
              LocalView local = tx.driverStorage("local", LocalView.class);
              var concrete = (PostgresqlHarnessTransaction) tx;
              assertSame(local, concrete.driverWorkStorage(type));
              assertNotSame(local, tx.driverStorage(BuiltinExecution.DRIVER, BuiltinStore.class));
              assertThrows(
                  IllegalArgumentException.class,
                  () -> tx.driverStorage("missing", LocalView.class));
              assertThrows(
                  IllegalArgumentException.class,
                  () ->
                      concrete.driverWorkStorage(WorkTargetType.driver("UNREGISTERED", true, 31)));
              return local;
            });
    store.transaction(
        tx -> {
          assertNotSame(previous, tx.driverStorage("local", LocalView.class));
          return null;
        });
    var duplicate =
        new PostgresqlDriverStorageFactory("other", Set.of(type), tx -> new LocalView());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PostgresqlBuiltinHarnessStore(
                dataSource,
                NOOP_TRANSACTIONS,
                PostgresqlHarnessStoreFixture::nextFixtureId,
                PostgresqlHarnessStoreFixture.notificationBus(dataSource),
                List.of(factory, duplicate)));
  }

  private static final class LocalView implements PostgresqlDriverWorkStorage {
    @Override
    public Optional<Long> workOwner(Long targetId) {
      return Optional.empty();
    }

    @Override
    public boolean workTargetExists(Long targetId) {
      return false;
    }
  }

  private static PostgresqlBuiltinHarnessStore newStore() {
    var dataSource = new DriverManagerDataSource();
    return new PostgresqlBuiltinHarnessStore(
        dataSource,
        NOOP_TRANSACTIONS,
        PostgresqlHarnessStoreFixture::nextFixtureId,
        PostgresqlHarnessStoreFixture.notificationBus(dataSource));
  }
}
