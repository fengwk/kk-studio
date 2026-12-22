package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits.Admission;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.UUID;

/** 后台 shell 的事务内登记与取消入口；调用方须先持有 owning Thread 锁。 */
public final class ShellJobs {
  private ShellJobs() {}

  public static Admission register(HarnessStore.Transaction tx, ShellJob job) {
    Admission admission = tx.shellJobs().insert(job);
    if (admission == Admission.ACCEPTED) {
      tx.work().request(new WorkTarget(WorkTargetType.JOB, job.id()), job.environmentId());
    }
    return admission;
  }

  /** 调用方必须先锁 Thread；重复取消和已结束任务都是 no-op。 */
  public static void requestCancel(
      HarnessStore.Transaction tx, UUID jobId, ShellJobCancelReason reason) {
    ShellJob job = tx.shellJobs().lockForUpdate(jobId).orElseThrow();
    if (!job.status().terminal()) {
      tx.shellJobs().update(job.requestCancellation(reason, tx.now()));
      tx.work().request(new WorkTarget(WorkTargetType.JOB, job.id()), job.environmentId());
    }
  }
}
