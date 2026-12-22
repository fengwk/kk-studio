package fun.fengwk.kkstudio.harness.api.command;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.Objects;
import java.util.UUID;

/**
 * 系统通知 command payload：{@link ThreadCommandType#NOTIFICATION}。
 *
 * <p>异步委派的结果可携带派发回合的冻结身份，仅供开轮使用，不进入历史通知正文。普通 HTTP 客户端不允许提交该类型。
 */
public record NotificationCommandPayload(
    UUID notificationId,
    NotificationKind kind,
    UUID sourceThreadId,
    AgentMessage message,
    JobReceipt job,
    TurnIdentity dispatchIdentity)
    implements ThreadCommandPayload {

  public NotificationCommandPayload {
    notificationId = Objects.requireNonNull(notificationId, "notificationId");
    kind = Objects.requireNonNull(kind, "kind");
    sourceThreadId = Objects.requireNonNull(sourceThreadId, "sourceThreadId");
    message = Objects.requireNonNull(message, "message");
    if ((kind == NotificationKind.JOB_RESULT) != (job != null)) {
      throw new IllegalArgumentException("JOB_RESULT requires job; TASK_BUDGET forbids job");
    }
    if (message.role() != AgentMessageRole.USER) {
      throw new IllegalArgumentException("NOTIFICATION requires a USER AgentMessage");
    }
  }

  /** Cancellation receipts are recorded without creating model input demand. */
  public boolean wakesModel() {
    return job == null || job.status() != JobStatus.CANCELLED;
  }

  @Override
  public ThreadCommandType type() {
    return ThreadCommandType.NOTIFICATION;
  }
}
