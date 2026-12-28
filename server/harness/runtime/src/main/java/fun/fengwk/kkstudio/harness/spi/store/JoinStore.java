package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Thread Join 聚合的事务内视图。
 *
 * <p>携带 frozen task 策略的 Join 准入先获取全局准入锁，再获取执行树锁；Join 行随源 Command 同事务创建。
 */
public interface JoinStore {

  /** 在任何 tree / Session / Thread / Invocation / Work 锁之前获取全局 Join 准入事务级锁。 */
  void lockAdmission();

  /** 插入 Join；源 command 必须同事务存在。 */
  void insert(ThreadJoin join);

  /** 按 invocationId 读取 Join。 */
  Optional<ThreadJoin> find(UUID invocationId);

  /** 按源命令序号升序读取子线程的全部 Join。 */
  List<ThreadJoin> loadByChild(UUID childThreadId);

  /** 读取子 Thread 上尚未冻结结果的 Join。 */
  List<ThreadJoin> loadIncomplete(UUID childThreadId);

  /** 按创建时间、调用 ID 读取父线程尚未冻结的 NOTIFY_PARENT Join。 */
  List<ThreadJoin> loadIncompleteChildren(UUID parentThreadId);

  /** 一次批量读取父线程的全部未冻结通知子任务展示事实。 */
  List<ChildJobFacts> loadChildJobFacts(UUID parentThreadId);

  /** 统计父 Thread 下未完成的通知子 Join 数量。 */
  int countIncompleteChildren(UUID parentThreadId);

  /** 批量统计各 parent 未完成通知子 Join 数（只含正计数键）；默认逐个回退，批量存储应覆盖。 */
  default Map<UUID, Integer> countIncompleteChildrenByParent(Collection<UUID> parentIds) {
    Map<UUID, Integer> result = new HashMap<>();
    for (UUID parent : parentIds.stream().distinct().toList()) {
      int count = countIncompleteChildren(parent);
      if (count > 0) {
        result.put(parent, count);
      }
    }
    return result;
  }

  /** 判断父 Thread 是否存在未完成的 SETTLE_OWNER_TURN 子 Join。 */
  boolean hasIncompleteOwnerChild(UUID parentThreadId);

  /** 批量找出存在未完成 SETTLE_OWNER_TURN 子 Join 的 parent id；默认逐个回退。 */
  default Set<UUID> parentIdsWithIncompleteOwnerChild(Collection<UUID> parentIds) {
    Set<UUID> result = new HashSet<>();
    for (UUID parent : parentIds.stream().distinct().toList()) {
      if (hasIncompleteOwnerChild(parent)) {
        result.add(parent);
      }
    }
    return result;
  }

  /** 全局统计未完成的执行子 Join 数量。 */
  int countIncompleteSubagent();

  /** 更新 Join；只允许首次冻结、单调提醒与首次交付。 */
  void update(ThreadJoin join);

  /** 整体删除一批 Thread 涉及的 Join 并返回行数。 */
  int deleteForThreads(List<UUID> threadIds);
}
