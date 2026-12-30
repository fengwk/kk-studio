package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;

/** 后台 Shell 取消/完成竞争、UNKNOWN 取消意图保留与结果回执唤醒语义。 */
class ShellJobCancelSemanticsTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  @Test
  void cancelledUnknownKeepsUnknownAndCancelIntentWithoutWakingMainAgent() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedTurnBaseline(store);
    Long jobId = TestIds.id(25001L);
    store.transaction(
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          var job = newShellJob(jobId, thread.id(), baseline.turnStartEntryId());
          tx.shellJobs().insert(job);
          tx.shellJobs().update(job.start(NOW));
          var cancelling = load(tx, jobId).requestCancellation(JobCancelReason.USER, NOW);
          tx.shellJobs().update(cancelling);
          ShellJobs.finish(tx, cancelling, ShellJobStatus.UNKNOWN, null);
          return null;
        });

    store.transaction(
        tx -> {
          NotificationPayload notification =
              notificationOf(commandFor(tx, baseline.threadId(), jobId));
          assertEquals(JobStatus.UNKNOWN, notification.job().status());
          assertEquals(JobCancelReason.USER, notification.job().cancelReason());
          assertTrue(notification.job().error().contains("stop could not be confirmed"));
          assertFalse(ThreadKind.USER.wakesModelFor(notification));
          assertTrue(ThreadKind.SUBAGENT.wakesModelFor(notification));
          return null;
        });
  }

  @Test
  void firstRecordedWinnerDecidesCancelVsFinishAndProducesOneResult() {
    // 完成先记录：之后的取消意图不再改写结果，且只交付一次回执。
    InMemoryHarnessStore finishStore = new InMemoryHarnessStore();
    var finishFirst = seedTurnBaseline(finishStore);
    Long firstJob = TestIds.id(25002L);
    finishStore.transaction(
        tx -> {
          tx.threads().lockTree(finishFirst.threadId());
          var thread = tx.threads().lock(finishFirst.threadId()).orElseThrow();
          tx.shellJobs().insert(newShellJob(firstJob, thread.id(), finishFirst.turnStartEntryId()));
          tx.shellJobs().update(load(tx, firstJob).start(NOW));
          ShellJob readyToFinish = load(tx, firstJob);
          ShellJob finished = ShellJobs.finish(tx, readyToFinish, ShellJobStatus.SUCCEEDED, null);
          assertEquals(ShellJobStatus.SUCCEEDED, finished.status());
          assertSame(finished, finished.requestCancellation(JobCancelReason.USER, NOW));
          assertThrows(
              IllegalStateException.class,
              () -> finished.finish(ShellJobStatus.CANCELLED, null, NOW));
          return null;
        });
    List<JobReceipt> firstReceipts = resultReceipts(finishStore, finishFirst.threadId(), firstJob);
    assertEquals(1, firstReceipts.size());
    assertEquals(JobStatus.COMPLETED, firstReceipts.getFirst().status());
    assertNull(firstReceipts.getFirst().cancelReason());

    // 取消先记录：迟到完成不能改写成成功；结果只交付一次且不唤醒。
    InMemoryHarnessStore cancelStore = new InMemoryHarnessStore();
    var cancelFirst = seedTurnBaseline(cancelStore);
    Long secondJob = TestIds.id(25003L);
    cancelStore.transaction(
        tx -> {
          tx.threads().lockTree(cancelFirst.threadId());
          var thread = tx.threads().lock(cancelFirst.threadId()).orElseThrow();
          tx.shellJobs()
              .insert(newShellJob(secondJob, thread.id(), cancelFirst.turnStartEntryId()));
          tx.shellJobs().update(load(tx, secondJob).start(NOW));
          ShellJob cancelling = load(tx, secondJob).requestCancellation(JobCancelReason.MODEL, NOW);
          tx.shellJobs().update(cancelling);
          ShellJob finished = ShellJobs.finish(tx, cancelling, ShellJobStatus.SUCCEEDED, null);
          assertEquals(ShellJobStatus.CANCELLED, finished.status());
          assertEquals(JobCancelReason.MODEL, finished.cancelReason());
          assertThrows(
              IllegalStateException.class,
              () -> finished.finish(ShellJobStatus.UNKNOWN, null, NOW));
          return null;
        });
    var commands = resultCommands(cancelStore, cancelFirst.threadId(), secondJob);
    assertEquals(1, commands.size());
    NotificationPayload notification = notificationOf(commands.getFirst());
    assertNotNull(notification.job().cancelReason());
    assertEquals(JobCancelReason.MODEL, notification.job().cancelReason());
    assertFalse(ThreadKind.SUBAGENT.wakesModelFor(notification));
  }

  private static ShellJob newShellJob(Long id, Long threadId, Long turnStartId) {
    return new ShellJob(
        id,
        threadId,
        turnStartId,
        EnvironmentId.of(TestIds.id(25004L)),
        "call-1",
        "Build",
        "{\"command\":\"echo ok\"}",
        ShellJobStatus.READY,
        null,
        null,
        null,
        NOW.minusSeconds(1),
        NOW.minusSeconds(1),
        null,
        null,
        NOW.plusSeconds(60));
  }

  private static ShellJob load(HarnessStore.Transaction tx, Long jobId) {
    return tx.shellJobs().lockForUpdate(jobId).orElseThrow();
  }

  private static ThreadCommand commandFor(HarnessStore.Transaction tx, Long threadId, Long jobId) {
    return tx.commands()
        .findByIdempotencyKey(
            threadId, CommandKeyKind.JOB_RESULT, CommandKeyKind.JOB_RESULT.forInvocation(jobId))
        .orElseThrow();
  }

  private static List<ThreadCommand> resultCommands(
      InMemoryHarnessStore store, Long threadId, Long jobId) {
    return store.transaction(
        tx ->
            tx.commands().listQueued(threadId).stream()
                .filter(c -> c.keyKind() == CommandKeyKind.JOB_RESULT)
                .filter(
                    c -> CommandKeyKind.JOB_RESULT.forInvocation(jobId).equals(c.idempotencyKey()))
                .toList());
  }

  private static List<JobReceipt> resultReceipts(
      InMemoryHarnessStore store, Long threadId, Long jobId) {
    return resultCommands(store, threadId, jobId).stream()
        .map(ShellJobCancelSemanticsTest::notificationOf)
        .map(NotificationPayload::job)
        .toList();
  }

  private static NotificationPayload notificationOf(ThreadCommand command) {
    return ((NotificationCommandPayload) command.payload()).notification();
  }
}
