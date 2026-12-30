package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

/**
 * Runtime 的窄 Agent Driver 契约。
 *
 * <p>Driver 是 Runtime 端口的实现者：只按锁定 Thread 视图准备 Turn、推进已完成响应、投影中立活动/诊断与停止私有执行。组合根向 {@code
 * DriverRegistry} 注册所有可用 Driver，Runtime 按当前 Turn 的 {@link TurnIdentity.AgentRef#driverId()}
 * 路由。Runtime 不动态加载 Driver，不传递 ServiceLocator，也不读取 Driver 私有状态类型。
 *
 * <p>除 {@link #cancelWork} 与 {@link #handoverWork} 外，所有方法都在调用方已有事务内执行：不得开启新事务、不得执行外部
 * I/O、不得执行工具或绕过历史校验。
 */
public interface AgentDriver {

  /** Driver 唯一标识符，匹配 ^[a-z][a-z0-9-]{0,31}$。 */
  String id();

  /** 当前事务内的存活私有执行；默认没有后台执行。 */
  default Optional<DriverExecution> liveExecution(DriverStorage storage, ThreadState thread) {
    return Optional.empty();
  }

  /** 批量读取各 Thread 的存活私有执行（按 threadId 键）；默认逐个回退，访问数据库的 Driver 应覆盖为批量查询。 */
  default Map<Long, DriverExecution> liveExecutions(
      DriverStorage storage, List<ThreadState> threads) {
    Map<Long, DriverExecution> result = new HashMap<>();
    for (ThreadState thread : threads) {
      liveExecution(storage, thread).ifPresent(execution -> result.put(thread.id(), execution));
    }
    return Map.copyOf(result);
  }

  /** Driver 声明空闲手动压缩由摘要分支还是原生程序完成。 */
  ManualCompaction manualCompaction();

  /** 校验 Driver settings JSON object 文本的合法性；不合法时抛出 IllegalArgumentException。 */
  void validateSettings(String settingsJson);

  /** Driver settings 中允许公开投影的字段白名单。默认不公开任何字段；投影方仍只接受字符串或 null 值，未列出的字段与未注册的 Driver 一律不公开。 */
  default Set<String> publicSettingFields() {
    return Set.of();
  }

  /**
   * Driver 自己的 Work 类型与处理器；组合根只注册一次，Dispatcher 按类型路由。
   *
   * <p>不得返回内核 THREAD / TOOL；同一类型只能由一个 Driver 注册。默认无 Work。
   */
  default List<DriverWork> works() {
    return List.of();
  }

  /** Work target types this Driver may request during turn installation. */
  default List<WorkTargetType> workTypes() {
    return works().stream().map(DriverWork::type).toList();
  }

  /**
   * Stop 事务提交后 best-effort 取消本 Driver 的本地执行。
   *
   * <p>参数是 {@link DriverStopResult#executionIds()} 中的执行身份；实现不得抛出异常来改变 Stop 结果，Runtime 只在边界记录失败。默认
   * no-op。
   */
  default void cancelWork(Long executionId) {}

  /**
   * 停机时在事务外调用：不再接收 Work，放弃本节点仍在运行的执行并释放 claim，由接手的节点恢复。
   *
   * <p>放弃后本节点不再写入这些执行的任何结果。幂等；默认没有跨越 Work 处理器返回的本地执行。
   */
  default void handoverWork() {}

  /**
   * Thread 深删第一阶段：按 Driver 锁阶梯锁定私有行，返回这些行持有的 Work target。
   *
   * <p>在 Command 已锁定、ToolInvocation 未锁定前调用；实现只使用调用方事务，不删除任何事实。默认无私有状态。
   */
  default List<WorkTarget> lockThreadStateForDeletion(DriverStorage storage, List<Long> threadIds) {
    return List.of();
  }

  /**
   * Thread 深删第二阶段：Work 与 ToolInvocation 已删除后，删除第一阶段已锁定的私有行。
   *
   * <p>必须在 Thread 行删除前完成；实现不得重新解释删除顺序。默认无私有状态。
   */
  default void deleteLockedThreadState(
      DriverStorage storage, List<Long> threadIds, List<WorkTarget> lockedWorkTargets) {}

  /** Native compaction advisory: inspect only the supplied history and private read view. */
  default ManualCompactionAvailability nativeCompactionAvailability(
      CompactThreadCommand.Idle target, ThreadState thread, EntryPath path, DriverStorage storage) {
    return ManualCompactionAvailability.disabled(
        ManualCompactionAvailability.DisabledReason.EXECUTION_UNSUPPORTED);
  }

  /**
   * 该 Driver 对给定 reason 是否在准入时延后写入模型 TURN_START：返回 true 时 Runtime 先写原生启动事实 Entry
   * 锚定本次输入与身份，直到模型步骤证据由 Driver 自行写 TURN_START；准入/启动阶段无模型的拒绝或终止由 Runtime/Driver 写独立终止事实 Entry 闭合，不写
   * TURN_END。
   */
  default boolean defersTurnStart(TurnStartReason reason) {
    return false;
  }

