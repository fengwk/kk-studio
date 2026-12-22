package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.Objects;
import java.util.UUID;

/**
 * 物化到历史的系统通知 Entry payload：{@link EntryType#NOTIFICATION}。
 *
 * <p>通知身份、类型、来源 Thread 与 USER 消息非空。JOB_RESULT 必须携带终态 job 回执；TASK_BUDGET 不携带 job。
 */
public record NotificationPayload(
    UUID notificationId,
    NotificationKind kind,
    UUID sourceThreadId,
    AgentMessage message,
    JobReceipt job)
    implements EntryPayload {

  public NotificationPayload {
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

  @Override
  public EntryType type() {
    return EntryType.NOTIFICATION;
  }
}
