package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;

import java.util.Objects;
import java.util.function.BiFunction;

/**
 * 子代理任务准入所需的、无法从 {@link SubagentTaskRequest} 推出的事实：父 head、目标 Agent、软预算、准入上限与最终输入构造器。
 *
 * <p>{@code input} 只在开始新任务时于目标 Thread 写入或锁定后调用一次，传入该 Thread 和本次授权代次；重放和追加都不调用它。
 */
public record SubagentTaskStart(
    SubagentTaskRequest request,
    Long parentHeadEntryId,
    Long agentId,
    Integer maxTurns,
    int maxDepth,
    int maxConcurrentChildren,
    int maxConcurrentThreads,
    BiFunction<ThreadState, Long, UserMessageCommandPayload> input) {

  public SubagentTaskStart {
    if (parentHeadEntryId != null && parentHeadEntryId <= 0) {
      throw new IllegalArgumentException("parentHeadEntryId must be positive");
    }
    if (agentId != null && agentId <= 0) {
      throw new IllegalArgumentException("agentId must be positive");
    }
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(parentHeadEntryId, "parentHeadEntryId");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(input, "input");
  }
}
