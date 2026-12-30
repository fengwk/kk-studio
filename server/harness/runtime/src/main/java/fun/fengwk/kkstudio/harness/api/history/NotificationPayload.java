package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.job.JobReceipt;

import java.util.Objects;
import java.util.UUID;

/**
 * 物化到历史的系统通知 Entry payload：{@link EntryType#NOTIFICATION}。
 *
 * <p>通知只保存一份结构化结果：{@link NotificationKind#JOB_RESULT} 必须携带终态 job 回执并禁止等待提醒字段；{@link
 * NotificationKind#JOB_WAIT_REMINDER} 必须携带等待快照并禁止 job 字段。给模型的文字由 {@link NotificationText} 从这些字段生成。
 */
public record NotificationPayload(
    UUID notificationId,
    NotificationKind kind,
    Long sourceThreadId,
    @Nullable JobReceipt job,
    @Nullable JobWaitReminder waitReminder)
    implements EntryPayload {

  public NotificationPayload {
    if (sourceThreadId != null && sourceThreadId <= 0) {
      throw new IllegalArgumentException("sourceThreadId must be positive");
    }
    notificationId = Objects.requireNonNull(notificationId, "notificationId");
    kind = Objects.requireNonNull(kind, "kind");
    sourceThreadId = Objects.requireNonNull(sourceThreadId, "sourceThreadId");
    if ((kind == NotificationKind.JOB_RESULT) != (job != null)) {
      throw new IllegalArgumentException("JOB_RESULT requires job; JOB_WAIT_REMINDER forbids job");
    }
    if ((kind == NotificationKind.JOB_WAIT_REMINDER) != (waitReminder != null)) {
      throw new IllegalArgumentException(
          "JOB_WAIT_REMINDER requires waitReminder; JOB_RESULT forbids waitReminder");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.NOTIFICATION;
  }
}
