package fun.fengwk.kkstudio.harness.runtime.processor;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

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
}
