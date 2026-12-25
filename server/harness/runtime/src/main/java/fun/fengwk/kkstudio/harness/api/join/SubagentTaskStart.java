package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * 子代理任务准入所需的、无法从 {@link SubagentTaskRequest} 推出的事实：父 head、目标 Agent、软预算、准入上限与最终输入构造器。
 *
 * <p>{@code input} 只在开始新任务时于目标 Thread 写入或锁定后调用一次；重放和追加都不调用它。
 */
public record SubagentTaskStart(
    SubagentTaskRequest request,
    UUID parentHeadEntryId,
    UUID agentId,
    Integer maxTurns,
    int maxDepth,
    int maxConcurrentChildren,
    int maxConcurrentThreads,
    Function<ThreadState, UserMessageCommandPayload> input) {

  public SubagentTaskStart {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(parentHeadEntryId, "parentHeadEntryId");
    Objects.requireNonNull(agentId, "agentId");
    if (maxTurns != null && maxTurns <= 0) {
      throw new IllegalArgumentException("maxTurns must be positive");
    }
    if (maxDepth < 1 || maxConcurrentChildren < 1 || maxConcurrentThreads < 1) {
      throw new IllegalArgumentException("admission limits must be positive");
    }
    Objects.requireNonNull(input, "input");
  }
}
