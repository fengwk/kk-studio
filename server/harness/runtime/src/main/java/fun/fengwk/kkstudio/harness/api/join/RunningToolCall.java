package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;

import java.util.Objects;

/** 仍在 RUNNING 且所属 Thread 未停止的工具调用的窄读取结果：执行根、当前 head 与冻结身份。 */
public record RunningToolCall(Long rootThreadId, Long headEntryId, TurnIdentity identity) {

  public RunningToolCall {
    if (rootThreadId != null && rootThreadId <= 0) {
      throw new IllegalArgumentException("rootThreadId must be positive");
    }
    if (headEntryId != null && headEntryId <= 0) {
      throw new IllegalArgumentException("headEntryId must be positive");
    }
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    Objects.requireNonNull(headEntryId, "headEntryId");
    Objects.requireNonNull(identity, "identity");
  }
}
