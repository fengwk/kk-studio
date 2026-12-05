package fun.fengwk.kkstudio.harness.builtin.port.store;

import fun.fengwk.kkstudio.harness.spi.driver.DriverActiveWork;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Builtin Driver 的私有持久化端口。
 *
 * <p>不是通用 UnitOfWork：{@link #in(HarnessStore.Transaction)} 只把调用方已开启的 Runtime 事务投影为窄 typed 视图。生产实现与
 * Runtime transaction 共享同一连接、数据库时间、锁序跟踪与 rollback-only 状态；视图自身绝不开启事务。
 *
 * <p>模型状态 CRUD 只存在于本接口；Runtime 不导入本类型。
 */
public interface BuiltinStore {

  /** 取得当前 Runtime 事务上的 Builtin typed 视图；transaction 必须由同一 Store 的运行时产生。 */
  Transaction in(HarnessStore.Transaction tx);

  interface PrivateModels {

    Optional<ModelInvocation> findModelInvocation(UUID id);

    Optional<ModelInvocation> lockModelInvocation(UUID id);

    Optional<ModelInvocation> findModelInvocationByTurn(UUID threadId, UUID turnStartEntryId);

    List<ModelInvocation> findModelInvocationsByThread(UUID threadId);

    List<DriverActiveWork> readActiveModelWork(List<UUID> threadIds);

    void insertModelInvocation(ModelInvocation invocation);

    void updateModelInvocation(ModelInvocation invocation);

    boolean deleteModelInvocation(UUID modelInvocationId);
  }

  interface Transaction extends HarnessStore.Transaction {

    Optional<ModelInvocation> findModelInvocation(UUID id);

    Optional<ModelInvocation> lockModelInvocation(UUID id);

    Optional<ModelInvocation> findModelInvocationByTurn(UUID threadId, UUID turnStartEntryId);

    /** 读取 Thread 的全部模型状态行，按 id 升序；Thread 深删的 Driver 生命周期使用。 */
    List<ModelInvocation> findModelInvocationsByThread(UUID threadId);

    /** 批量读取 READY / RUNNING 的模型调用对应的 Work，不加锁。 */
    List<DriverActiveWork> readActiveModelWork(List<UUID> threadIds);

    void insertModelInvocation(ModelInvocation invocation);

    void updateModelInvocation(ModelInvocation invocation);

    boolean deleteModelInvocation(UUID modelInvocationId);

    boolean isModelGroupMemberCooling(
        String groupName, long groupVersion, String memberModelName, String memberVariant);

    void freezeModelGroupMember(
        String groupName,
        long groupVersion,
        String memberModelName,
        String memberVariant,
        Instant cooldownUntil);

    /** Private, non-transaction view for Driver callbacks. */
    default PrivateModels privateModels() {
      Transaction transaction = this;
      return new PrivateModels() {
        @Override
        public Optional<ModelInvocation> findModelInvocation(UUID id) {
          return transaction.findModelInvocation(id);
        }

        @Override
        public Optional<ModelInvocation> lockModelInvocation(UUID id) {
          return transaction.lockModelInvocation(id);
        }

        @Override
        public Optional<ModelInvocation> findModelInvocationByTurn(
            UUID threadId, UUID turnStartEntryId) {
          return transaction.findModelInvocationByTurn(threadId, turnStartEntryId);
        }

        @Override
        public List<ModelInvocation> findModelInvocationsByThread(UUID threadId) {
          return transaction.findModelInvocationsByThread(threadId);
        }

        @Override
        public List<DriverActiveWork> readActiveModelWork(List<UUID> threadIds) {
          return transaction.readActiveModelWork(threadIds);
        }

        @Override
        public void insertModelInvocation(ModelInvocation invocation) {
          transaction.insertModelInvocation(invocation);
        }

        @Override
        public void updateModelInvocation(ModelInvocation invocation) {
          transaction.updateModelInvocation(invocation);
        }

        @Override
        public boolean deleteModelInvocation(UUID modelInvocationId) {
          return transaction.deleteModelInvocation(modelInvocationId);
        }
      };
    }
  }
}
