package fun.fengwk.kkstudio.harness.api.history;

import java.util.Objects;

/**
 * 无模型调用的显式停止边界：只记录停止原因与所有者 Thread，不开启也不关闭任何 Turn。
 *
 * <p>根请求、节点请求与回执锚点关系由 {@code harness_thread_stop_receipt} 表达；被取消的输入由 command 行的 {@code
 * stopRequestId} 事实表达；最后有效历史位置即本 Entry 的父位置。纯停止不能作为可恢复的模型切点。
 */
public record StopPayload(TurnEndReason reason, Long ownerThreadId) implements EntryPayload {

  public StopPayload {
    if (ownerThreadId != null && ownerThreadId <= 0) {
      throw new IllegalArgumentException("ownerThreadId must be positive");
    }
    Objects.requireNonNull(ownerThreadId, "ownerThreadId");
    if (reason != TurnEndReason.USER_STOP && reason != TurnEndReason.ACCESS_REVOKED) {
      throw new IllegalArgumentException(
          "stop boundary requires reason USER_STOP or ACCESS_REVOKED");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.STOP;
  }
}
