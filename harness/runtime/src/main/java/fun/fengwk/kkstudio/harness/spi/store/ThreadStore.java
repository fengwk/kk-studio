package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.thread.ExecutionRootFacts;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActiveWork;
import fun.fengwk.kkstudio.harness.spi.driver.DriverThreadDeletion;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Thread 聚合的事务内视图。
 *
 * <p>Thread 行携带当前 projection；更新必须已锁定且通过 {@link ThreadState#validateTransition}。批量删除同时清理其子事实。
 */
public interface ThreadStore {

  /** 插入新 Thread；head Entry 必须属于同一 Session。 */
  void insert(ThreadState thread);

  /** 按 id 读取 Thread；不存在返回 {@link Optional#empty()}。 */
  Optional<ThreadState> find(UUID id);

  /** 锁定 Thread 行（FOR UPDATE）；不存在返回空且不产生锁。 */
  Optional<ThreadState> lock(UUID id);

  /** 更新 Thread current state；要求行已在本事务锁定。 */
  void update(ThreadState thread);

  /** 按 {@code (createdAt, id)} 升序读取 Session 的全部 Thread，供生命周期内部操作使用。 */
  List<ThreadState> listBySession(UUID sessionId);

  /** 按 {@code (createdAt, id)} 升序读取 Session 的 USER Thread。 */
  List<ThreadState> listUserBySession(UUID sessionId);

  /** 无锁批量读取指定 Session 的 USER 执行根 ID；任一 Session 不存在时抛出异常。 */
  List<UUID> listUserExecutionRoots(Collection<UUID> sessionIds);

  /** 一次批量读取指定执行根的成员 Thread ID，含根本身。 */
  List<UUID> listThreadIdsByRoots(List<UUID> rootThreadIds);

  /** 用调用方在同一快照读取的 Driver Work 批量汇总执行根事实；未知或非根 ID 不返回。 */
  List<ExecutionRootFacts> findExecutionFacts(
      List<UUID> rootThreadIds, List<DriverActiveWork> driverWork);

  /** 按 UUID 升序读取直接子 Thread。 */
  List<ThreadState> listChildren(UUID parentThreadId);

  /** 由不可变 parent 链派生 head-to-root 祖先（包含自身）。 */
  List<UUID> findAncestorChain(UUID threadId);

  /** 读取执行根为 rootThreadId 的全部 Thread（含根自身）。 */
  List<ThreadState> listByRoot(UUID rootThreadId);

  /** 在 Join 准入锁之后、任何 Session/Thread/Work 锁之前获取执行树锁。 */
  void lockTree(UUID rootThreadId);

  /**
   * 批量删除 Thread 及其全部 Command / Driver 私有行 / ToolInvocation / Work / Join / Stop 回执；要求所有 Thread 已按
   * UUID 升序锁定。Driver 私有行由 {@link DriverThreadDeletion} 生命周期清理，调用方必须传入组合根的 Driver 生命周期；不持有 Driver
   * 私有行的调用方显式传入 {@link DriverThreadDeletion#NONE}。
   */
  int delete(List<UUID> threadIds, DriverThreadDeletion driverDeletion);
}
