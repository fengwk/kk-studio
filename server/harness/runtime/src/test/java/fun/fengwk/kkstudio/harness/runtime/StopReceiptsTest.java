package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;

import java.util.List;

/** Stop 回执组装：人工输入筛选、节点回执、结果排序与 replay 保序。 */
class StopReceiptsTest {

  @Test
  void cancelledInputsKeepOnlyHumanInputsInSequenceOrder() {
    ThreadCommand user = command(1L, userMessagePayload("first"));
    ThreadCommand custom = command(2L, new CustomMessageCommandPayload(userMessage("custom")));
    ThreadCommand notification =
        command(
            3L,
            new NotificationCommandPayload(
                new NotificationPayload(
                    key(11L),
                    NotificationKind.JOB_RESULT,
                    id(12L),
                    new JobReceipt(
                        "job",
                        JobKind.SUBAGENT,
                        JobStatus.COMPLETED,
                        "agent",
                        null,
                        null,
                        null,
                        null,
                        null,
                        JobSource.NATIVE),
                    null)));
    ThreadCommand budgetNotification =
        command(
            4L,
            new NotificationCommandPayload(
                new NotificationPayload(
                    key(13L),
                    NotificationKind.JOB_WAIT_REMINDER,
                    id(14L),
                    null,
                    new JobWaitReminder(
                        3,
                        List.of(
                            new JobWaitReminder.Item("job", JobKind.SHELL, 10, "Shell job"))))));

    List<CancelledThreadInput> inputs =
        StopReceipts.cancelledInputs(List.of(user, custom, notification, budgetNotification));

    assertEquals(List.of(1L), inputs.stream().map(CancelledThreadInput::sequence).toList());
    assertTrue(inputs.get(0).payload() instanceof UserMessageCommandPayload);
  }

  @Test
  void nodeReceiptCarriesAllCancelledCountsButOnlyHumanDrafts() {
    ThreadState stopped = stoppedThread(id(21L));
    List<ThreadCommand> cancelled =
        List.of(
            command(1L, userMessagePayload("first")),
            command(2L, new CustomMessageCommandPayload(userMessage("custom"))));

    StoppedThreadReceipt receipt =
        StopReceipts.nodeReceipt(
            stopped, key(22L), id(23L), cancelled, JobCancelReason.USER, id(24L), id(25L));

    assertEquals(stopped.id(), receipt.threadId());
    assertEquals(key(22L), receipt.stopRequestId());
    assertEquals(id(23L), receipt.stopBoundaryEntryId());
    assertEquals(id(24L), receipt.actorId());
    assertEquals(id(25L), receipt.controlId());
    assertEquals(2, receipt.cancelledCommandCount());
    assertEquals(
        List.of(1L),
        receipt.cancelledInputs().stream().map(CancelledThreadInput::sequence).toList());
  }

  @Test
  void commitSortsFirstStopReceiptsAndCarriesLocalCancellation() {
    ThreadState target = stoppedThread(id(31L));
    StoppedThreadReceipt later = receipt(id(33L));
    StoppedThreadReceipt earlier = receipt(id(32L));

    StopControl.Commit commit =
        StopReceipts.commit(target, List.of(later, earlier), List.of(id(41L)), List.of(id(42L)));

    assertFalse(commit.result().replayed());
    assertEquals(target, commit.result().thread());
    assertEquals(List.of(earlier, later), commit.result().stoppedThreads());
    assertEquals(List.of(id(41L)), commit.driverExecutionIds());
    assertEquals(List.of(id(42L)), commit.toolExecutionIds());
  }

  @Test
  void replayKeepsPersistedReceiptOrderAndCancelsNothingLocally() {
    ThreadState target = stoppedThread(id(51L));
    List<StoppedThreadReceipt> stored = List.of(receipt(id(53L)), receipt(id(52L)));

    StopControl.Commit commit = StopReceipts.replay(target, stored);

    assertTrue(commit.result().replayed());
    assertEquals(target, commit.result().thread());
    assertEquals(stored, commit.result().stoppedThreads());
    assertTrue(commit.driverExecutionIds().isEmpty());
    assertTrue(commit.toolExecutionIds().isEmpty());
  }

  @Test
  void targetReceiptIsRequiredForFirstStop() {
    assertDoesNotThrow(() -> StopReceipts.requireTargetReceipt(List.of(receipt(id(61L))), id(61L)));
    assertThrows(
        IllegalStateException.class,
        () -> StopReceipts.requireTargetReceipt(List.of(receipt(id(61L))), id(62L)));
  }

  @Test
  void receiptOrderFollowsNumericIdOrder() {
    List<Long> sortedIds = List.of(id(71L), id(72L), id(73L)).stream().sorted().toList();
    assertEquals(
        sortedIds,
        StopReceipts.commit(
                stoppedThread(id(71L)),
                List.of(receipt(id(73L)), receipt(id(71L)), receipt(id(72L))),
                List.of(),
                List.of())
            .result()
            .stoppedThreads()
            .stream()
            .map(StoppedThreadReceipt::threadId)
            .toList());
  }

  private static ThreadCommand command(long sequence, ThreadCommandPayload payload) {
    return new ThreadCommand(
        id(1L),
        sequence,
        payload,
        key(100L + sequence),
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        null,
        null,
        null,
        T1);
  }

  private static AgentMessage userMessage(String text) {
    return userMessagePayload(text).message();
  }

  private static StoppedThreadReceipt receipt(Long threadId) {
    return new StoppedThreadReceipt(
        threadId, key(90L), id(91L), 0, List.of(), JobCancelReason.USER, null, null);
  }

  private static ThreadState stoppedThread(Long threadId) {
    return new ThreadState(
        threadId,
        id(2L),
        null,
        id(3L),
        CREATION_REQUEST_HASH,
        "main",
        threadId,
        null,
        ThreadKind.USER,
        null,
        ThreadExecutionControl.STOPPED,
        0,
        1,
        1,
        T0,
        T1);
  }
}
