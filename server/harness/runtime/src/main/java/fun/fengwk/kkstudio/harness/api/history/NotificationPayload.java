package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;

import java.util.Objects;
import java.util.UUID;

/**
 * 物化到历史的系统通知 Entry payload：{@link EntryType#NOTIFICATION}。
 *
 * <p>通知只保存一份结构化结果：{@link NotificationKind#JOB_RESULT} 必须携带终态 job 回执并禁止预算字段；{@link
 * NotificationKind#TASK_BUDGET} 必须携带步数预算并禁止 job 字段。给模型的文字由 {@link NotificationText} 从这些字段生成。
 */
public record NotificationPayload(
    UUID notificationId,
    NotificationKind kind,
    UUID sourceThreadId,
    @Nullable JobReceipt job,
    @Nullable TaskBudget budget)
    implements EntryPayload {

  public NotificationPayload {
    notificationId = Objects.requireNonNull(notificationId, "notificationId");
    kind = Objects.requireNonNull(kind, "kind");
    sourceThreadId = Objects.requireNonNull(sourceThreadId, "sourceThreadId");
    if ((kind == NotificationKind.JOB_RESULT) != (job != null)) {
      throw new IllegalArgumentException("JOB_RESULT requires job; TASK_BUDGET forbids job");
    }
    if ((kind == NotificationKind.TASK_BUDGET) != (budget != null)) {
      throw new IllegalArgumentException("TASK_BUDGET requires budget; JOB_RESULT forbids budget");
    }
  }

  /** 取消回执只记录事实，不构成模型输入需求。 */
  public boolean wakesModel() {
    return job == null || job.status() != JobStatus.CANCELLED;
  }

  @Override
  public EntryType type() {
    return EntryType.NOTIFICATION;
  }
}
