package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;

import java.util.Objects;

/**
 * 一次人工输入提交被接受后的权威事实。
 *
 * <p>人工输入接受后，ToolInvocation 行会在结果物化进 Entry 历史时被物理删除；统一返回本记录让「刚接受」与「结果已物化的重试」 呈现同一份事实：owning
 * Thread、原 ToolInvocation ID、durable 回执（submissionId / actorId / acceptedAt）。{@code materialized}
 * 区分本次是否由已物化的历史回执 replay（true）还是由当前等待调用接受或 replay（false）。
 */
public record ToolInputAcceptance(
    Long threadId, Long toolInvocationId, ToolInputReceipt receipt, boolean materialized) {

  public ToolInputAcceptance {
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    if (toolInvocationId != null && toolInvocationId <= 0) {
      throw new IllegalArgumentException("toolInvocationId must be positive");
    }
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(toolInvocationId, "toolInvocationId");
    Objects.requireNonNull(receipt, "receipt");
  }
}
