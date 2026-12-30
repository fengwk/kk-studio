package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import javax.sql.DataSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * {@link HarnessStore} durable protocol 的 PostgreSQL 实现。
 *
 * <p>每个 store callback 在 {@code READ_COMMITTED} 事务内执行。{@code PROPAGATION_REQUIRED}
 * 边界允许调用方已有的外层事务加入（同连接同事务），禁止 {@code REQUIRES_NEW}，以便 owner 锁与 harness 写入保持同一物理事务。
 * 回调正常返回只表示当前事务边界已准备好；{@link #afterCommit} 在无外层事务时于本方法提交后执行，加入外层事务时只在 Spring 物理 {@code afterCommit}
 * 时执行。
 *
 * <p>同一 Store 实例通过 {@link ThreadLocal} 显式拒绝嵌套事务（nested transactions are not supported）， 并在 callback
 * 正常执行完毕后统一触发 {@link PostgresqlHarnessTransaction#rethrowDatabaseFailure()} 实施首个数据库故障 poisoning 校验。
 */
public abstract class PostgresqlHarnessStore implements HarnessStore {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final TransactionTemplate snapshots;
  private final TransactionTemplate outsideTransaction;
  private final IdGenerator idGenerator;
  private final NotificationBus notificationBus;
  private final Map<String, PostgresqlDriverStorageFactory> driverFactories;
  private final Map<WorkTargetType, String> workDrivers;
  private final LockLedgerKey lockLedgerKey;
  private final WorkspaceCheckpointHook checkpointHook;

  private record LockLedgerKey(DataSource dataSource) {}

  private final ThreadLocal<Boolean> active = new ThreadLocal<>();
  private final ThreadLocal<List<Runnable>> afterCommitActions = new ThreadLocal<>();

  protected PostgresqlHarnessStore(
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      IdGenerator idGenerator,
      List<PostgresqlDriverStorageFactory> driverFactories,
      NotificationBus notificationBus) {
    this(dataSource, transactionManager, idGenerator, driverFactories, notificationBus, null);
  }

  protected PostgresqlHarnessStore(
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      IdGenerator idGenerator,
      List<PostgresqlDriverStorageFactory> driverFactories,
      NotificationBus notificationBus,
      WorkspaceCheckpointHook checkpointHook) {
    DataSource requiredDataSource = Objects.requireNonNull(dataSource, "dataSource");
    this.jdbc = new JdbcTemplate(requiredDataSource);
    this.lockLedgerKey = new LockLedgerKey(requiredDataSource);
    this.transactions =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    this.transactions.setName("harness-store");
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.snapshots = new TransactionTemplate(transactionManager);
    this.snapshots.setName("harness-store-snapshot");
    this.snapshots.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    this.snapshots.setReadOnly(true);
    this.outsideTransaction = new TransactionTemplate(transactionManager);
    this.outsideTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    var factories = new HashMap<String, PostgresqlDriverStorageFactory>();
    var owners = new HashMap<WorkTargetType, String>();
    for (var factory : driverFactories) {
      if (factories.putIfAbsent(factory.driverId(), factory) != null) {
        throw new IllegalArgumentException("Duplicate Driver storage: " + factory.driverId());
      }
      for (var type : factory.workTypes()) {
        if (owners.putIfAbsent(type, factory.driverId()) != null) {
          throw new IllegalArgumentException("Duplicate Work type: " + type.value());
        }
      }
    }
    this.driverFactories = Map.copyOf(factories);
    this.workDrivers = Map.copyOf(owners);
    this.notificationBus = Objects.requireNonNull(notificationBus, "notificationBus");
    this.checkpointHook = checkpointHook;
  }

  /**
   * 在受管的 PostgreSQL 事务边界中执行 Store 操作回调。
   *
   * @param callback 接收 {@link HarnessStore.Transaction} 并产生结果的操作函数
   * @param <T> 返回值类型
   * @return 回调返回值
   * @throws IllegalStateException 若当前线程在同一 Store 实例中尝试嵌套开启事务
   */
  @Override
  public <T> T transaction(Function<HarnessStore.Transaction, T> callback) {
    return execute(transactions, callback);
  }

  @Override
  public long nextId() {
    return idGenerator.nextId();
  }

  @Override
  public <T> T readSnapshot(Function<HarnessStore.Transaction, T> callback) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      Integer isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
      if (!Objects.equals(isolation, TransactionDefinition.ISOLATION_REPEATABLE_READ)
          && !Objects.equals(isolation, TransactionDefinition.ISOLATION_SERIALIZABLE)) {
        throw new IllegalStateException("read snapshot requires a repeatable read transaction");
      }
    }
    return execute(snapshots, callback);
  }

  private <T> T execute(
      TransactionTemplate template, Function<HarnessStore.Transaction, T> callback) {
    Objects.requireNonNull(callback, "callback");
    if (Boolean.TRUE.equals(active.get())) {
      throw new IllegalStateException("nested transactions are not supported");
    }
    boolean outerTransaction = TransactionSynchronizationManager.isActualTransactionActive();
    List<Runnable> pending = new ArrayList<>();
    active.set(Boolean.TRUE);
    afterCommitActions.set(pending);
    T result;
    try {
      result =
          template.execute(
              status -> {
                PostgresqlHarnessLocks lockLedger = null;
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                  lockLedger =
                      (PostgresqlHarnessLocks)
                          TransactionSynchronizationManager.getResource(lockLedgerKey);
                  if (lockLedger == null) {
                    lockLedger = new PostgresqlHarnessLocks(null);
                    TransactionSynchronizationManager.bindResource(lockLedgerKey, lockLedger);
                    PostgresqlHarnessLocks ledger = lockLedger;
                    TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                          @Override
                          public void suspend() {
                            TransactionSynchronizationManager.unbindResourceIfPossible(
                                lockLedgerKey);
                          }

                          @Override
                          public void resume() {
                            TransactionSynchronizationManager.bindResource(lockLedgerKey, ledger);
                          }

                          @Override
                          public void afterCompletion(int status) {
                            TransactionSynchronizationManager.unbindResourceIfPossible(
                                lockLedgerKey);
                          }
                        });
                  }
                }
                PostgresqlHarnessTransaction transaction =
                    new PostgresqlHarnessTransaction(
                        jdbc,
                        idGenerator,
                        driverFactories,
                        workDrivers,
                        lockLedger,
                        notificationBus,
                        checkpointHook);
                try {
                  T value = callback.apply(transaction);
                  if (checkpointHook != null) {
                    checkpointHook.beforeCommit(transaction);
                  }
                  transaction.rethrowDatabaseFailure();
                  if (outerTransaction && !pending.isEmpty()) {
                    registerOuterAfterCommit(List.copyOf(pending));
                    pending.clear();
                  }
                  return value;
                } finally {
                  transaction.close();
                  if (lockLedger != null) {
                    lockLedger.bind(null);
                  }
                }
              });
    } finally {
      afterCommitActions.remove();
      active.remove();
    }
    // 提交成功且 store 边界已释放后才执行：动作可开启新事务读取已提交状态；rollback 时异常已在此前抛出，动作不会执行。
    if (!outerTransaction) {
      for (Runnable action : pending) {
        action.run();
      }
    }
    return result;
  }

  /**
   * 把副作用登记到当前 store callback 对应的物理提交之后。
   *
   * <p>无外层事务时在 {@link #transaction} 成功返回前执行；已加入外层 Spring 事务时注册真实 {@code afterCommit}，rollback 不执行。
   */
  @Override
  public void afterCommit(Runnable action) {
    Objects.requireNonNull(action, "action");
    List<Runnable> pending = afterCommitActions.get();
    if (pending == null) {
      throw new IllegalStateException("afterCommit must be registered inside a store transaction");
    }
    pending.add(action);
  }

  private void registerOuterAfterCommit(List<Runnable> actions) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            // Spring 尚未清理已提交的连接和锁账本；挂起两者，让动作中的 REQUIRED 真正开启新事务。
            outsideTransaction.executeWithoutResult(status -> actions.forEach(Runnable::run));
          }
        });
  }
}
