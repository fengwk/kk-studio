package fun.fengwk.kkstudio.harness.api.thread;

import fun.fengwk.kkstudio.harness.api.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.UnconfirmedExecution;
import fun.fengwk.kkstudio.harness.api.generation.FailureProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 一致性加锁下的一个 Thread 的不可变投影：durable {@link ThreadState}、当前 Entry 状态、本次读取的 {@link EntrySlice}、已入队
 * Commands，以及 Driver 的中立 generation 诊断、当前 live tool siblings 与按 invocation ID 关联的 durable task Join
 * 子 Thread。
 *
 * <p>完整读取的 slice base 为 null，可以重建完整路径。增量读取只携带游标之后的 Entry，不得把增量包装成完整路径。Join 子 Thread 映射只含同一事务中已找到的
 * durable task Join。generation 仅在 Driver 活动或响应待处理时提供；工具阶段由公共 tool siblings 表示。失败诊断由 {@link
 * GenerationProjection#failures()} 提供，快照不暴露 Driver 私有类型。
 *
 * <p>本记录构造器仅校验 head 与 slice 结构合法性，以及 generation 归属于本 Thread 当前的 open turn。generation 中
 * requestHeadEntryId 与 resultEntryId 的祖先归属由唯一的事务内读取方（HarnessRuntime 的快照读取路径）在构造前通过 isAncestor
 * 校验，本记录构造器不对增量切片做成员包含性假设。
 *
 * <p>记录只携带公共值类型：{@link #runtimeStatus()} 与 {@link #outcome()} 是纯值投影，状态机内部的上下文分类不外泄到本边界。
 */
public record ThreadSnapshot(
    ThreadState thread,
    EntryCurrentState entryState,
    EntrySlice entrySlice,
    List<ThreadCommand> queuedCommands,
    GenerationProjection generation,
    List<ToolInvocation> toolSiblings,
    Map<UUID, UUID> toolChildThreadIds,
    List<StoppedThreadReceipt> stopReceipts,
    List<UnconfirmedExecution> unconfirmedExecutions,
    ThreadRuntimeStatus runtimeStatus,
    TurnIdentity activeIdentity,
    List<JobView> jobs) {

  public ThreadSnapshot {
    thread = Objects.requireNonNull(thread, "thread");
    entryState = Objects.requireNonNull(entryState, "entryState");
    entrySlice = Objects.requireNonNull(entrySlice, "entrySlice");
    if (!thread.headEntryId().equals(entryState.head().id())) {
      throw new IllegalArgumentException("entry state head must be the thread head");
    }
    if (entrySlice.entries().isEmpty()) {
      if (entrySlice.baseEntryId() == null
          || !entrySlice.baseEntryId().equals(entryState.head().id())) {
        throw new IllegalArgumentException(
            "an empty entry slice must name the current head as base");
      }
    } else if (!entrySlice.entries().getLast().id().equals(entryState.head().id())) {
      throw new IllegalArgumentException("entry slice must end at the current head");
    }
    queuedCommands = List.copyOf(Objects.requireNonNull(queuedCommands, "queuedCommands"));
    toolSiblings = List.copyOf(Objects.requireNonNull(toolSiblings, "toolSiblings"));
    toolChildThreadIds =
        Map.copyOf(Objects.requireNonNull(toolChildThreadIds, "toolChildThreadIds"));
    Objects.requireNonNull(runtimeStatus, "runtimeStatus");
    jobs = List.copyOf(jobs);
    if (generation != null) {
      validateGeneration(thread, entryState, generation);
    }
    stopReceipts = List.copyOf(Objects.requireNonNull(stopReceipts, "stopReceipts"));
    unconfirmedExecutions =
        List.copyOf(Objects.requireNonNull(unconfirmedExecutions, "unconfirmedExecutions"));
  }

  /** Driver 投影必须归属于本 Thread 的同一个 open turn。 */
  private static void validateGeneration(
      ThreadState thread, EntryCurrentState state, GenerationProjection generation) {
    Entry turn =
        state
            .openTurnStart()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "driver generation requires an open TURN_START for thread " + thread.id()));
    if (!(turn.payload() instanceof TurnStartPayload start)
        || !thread.id().equals(start.ownerThreadId())
        || !turn.id().equals(generation.turnStartEntryId())) {
      throw new IllegalStateException(
          "driver generation does not belong to thread " + thread.id() + " turn " + turn.id());
    }
  }

  /** 仅 UNCONFIRMED 事实阻塞收敛；ABANDONED 已由用户显式解除阻塞。 */
  public boolean hasUnconfirmedExecution() {
    return !unconfirmedExecutions.isEmpty();
  }

  /** 当前 generation 尚未物化的 failed attempt 投影。 */
  public List<FailureProjection> generationFailures() {
    return generation == null ? List.of() : generation.failures();
  }

  /** outcome 评估的共享纯值算法：只取决于运行状态是否为 IDLE 以及实际 head 是否为 TURN_END。 */
  public static TurnEndOutcome evaluateOutcome(
      ThreadRuntimeStatus status, EntryCurrentState entryState) {
    if (status != ThreadRuntimeStatus.IDLE) {
      return null;
    }
    if (entryState.head().payload() instanceof TurnEndPayload end) {
      return end.outcome();
    }
    return null;
  }

  /**
   * 仅当运行时状态为 {@link ThreadRuntimeStatus#IDLE} 且实际 head 是 {@code TURN_END} 时返回其 outcome；其它状态与 head
   * 一律为 null。
   */
  public TurnEndOutcome outcome() {
    return evaluateOutcome(runtimeStatus(), entryState);
  }
}
