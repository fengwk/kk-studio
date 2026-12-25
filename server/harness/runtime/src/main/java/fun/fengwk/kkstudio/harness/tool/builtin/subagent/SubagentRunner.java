package fun.fengwk.kkstudio.harness.tool.builtin.subagent;

import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;

/**
 * Subagent 委派运行时端口。接受必须持久化子 Session/Thread 的源命令与 Join；结果由 Join 匹配后通知父执行。
 *
 * <p>实现必须保证幂等：同一个 {@link SubagentTaskRequest#invocationId()} 重试返回同一子 Thread。
 */
@FunctionalInterface
public interface SubagentRunner {

  /** 接受一次 Subagent 委派；持久接受后立即返回，不等待子任务完成。 */
  SubagentTaskReceipt accept(SubagentTaskRequest request);
}
