package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits.Admission;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 后台 shell 的事务内权威记录。锁序为 Thread → Tool → ShellJob → Work。 */
public interface ShellJobStore {
  /** owning Thread 必须已锁定；线程限额精确，环境限额无跨线程锁，允许短暂超额。 */
  Admission insert(ShellJob job);

  Optional<ShellJob> find(UUID id);

  /** owning Thread 必须已锁定。 */
  Optional<ShellJob> lockForUpdate(UUID id);

  List<ShellJob> loadUnfinished(UUID threadId);

  /** 批量读取多个 Thread 的未完成 Shell；默认逐个回退，批量存储应覆盖。 */
  default List<ShellJob> loadUnfinishedByThreads(Collection<UUID> threadIds) {
    return threadIds.stream().distinct().flatMap(id -> loadUnfinished(id).stream()).toList();
  }

  /** 环境无关的超期候选，排除有效 Work 租约；调用方须锁后复核。 */
  List<ShellJob> loadOverdue(Instant cutoff, int limit);

  /** 行已锁定，身份和状态转换均须校验。 */
  void update(ShellJob job);

  /** 行已锁定；调用方保证结果交付与退出确认已完成。 */
  void delete(UUID id);
}
