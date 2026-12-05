package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Runtime 提供给 Driver 的事务内历史提交端口。
 *
 * <p>暴露 Entry 与 ToolInvocation 的语义插入原语，以及绑定当前 Driver 身份的私有存储视图；不暴露 Thread head/work 请求或 claim
 * 围栏，这些仍由 Runtime 在 Driver 返回后统一执行。端口不开启事务、不执行外部 I/O。
 */
public interface DriverCommit extends DriverStorage {

  UUID nextId();

  Instant now();

  void insertEntry(Entry entry);

  /** 插入同一份已规划的 ToolInvocation siblings。 */
  void insertToolInvocations(List<ToolInvocation> invocations);

  /** Records real exit evidence for a registered DRIVER generation on this Thread. */
  void confirmExecutionExit(ExecutionExitFact expected, ExecutionExitState evidence);
}
