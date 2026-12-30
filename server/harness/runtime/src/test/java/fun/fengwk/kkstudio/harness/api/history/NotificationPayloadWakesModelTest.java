package fun.fengwk.kkstudio.harness.api.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.util.List;

/** 非 Local 取消回执唤醒矩阵：取消来源 × 结果状态 × 直接接收方 Thread 用途。 */
class NotificationPayloadWakesModelTest {

  @Test
  void nonCancelledOutcomesAndBudgetAlwaysWake() {
    for (ThreadKind recipient : ThreadKind.values()) {
      assertTrue(recipient.wakesModelFor(budget()));
      for (JobStatus status : JobStatus.values()) {
        if (status.isTerminal() && status != JobStatus.CANCELLED) {
          assertTrue(
              recipient.wakesModelFor(payload(receipt(status, null))), status + " on " + recipient);
        }
      }
      // 未请求取消的 UNKNOWN 照常唤醒。
      assertTrue(recipient.wakesModelFor(payload(receipt(JobStatus.UNKNOWN, null))));
    }
  }

  @Test
  void cancelledUnknownKeepsUnknownAndFollowsCancelWakeRule() {
    JobReceipt unknownUser = receipt(JobStatus.UNKNOWN, JobCancelReason.USER);
    assertEquals(JobStatus.UNKNOWN, unknownUser.status());
    assertEquals(JobCancelReason.USER, unknownUser.cancelReason());
    assertTrue(ThreadKind.SUBAGENT.wakesModelFor(payload(unknownUser)));
    assertFalse(ThreadKind.USER.wakesModelFor(payload(unknownUser)));
    assertFalse(ThreadKind.COMPACTION.wakesModelFor(payload(unknownUser)));

    for (JobCancelReason reason : JobCancelReason.values()) {
      for (JobStatus status : new JobStatus[] {JobStatus.CANCELLED, JobStatus.UNKNOWN}) {
        NotificationPayload notification = payload(receipt(status, reason));
        boolean expected = reason == JobCancelReason.USER;
        assertEquals(expected, ThreadKind.SUBAGENT.wakesModelFor(notification));
        assertFalse(ThreadKind.USER.wakesModelFor(notification));
      }
    }
    assertThrows(
        IllegalArgumentException.class, () -> receipt(JobStatus.COMPLETED, JobCancelReason.USER));
  }

  @Test
  void cancelledWithoutRecordedReasonDoesNotWake() {
    assertFalse(ThreadKind.USER.wakesModelFor(payload(receipt(JobStatus.CANCELLED, null))));
    assertFalse(ThreadKind.SUBAGENT.wakesModelFor(payload(receipt(JobStatus.CANCELLED, null))));
  }

  private static NotificationPayload budget() {
    return new NotificationPayload(
        TestIds.key(25001L),
        NotificationKind.JOB_WAIT_REMINDER,
        TestIds.id(25002L),
        null,
        new JobWaitReminder(
            1, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 5, "Shell job"))));
  }

  private static NotificationPayload payload(JobReceipt job) {
    return new NotificationPayload(
        TestIds.key(25003L), NotificationKind.JOB_RESULT, TestIds.id(25004L), job, null);
  }

  private static JobReceipt receipt(JobStatus status, JobCancelReason reason) {
    return new JobReceipt(
        "job-1",
        JobKind.SUBAGENT,
        status,
        "task",
        null,
        TestIds.id(25005L),
        null,
        null,
        reason,
        JobSource.NATIVE);
  }
}
