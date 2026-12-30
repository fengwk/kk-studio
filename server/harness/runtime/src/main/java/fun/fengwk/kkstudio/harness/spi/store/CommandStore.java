package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Thread Command 聚合的事务内视图。
 *
 * <p>Command 只能以 QUEUED 插入，并按 Thread 内单调 sequence 推进。Command 锁必须发生在 Thread 锁之后。
 */
public interface CommandStore {

  /** 按 {@code (threadId, idempotencyKey)} 幂等查找 Command。 */
  default Optional<ThreadCommand> findByIdempotencyKey(Long threadId, UUID idempotencyKey) {
    return findByIdempotencyKey(threadId, CommandKeyKind.EXTERNAL, idempotencyKey);
  }

  Optional<ThreadCommand> findByIdempotencyKey(
      Long threadId, CommandKeyKind keyKind, UUID idempotencyKey);

  /** 按 {@code (threadId, sequence)} 定位 Command；不产生业务行锁。 */
  Optional<ThreadCommand> find(Long threadId, long sequence);

  /** 读取 Thread 全部 QUEUED Command；要求 Thread 已锁定，返回行视为已锁定。 */
  List<ThreadCommand> loadQueued(Long threadId);

  /** 从一致读快照列出 QUEUED Command，不取得或登记写锁。 */
  List<ThreadCommand> listQueued(Long threadId);

  /** 批量列出多个 Thread 的 QUEUED Command；默认逐个回退，批量存储应覆盖。 */
  default List<ThreadCommand> listQueuedBatch(Collection<Long> threadIds) {
    return threadIds.stream().distinct().flatMap(id -> listQueued(id).stream()).toList();
  }

  /** 读取 sequence 大于给定值的 APPLIED NOTIFICATION Command，按 sequence 升序。 */
  List<ThreadCommand> loadAppliedNotificationsAfter(Long threadId, long afterSequence);

  /**
   * 判断是否存在 sequence 大于给定值、且会唤醒该 Thread 的 APPLIED NOTIFICATION Command（与 ThreadKind.wakesModelFor
   * 同一判据）。
   */
  boolean hasAppliedNotificationAfter(Long threadId, long afterSequence);

  /** 批量判定各 Thread 是否存在水位之后的未消费通知（与 {@link #hasAppliedNotificationAfter} 同判据）。 */
  default Set<Long> threadsWithUnconsumedNotification(Map<Long, Long> afterByThread) {
    Set<Long> result = new HashSet<>();
    for (var entry : afterByThread.entrySet()) {
      if (hasAppliedNotificationAfter(entry.getKey(), entry.getValue())) {
        result.add(entry.getKey());
      }
    }
    return result;
  }

  /** 读取指定 stopRequestId 取消的全部 Command，按 sequence 升序。 */
  List<ThreadCommand> loadCancelledByRequest(Long threadId, UUID stopRequestId);

  /** 批量插入 QUEUED Command；要求 Thread 已锁定。 */
  void insert(List<ThreadCommand> commands);

  /** 批量更新 Command 生命周期；要求行与 Thread 均已锁定。 */
  void update(List<ThreadCommand> commands);
}
