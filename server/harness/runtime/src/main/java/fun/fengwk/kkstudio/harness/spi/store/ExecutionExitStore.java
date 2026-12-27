package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 执行退出账本聚合的事务内视图。
 *
 * <p>登记身份不可更换；确认、放弃与访问资格撤销标记都不获取新的行锁。
 */
public interface ExecutionExitStore {

  /** 登记一次执行代次；相同 executionId 必须携带完全相同的身份。 */
  ExecutionExitFact register(ExecutionExitFact fact);

  /** 把已登记代次单向推进到真实退出证据。 */
  Optional<ExecutionExitFact> confirm(
      ExecutionExitFact expected, ExecutionExitState state, Instant confirmedAt);

  /** 用用户显式放弃解除收敛阻塞；不是物理退出。 */
  Optional<ExecutionExitFact> abandon(ExecutionExitFact expected, Instant abandonedAt);

  /** 为精确执行代次记录访问权限撤销时间，不改变退出证据。仅允许 owning Thread 已锁定且事实仍未确认时首次写入； 同一代次的重复调用保留首次时间。 */
  void markAccessRevoked(ExecutionExitFact expected, Instant at);

  /** 读取 Thread 上尚未确认退出的执行代次。 */
  List<ExecutionExitFact> loadUnconfirmed(UUID threadId);

  /** 批量读取多个 Thread 的未确认退出；默认逐个回退，批量存储应覆盖。 */
  default List<ExecutionExitFact> loadUnconfirmedByThreads(Collection<UUID> threadIds) {
    return threadIds.stream().distinct().flatMap(id -> loadUnconfirmed(id).stream()).toList();
  }

  /** 读取 Thread 上尚未取得真实退出证据的放弃执行代次。 */
  List<ExecutionExitFact> loadAbandoned(UUID threadId);

  /** 读取指定 Environment 下全部尚未确认退出的远端执行代次，按 (registeredAt, executionId) 升序排序。 */
  List<ExecutionExitFact> loadUnconfirmedRemote(EnvironmentId environmentId);

  /** 读取指定 Invocation 与 attempt 下全部远端执行代次，按 (registeredAt, executionId) 升序排序。 */
  List<ExecutionExitFact> loadRemote(UUID invocationId, int attempt);

  /** 按 executionId 读取执行代次。 */
  Optional<ExecutionExitFact> find(UUID executionId);
}
