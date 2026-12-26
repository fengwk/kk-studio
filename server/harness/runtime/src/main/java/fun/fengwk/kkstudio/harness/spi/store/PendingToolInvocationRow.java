package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;

import java.util.Objects;
import java.util.UUID;

/**
 * 待处理分页的 storage 投影：等待审批或等待输入（WAITING_APPROVAL / WAITING_INPUT）的 ToolInvocation 及其 owning Thread /
 * Session 坐标。
 *
 * <p>ToolInvocation 已携带 Thread 归属，分页查询从 {@code harness_tool_invocation} join {@code harness_thread}
 * 取得 {@code session_id}，按 {@code (created_at, id)} 游标升序取页；本投影把两者一起返回，由 Runtime 再投影为对外的 {@code
 * PendingInteraction}。
 */
public record PendingToolInvocationRow(ToolInvocation invocation, UUID threadId, UUID sessionId) {

  public PendingToolInvocationRow {
    Objects.requireNonNull(invocation, "invocation");
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(sessionId, "sessionId");
  }
}
