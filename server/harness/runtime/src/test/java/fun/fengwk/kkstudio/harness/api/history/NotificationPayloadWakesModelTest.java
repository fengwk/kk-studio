package fun.fengwk.kkstudio.harness.api.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.util.UUID;

/** 非 Local 取消回执唤醒矩阵：取消来源 × 结果状态 × 直接接收方 Thread 用途。 */
class NotificationPayloadWakesModelTest {

  @Test
  void nonCancelledOutcomesAndBudgetAlwaysWake() {
    for (ThreadKind recipient : ThreadKind.values()) {
      assertTrue(budget().wakesModel(recipient));
      for (JobStatus status : JobStatus.values()) {
        if (status.isTerminal() && status != JobStatus.CANCELLED) {
          assertTrue(
              payload(receipt(status, null)).wakesModel(recipient), status + " on " + recipient);
        }
      }
      // 未请求取消的 UNKNOWN 照常唤醒。
      assertTrue(payload(receipt(JobStatus.UNKNOWN, null)).wakesModel(recipient));
    }
  }

  @Test
  void cancelledUnknownKeepsUnknownAndFollowsCancelWakeRule() {
    JobReceipt unknownUser = receipt(JobStatus.UNKNOWN, JobCancelReason.USER);
    assertEquals(JobStatus.UNKNOWN, unknownUser.status());
    assertEquals(JobCancelReason.USER, unknownUser.cancelReason());
    assertTrue(payload(unknownUser).wakesModel(ThreadKind.SUBAGENT));
    assertFalse(payload(unknownUser).wakesModel(ThreadKind.USER));
    assertFalse(payload(unknownUser).wakesModel(ThreadKind.COMPACTION));

    for (JobCancelReason reason : JobCancelReason.values()) {
      for (JobStatus status : new JobStatus[] {JobStatus.CANCELLED, JobStatus.UNKNOWN}) {
        NotificationPayload notification = payload(receipt(status, reason));
        boolean expected = reason == JobCancelReason.USER;
        assertEquals(expected, notification.wakesModel(ThreadKind.SUBAGENT));
        assertFalse(notification.wakesModel(ThreadKind.USER));
      }
    }
    assertThrows(
        IllegalArgumentException.class, () -> receipt(JobStatus.COMPLETED, JobCancelReason.USER));
  }

  @Test
  void cancelledWithoutRecordedReasonDoesNotWake() {
    assertFalse(payload(receipt(JobStatus.CANCELLED, null)).wakesModel(ThreadKind.USER));
    assertFalse(payload(receipt(JobStatus.CANCELLED, null)).wakesModel(ThreadKind.SUBAGENT));
  }

  private static NotificationPayload budget() {
    return new NotificationPayload(
        UUID.randomUUID(),
        NotificationKind.TASK_BUDGET,
        UUID.randomUUID(),
        null,
        new TaskBudget(1, 5));
  }

  private static NotificationPayload payload(JobReceipt job) {
    return new NotificationPayload(
        UUID.randomUUID(), NotificationKind.JOB_RESULT, UUID.randomUUID(), job, null);
  }

  private static JobReceipt receipt(JobStatus status, JobCancelReason reason) {
    return new JobReceipt(
        "job-1", JobKind.SUBAGENT, status, "task", null, UUID.randomUUID(), null, null, reason);
  }
}
