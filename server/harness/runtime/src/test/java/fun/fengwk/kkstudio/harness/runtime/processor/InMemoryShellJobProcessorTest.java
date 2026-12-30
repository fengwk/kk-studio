package fun.fengwk.kkstudio.harness.runtime.processor;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityClaimListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 只能在内存 Store 时钟下确定性推进截止时间的用例；不进入 PostgreSQL 继承变体。 */
class InMemoryShellJobProcessorTest extends ShellJobProcessorTest {

  @Override
  protected HarnessStore createStore() {
    return new InMemoryHarnessStore((node, env, now) -> true);
  }

  private InMemoryHarnessStore memoryStore() {
    return (InMemoryHarnessStore) store;
  }

  @Test
  void expiredRunningCancellationIsUnknownWithoutFabricatingExit() {
    processor.process(claim());
    cancelJob();
    memoryStore().setNow(job().deadlineAt().plus(ShellJobProcessor.EXIT_GRACE));
    heartbeatTick.run();
    assertTrue(remote.handle.terminated);
    deliveredJob(ShellJobStatus.UNKNOWN);
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void expiredClaimCannotAcknowledgeExitWithoutDurableResult() {
    var original = claim();
    assertEquals(ProcessResult.STARTED, processor.process(original));
    var oldListener = assertInstanceOf(EnvironmentCapabilityClaimListener.class, remote.listener);
    var handle = remote.handle;
    var leaseUntil =
        store.transaction(tx -> tx.work().find(original.target()).orElseThrow().leaseUntil());
    memoryStore().setNow(leaseUntil.plusMillis(1));
    heartbeatTick.run();
    assertFalse(processor.cancel(jobId), "expired execution must leave the local claim registry");
    var replacement = claim();
    assertEquals(original.target(), replacement.target());
    assertNotEquals(original.leaseToken(), replacement.leaseToken());

    remote.result(0, "EXITED");

    assertTrue(oldListener.claimReleased());
    assertFalse(oldListener.readyToConfirmExit());
    assertFalse(handle.cancelled);
    assertFalse(handle.terminated);
    assertEquals(ShellJobStatus.RUNNING, job().status());
    assertNull(job().deliveryCommandSequence());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void offlineReadySweepExpiresWithoutClaim() {
    memoryStore().setNow(job().deadlineAt().plusSeconds(120));
    var sweep = new ShellJobSweep(store);
    sweep.sweep();
    sweep.sweep();
    assertEquals("The command did not start.", deletedJobReceipt(JobStatus.TIMED_OUT).error());
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
  }

  @Test
  void runningSweepSkipsLeaseThenExpiresWithoutRemoteExitProof() {
    processor.process(claim());
    var sweep = new ShellJobSweep(store);
    memoryStore().setNow(job().deadlineAt().plusSeconds(120));
    sweep.sweep();
    assertEquals(ShellJobStatus.RUNNING, job().status());
    assertNull(job().deliveryCommandSequence());
    processor.close();
    sweep.sweep();
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.UNKNOWN);
    assertEquals("The command started, but its outcome is unknown.", receipt().error());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void sweptReceiptOnlyClaimsNotStartedWhenNothingRan(boolean started) {
    if (started) {
      processor.process(claim());
      processor.close();
    }
    memoryStore().setNow(job().deadlineAt().plusSeconds(120));
    new ShellJobSweep(store).sweep();
    if (started) {
      deliveredJob(ShellJobStatus.UNKNOWN);
    } else {
      assertTrue(storedJob().isEmpty());
    }
    JobReceipt receipt = receipt();
    assertEquals(started ? JobStatus.UNKNOWN : JobStatus.TIMED_OUT, receipt.status());
    assertEquals(
        started ? "The command started, but its outcome is unknown." : "The command did not start.",
        receipt.error());
  }

  @Test
  void unavailableBeyondExitGraceConfirmsNotStartedInsteadOfUnknown() {
    Instant overdue = job().deadlineAt().plus(ShellJobProcessor.EXIT_GRACE);
    remote.duringInvoke =
        () -> {
          memoryStore().setNow(overdue);
          throw new EnvironmentCapabilityUnavailableException("not sent");
        };

    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    assertEquals("The command did not start.", deletedJobReceipt(JobStatus.TIMED_OUT).error());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
  }

  @Test
  void unavailableAtDeadlineConfirmsNotStartedImmediately() {
    Instant deadline = job().deadlineAt();
    remote.duringInvoke =
        () -> {
          memoryStore().setNow(deadline);
          throw new EnvironmentCapabilityUnavailableException("not sent");
        };

    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    assertEquals("The command did not start.", deletedJobReceipt(JobStatus.TIMED_OUT).error());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void attachBodyFailureAfterDeadlineConfirmsNotStartedImmediately() {
    Instant deadline = job().deadlineAt();
    afterPrepareBeforeAttach = () -> memoryStore().setNow(deadline);
    failNextAttachBody.set(true);

    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    assertEquals(0, remote.invokes);
    assertEquals("The command did not start.", deletedJobReceipt(JobStatus.TIMED_OUT).error());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
  }

  @Test
  void sendUncertainBeyondExitGraceRemainsUnknownAndUnconfirmed() {
    Instant overdue = job().deadlineAt().plus(ShellJobProcessor.EXIT_GRACE);
    remote.duringInvoke =
        () -> {
          memoryStore().setNow(overdue);
          throw new EnvironmentCapabilitySendUncertainException("uncertain");
        };

    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    deliveredJob(ShellJobStatus.UNKNOWN);
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void attachUnavailableBeyondExitGraceNeverFabricatesNotStarted() {
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    processor.close();
    processor = newProcessor();
    Instant overdue = job().deadlineAt().plus(ShellJobProcessor.EXIT_GRACE);
    memoryStore().setNow(overdue);
    remote.attachFailure = new EnvironmentCapabilityUnavailableException("offline");

    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    deliveredJob(ShellJobStatus.UNKNOWN);
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void overdueHeartbeatAndCompletionRaceDeliversOnce() throws Exception {
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    memoryStore().setNow(job().deadlineAt().plus(ShellJobProcessor.EXIT_GRACE));
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var overdue =
          workers.submit(
              () -> {
                start.await();
                heartbeatTick.run();
                return null;
              });
      var complete =
          workers.submit(
              () -> {
                start.await();
                remote.result(0, "EXITED");
                return null;
              });
      start.countDown();
      overdue.get(10, TimeUnit.SECONDS);
      complete.get(10, TimeUnit.SECONDS);
    }
    ShellJobStatus status = job().status();
    assertTrue(status == ShellJobStatus.SUCCEEDED || status == ShellJobStatus.UNKNOWN);
    deliveredJob(status);
  }
}
