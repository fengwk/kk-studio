package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次 terminal 结果物化后的事实；Runtime 据此推进 Thread、唤醒与结算 Join。
 *
 * @param headEntryId 物化后本 Thread 应推进到的 head
 * @param finalAnswerEntryId 冻结的最终回答入口（仅 Complete），否则 null
 * @param terminal 本次执行是否已达不可继续的终止边界（可结算 Join）
 * @param continueModel 关闭的 turn 是否携带 continueModel 义务
 * @param toolPhase 是否进入 active Tool phase（保留 Model 行与 READY siblings）
 * @param outcome 实际写入的 TURN_END outcome（toolPhase 时为 null）
 * @param toolInvocations active Tool phase 新物化的 siblings（供调用方按 READY 槽位请求 Work）
 */
public record DriverApplied(
    UUID headEntryId,
    UUID finalAnswerEntryId,
    boolean terminal,
    boolean continueModel,
    boolean toolPhase,
    TurnEndOutcome outcome,
    List<ToolInvocation> toolInvocations) {

  public DriverApplied {
    headEntryId = Objects.requireNonNull(headEntryId, "headEntryId");
    toolInvocations = List.copyOf(Objects.requireNonNull(toolInvocations, "toolInvocations"));
  }
}
