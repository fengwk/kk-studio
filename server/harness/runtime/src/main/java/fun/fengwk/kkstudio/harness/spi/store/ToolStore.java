package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.interaction.EnvironmentToolWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWait;
import fun.fengwk.kkstudio.harness.api.join.RunningToolCall;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * ToolInvocation 聚合的事务内视图。
 *
 * <p>ToolInvocation 行只保存 current state；terminal 结果物化后由 batch apply 删除。同 Assistant Entry 的 siblings
 * 按 callIndex 加锁，锁级位于 Work 之前。
 */
public interface ToolStore {

  /** 按 id 读取 ToolInvocation；不存在返回 {@link Optional#empty()}。 */
  Optional<ToolInvocation> find(Long id);

  /** 窄查询仍在 RUNNING 且所属 Thread 未停止的工具调用上下文；不存在、已结束或 Thread 已停止时返回空。 */
  Optional<RunningToolCall> findRunningToolCall(Long id);

  /** 锁定 ToolInvocation 行；不存在返回空且不产生锁。 */
  Optional<ToolInvocation> lock(Long id);

  /** 读取 Assistant Entry 的全部 ToolInvocation，按 callIndex 升序。 */
  List<ToolInvocation> loadByAssistantEntry(Long assistantEntryId);

  /** 读取并统一锁定 Assistant Entry 的全部 ToolInvocation，按 callIndex 升序。 */
  List<ToolInvocation> lockByAssistantEntry(Long assistantEntryId);

  /** 按 {@code (createdAt, id)} 稳定读取等待输入的 ToolInvocation 分页。 */
  /**
   * Both cursor components are null for the first page; otherwise they are a strict lower bound.
   */
  List<PendingToolInvocationRow> listPending(Instant afterCreatedAt, Long afterId, int limit);

  /** 先分组再分页读取冻结环境的待领取调用，不判断环境连接。 */
  /**
   * Both cursor components are null for the first page; otherwise they are a strict lower bound.
   */
  List<PendingEnvironmentWait> listEnvironmentWaitCandidates(
      Instant afterRepresentativeCreatedAt, Long afterRepresentativeInvocationId, int limit);

  /** 按调用读取环境等待只读快照。 */
  List<EnvironmentToolWait> listEnvironmentWaits(Collection<Long> invocationIds);

  /** 批量插入 ToolInvocation；要求 Thread 已锁定。 */
  void insert(List<ToolInvocation> invocations);

  /** 批量更新 ToolInvocation current state；要求行已锁定。 */
  void update(List<ToolInvocation> invocations);

  /** 批量删除已锁定的 ToolInvocation 行并返回删除行数。 */
  int deleteByIds(List<Long> toolInvocationIds);
}
