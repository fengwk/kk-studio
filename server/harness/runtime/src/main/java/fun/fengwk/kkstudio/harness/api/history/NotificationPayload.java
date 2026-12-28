package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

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

  /**
   * 该通知是否构成模型输入需求：未请求取消的结果与预算提醒照常唤醒；请求过取消的结果（含 UNKNOWN）只在取消原因为 USER
   * 且接收方仍是内部子任务时继续，其余取消（模型取消、撤权、向下级联及发给主 Agent 的用户取消）只写历史事实。
   */
  public boolean wakesModel(ThreadKind recipientKind) {
    Objects.requireNonNull(recipientKind, "recipientKind");
    if (job == null) {
      return true;
    }
    boolean cancelled = job.status() == JobStatus.CANCELLED || job.cancelReason() != null;
    if (!cancelled) {
      return true;
    }
    return job.cancelReason() == JobCancelReason.USER && recipientKind == ThreadKind.SUBAGENT;
  }

  @Override
  public EntryType type() {
    return EntryType.NOTIFICATION;
  }
}
