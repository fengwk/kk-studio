package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.thread.ThreadState;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Thread 聚合的事务内视图。
 *
 * <p>Thread 行携带当前 projection；一般更新必须已锁定且通过 {@link ThreadState#validateTransition}。批量删除同时清理其子事实。
 */
public interface ThreadStore {

  /** 插入新 Thread；head Entry 必须属于同一 Session。 */
  void insert(ThreadState thread);

  /** 按 id 读取 Thread；不存在返回 {@link Optional#empty()}。 */
  Optional<ThreadState> find(Long id);

  /** 批量按 id 读取存在的 Thread；默认逐个回退，支持批量存储的实现应覆盖以避免 N+1。 */
  default List<ThreadState> findAll(Collection<Long> ids) {
    return ids.stream().map(this::find).flatMap(Optional::stream).toList();
  }

  /** 锁定 Thread 行（FOR UPDATE）；不存在返回空且不产生锁。 */
  Optional<ThreadState> lock(Long id);

  /** 更新 Thread current state；要求行已在本事务锁定。 */
  void update(ThreadState thread);

  /** Requires Session and Thread locks. Applies only {@link ThreadState#renameBranch}. */
  void renameBranch(Long threadId, String name);

  /** 按 {@code (createdAt, id)} 升序读取 Session 的全部 Thread，供生命周期内部操作使用。 */
  List<ThreadState> listBySession(Long sessionId);

  /** 按 {@code (createdAt, id)} 升序读取 Session 的 USER Thread。 */
  List<ThreadState> listUserBySession(Long sessionId);

  /** 按 数字 ID 升序读取直接子 Thread。 */
  List<ThreadState> listChildren(Long parentThreadId);

  /** 由不可变 parent 链派生 head-to-root 祖先（包含自身）。 */
  List<Long> findAncestorChain(Long threadId);

  /** 读取执行根为 rootThreadId 的全部 Thread（含根自身）。 */
  List<ThreadState> listByRoot(Long rootThreadId);

  /** 在 Join 准入锁之后、任何 Session/Thread/Work 锁之前获取执行树锁。 */
  void lockTree(Long rootThreadId);

  /** 在目标公开根及 Session 锁内，拒绝未完成的检查点并保留共享历史的检查点。 */
  void prepareBranchDeletion(ThreadState root);

  /**
   * 批量删除 Thread 及其全部 Command / Driver 私有行 / ToolInvocation / Work / Join / Stop 回执；要求所有 Thread 已按
   * 数字 ID 升序锁定。Driver 私有行由 {@link DriverThreadDeletion} 生命周期清理，调用方必须传入组合根的 Driver 生命周期；不持有 Driver
   * 私有行的调用方传入不含任何 Driver 的 {@link DriverThreadDeletion} 实现。
   */
  int delete(List<Long> threadIds, DriverThreadDeletion driverDeletion);
}
