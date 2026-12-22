package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits.Admission;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.Objects;
import java.util.UUID;

/** 后台 shell 的事务内登记与取消入口；调用方须先持有 owning Thread 锁。 */
public final class ShellJobs {
  @FunctionalInterface
  public interface TerminalListener {
    void onTerminal(HarnessStore.Transaction tx, ThreadState thread, ShellJob job);
  }

  private final TerminalListener terminal;

  public ShellJobs(TerminalListener terminal) {
    this.terminal = Objects.requireNonNull(terminal);
  }

  /** Thread、ShellJob 与 Work 必须已按顺序锁定。 */
  public ShellJob finish(
      HarnessStore.Transaction tx, ShellJob job, ShellJobStatus status, String result) {
    if (job.status() == ShellJobStatus.READY) {
      tx.exits()
          .find(job.id())
          .filter(fact -> !fact.state().confirmed())
          .ifPresent(fact -> tx.exits().confirm(fact, ExecutionExitState.NOT_STARTED, tx.now()));
    }
    ShellJob finished = job.finish(status, result, tx.now());
    tx.shellJobs().update(finished);
    terminal.onTerminal(tx, tx.threads().find(job.threadId()).orElseThrow(), finished);
    tx.work().delete(new WorkTarget(WorkTargetType.JOB, job.id()));
    return finished;
  }

  public static Admission register(HarnessStore.Transaction tx, ShellJob job) {
    Admission admission = tx.shellJobs().insert(job);
    if (admission == Admission.ACCEPTED) {
      tx.work().request(new WorkTarget(WorkTargetType.JOB, job.id()), job.environmentId());
    }
    return admission;
  }

  /** 调用方必须先锁 Thread；重复取消和已结束任务都是 no-op。 */
  public void requestCancel(HarnessStore.Transaction tx, UUID jobId, ShellJobCancelReason reason) {
    ShellJob job = tx.shellJobs().lockForUpdate(jobId).orElseThrow();
    if (!job.status().terminal()) {
      job = job.requestCancellation(reason, tx.now());
      tx.shellJobs().update(job);
      if (job.status() == ShellJobStatus.READY) {
        tx.work().lock(new WorkTarget(WorkTargetType.JOB, job.id()));
        finish(tx, job, ShellJobStatus.CANCELLED, null);
      } else {
        tx.work().request(new WorkTarget(WorkTargetType.JOB, job.id()), job.environmentId());
      }
    }
  }
}