  /**
   * 解析 candidate Turn；成功时只返回语义计划，具体私有状态由 {@code install} 提交。只用于真实模型 Turn，父 Thread 压缩协调走 {@link
   * #resolveCompaction}。
   *
   * @param preparationJson 被消费用户输入携带的 Driver 解释准备结果；没有时为 null
   */
  TurnResolution resolveTurn(
      Long rootSessionId, ThreadState thread, EntryPath candidatePath, String preparationJson);

  /** Resolves a candidate using this Driver's private read view in the planning transaction. */
  default TurnResolution resolveTurn(
      Long rootSessionId,
      ThreadState thread,
      EntryPath candidatePath,
      String preparationJson,
      DriverStorage storage) {
    return resolveTurn(rootSessionId, thread, candidatePath, preparationJson);
  }

  /**
   * 解析父 Thread 的非 Turn 压缩协调：candidatePath 含未持久化的开放 COMPACTION_START。SUMMARY 模式返回 {@link
   * TurnResolution.Compaction} 或 Rejected；NATIVE 模式返回 {@link TurnResolution.Accepted}（其 install 以
   * COMPACTION_START 为锚点）或 Rejected。
   */
  default TurnResolution resolveCompaction(
      Long rootSessionId,
      ThreadState thread,
      EntryPath candidatePath,
      String preparationJson,
      DriverStorage storage) {
    return new TurnResolution.Rejected(
        new AssistantError(
            "COMPACTION_UNSUPPORTED", "Driver does not support this compaction mode."));
  }

  /**
   * 当前模型上下文窗口，用于压缩预算判断；没有有限窗口或无法解析时返回空。
   *
   * <p>实现只能读取当前 Agent/模型，不写状态、不做外部 I/O、不在规划事务外开启事务。
   */
  default OptionalInt contextWindow(
      TurnIdentity.AgentRef agent, ExecutionSelection executionOverride) {
    return OptionalInt.empty();
  }

  /** 追帧准入：只投影本 Thread 自有 open Turn 在当前 head 上的尝试，不加载输出内容。 */
  Optional<GenerationAttempt> generationAttempt(
      DriverStorage storage, ThreadState thread, Long turnStartEntryId);

  /** 只读取当前 open Turn 的 Driver 状态，不取得 Driver 私有行锁。调用方须使用一致性快照或已锁定 Thread； 返回值仅用于读取投影，不授予执行或变更权限。 */
  LockedDriverState readState(DriverStorage storage, ThreadState thread, EntryCurrentState state);

  /** 锁定当前 open Turn 的 Driver 状态，供执行和变更使用。没有状态时返回 {@link DriverActivity#NONE} 的实现。 */
  LockedDriverState lockState(DriverStorage storage, ThreadState thread, EntryCurrentState state);

  /** 把已终止的 generation 结果物化为公共 Entry/ToolInvocation，并清理 Driver 私有 terminal 状态。 */
  DriverApplied applyResponse(
      ThreadState thread, EntryPath path, LockedDriverState state, DriverCommit commit);

  /**
   * 从本 Driver 形成并已闭合的 Turn 历史中选择最终回答入口；正常关闭与退出补结算共用同一 Driver 实现。
   *
   * <p>{@code turnEntries} 为 TURN_START 之后、TURN_END 之前的连续 Entry。默认只接受紧邻 TURN_END 的 ASSISTANT
   * 消息；在助手结果后写入自有工具尾部的 Driver 覆盖此方法声明回答与尾部的关系。
   */
  default Long finalAnswerEntry(
      TurnEndOutcome outcome, boolean continueModel, List<Entry> turnEntries) {
    return FinalAnswerEntry.resolve(outcome, continueModel, turnEntries);
  }

  /** 公共 tool batch 追加完成后的 Driver 附加校验与清理。没有私有 generation 时必须是 no-op。 */
  void completeToolBatch(
      ThreadState thread,
      EntryPath path,
      LockedDriverState state,
      List<ToolInvocation> siblings,
      DriverCommit commit);

  /** Requests cancellation of a Driver-native live Job; null means no matching live Job. */
  default DriverWorkRequest cancelJob(ThreadState thread, String jobId, DriverCommit commit) {
    return null;
  }

  /**
   * 停止 Driver 执行；返回已追加 barrier 与需要提交后取消的本地执行身份。
   *
   * <p>Tool 批次停止时，公共工具结果已物化且工具子行已删除，但 {@code thread} 与 {@code path} 仍指向结算前的 assistant head，供 Driver
   * 校验并清理私有父记录；全部操作属于同一事务。
   */
  DriverStopResult stop(
      ThreadState thread,
      EntryPath path,
      LockedDriverState state,
      DriverCommit commit,
      UUID stopRequestId,
      TurnEndReason reason);
}
