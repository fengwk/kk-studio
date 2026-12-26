package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.util.List;
import java.util.UUID;

/**
 * 事务内 Driver 状态的中立视图。
 *
 * <p>实现可以持有 Driver 私有状态，但 Runtime 只能通过本接口读取活动类别与中立投影，不得强转或读取实现字段。实例只在产生它的 store transaction 内有效；只有
 * {@link AgentDriver#lockState} 返回的状态可用于执行和变更，{@link AgentDriver#readState} 返回的状态仅供读取。
 */
public interface LockedDriverState {

  DriverActivity activity();

  /** 本次 generation 冻结的 request head；无状态时为 {@code null}。 */
  UUID requestHeadEntryId();

  /** 已挂接的结果 Entry；尚未挂接时为 {@code null}。 */
  UUID resultEntryId();

  /** 中立诊断投影；无状态时为 {@code null}。 */
  GenerationProjection projection();

  /** Driver generation 的稳定身份；无状态时为 {@code null}。 */
  default UUID generationId() {
    return null;
  }

  /**
   * 当前 generation 持有、以 Driver 私有身份为键的 Work 邮箱，没有时为 null。
   *
   * <p>Stop 在 Work 锁阶段按规范顺序锁定并删除它；以 Thread 为键的 AGENT Work 由 Runtime 为每个停止的 Thread 统一围栏，不经本方法声明。
   */
  default WorkTarget workTarget() {
    return null;
  }

  /**
   * Stop 期间需按规范顺序预先锁定但不得在此阶段无条件删除的 Driver Work 目标（如本地受管执行）。
   *
   * <p>由 {@link AgentDriver#stop} 根据物理执行事实在已持锁状态下决定立即删除或唤醒，避免跨线程 Stop 破坏 Work 锁序。
   */
  default List<WorkTarget> retainedWorkTargets() {
    return List.of();
  }

  /** head 是否恰为 request basis 且尚无结果。 */
  default boolean atBasis(UUID headEntryId) {
    return requestHeadEntryId() != null
        && requestHeadEntryId().equals(headEntryId)
        && resultEntryId() == null;
  }

  /** head 是否恰为已挂接的结果。 */
  default boolean resultAt(UUID headEntryId) {
    return resultEntryId() != null && resultEntryId().equals(headEntryId);
  }

  /** 发起当前工具批次的模型请求声明的消费者媒体能力；无模型请求时为中性能力。 */
  default TurnMediaCapabilities mediaCapabilities() {
    return TurnMediaCapabilities.NONE;
  }

  /** 发起当前工具批次的模型请求使用的图片输入档位；无模型请求时为 null。 */
  default ImageInputTier imageInputTier() {
    return null;
  }

  /**
   * Image tier from the invocation that issued the current tool batch; missing capabilities are a
   * contract failure.
   */
  default ImageInputTier requireImageInputTier(String subject) {
    ImageInputTier tier = imageInputTier();
    if (tier == null) {
      throw new IllegalStateException(subject + " has no model request capabilities");
    }
    return tier;
  }
}
