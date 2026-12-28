package fun.fengwk.kkstudio.harness.api.thread;

import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;

/** Thread 的不可变创建用途。 */
public enum ThreadKind {
  /** 用户会话主 Thread 与用户创建的分支。 */
  USER,
  /** task 工具派生的子代理。 */
  SUBAGENT,
  /** 压缩分支。 */
  COMPACTION;

  /** 用户取消（含未确认停止的 UNKNOWN）仅唤醒直接接收结果的内部子 Agent。 */
  public boolean wakesModelFor(NotificationPayload notification) {
    var job = notification.job();
    if (job == null || (job.cancelReason() == null && job.status() != JobStatus.CANCELLED)) {
      return true;
    }
    return this == SUBAGENT && job.cancelReason() == JobCancelReason.USER;
  }
}
