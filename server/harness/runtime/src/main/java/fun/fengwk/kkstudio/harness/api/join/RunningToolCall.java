package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;

import java.util.Objects;
import java.util.UUID;

/** 仍在 RUNNING 且所属 Thread 未停止的工具调用的窄读取结果：所属 Thread、执行根、当前 head 与冻结身份。 */
public record RunningToolCall(
    UUID threadId, UUID rootThreadId, UUID headEntryId, TurnIdentity identity) {

  public RunningToolCall {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    Objects.requireNonNull(headEntryId, "headEntryId");
    Objects.requireNonNull(identity, "identity");
  }
}
