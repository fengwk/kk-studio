package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** 同一事务内读取当前线程仍存活的后台任务；快照与模型工具共用。 */
public final class LiveJobs {
  private LiveJobs() {}

  public static List<JobView> read(
      HarnessStore.Transaction tx,
      ThreadState thread,
      ExecutionActivity activity,
      DriverRegistry drivers) {
    return Stream.concat(
            Stream.concat(
                activity.jobs().stream(), SubagentJobs.read(tx, thread, drivers).stream()),
            tx.shellJobs().loadUnfinished(thread.id()).stream().map(ShellJob::toJobView))
        .filter(job -> !job.status().isTerminal())
        .sorted(Comparator.comparing(JobView::startedAt).thenComparing(JobView::jobId))
        .toList();
  }
}
