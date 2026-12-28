package fun.fengwk.kkstudio.platform.harness.builtin.store;

import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlDriverStorageFactory;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStore;
import fun.fengwk.kkstudio.platform.harness.store.WorkspaceCheckpointHook;

import javax.sql.DataSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** 把 Builtin 私有存储装配到 Harness 的同一 PostgreSQL 事务中。 */
public final class PostgresqlBuiltinHarnessStore extends PostgresqlHarnessStore {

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
    this(dataSource, transactionManager, idGenerator, notificationBus, additionalDrivers, null);
  }

  public PostgresqlBuiltinHarnessStore(
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      Supplier<UUID> idGenerator,
      NotificationBus notificationBus,
      List<PostgresqlDriverStorageFactory> additionalDrivers,
      WorkspaceCheckpointHook checkpointHook) {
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
        notificationBus,
        checkpointHook);
  }
}
