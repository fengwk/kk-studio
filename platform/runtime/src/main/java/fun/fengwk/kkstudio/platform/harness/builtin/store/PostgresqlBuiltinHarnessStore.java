package fun.fengwk.kkstudio.platform.harness.builtin.store;

import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlDriverStorageFactory;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStore;

import javax.sql.DataSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** 把 Builtin 私有存储装配到 Harness 的同一 PostgreSQL 事务中。 */
public final class PostgresqlBuiltinHarnessStore extends PostgresqlHarnessStore
    implements BuiltinStore {

  public PostgresqlBuiltinHarnessStore(
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      Supplier<UUID> idGenerator,
      NotificationBus notificationBus) {
    this(dataSource, transactionManager, idGenerator, notificationBus, List.of());
  }

  public PostgresqlBuiltinHarnessStore(
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      Supplier<UUID> idGenerator,
      NotificationBus notificationBus,
      List<PostgresqlDriverStorageFactory> additionalDrivers) {
    super(
        dataSource,
        transactionManager,
        idGenerator,
        Stream.concat(
                Stream.of(
                    new PostgresqlDriverStorageFactory(
                        BuiltinExecution.DRIVER,
                        Set.of(BuiltinWorkType.MODEL),
                        PostgresqlModelTransaction::new)),
                additionalDrivers.stream())
            .toList(),
        notificationBus);
  }

  @Override
  public BuiltinStore.Transaction in(HarnessStore.Transaction tx) {
    return driverStorage(tx, BuiltinExecution.DRIVER, BuiltinStore.Transaction.class);
  }
}
