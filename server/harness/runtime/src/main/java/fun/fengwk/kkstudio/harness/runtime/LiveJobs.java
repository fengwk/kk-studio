package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** 同一事务内读取当前线程仍存活的后台任务。 */
public final class LiveJobs {
  private LiveJobs() {}

  public static List<JobView> read(
      HarnessStore.Transaction tx, ThreadState thread, DriverRegistry drivers) {
    return Stream.concat(
            Stream.concat(
                ExecutionActivity.read(tx, thread, drivers).jobs().stream(),
                SubagentJobs.read(tx, thread).stream()),
            tx.shellJobs().loadUnfinished(thread.id()).stream().map(LiveJobs::shellView))
        .filter(job -> !job.status().isTerminal())
        .sorted(Comparator.comparing(JobView::startedAt).thenComparing(JobView::jobId))
        .toList();
  }

  private static JobView shellView(ShellJob shell) {
    var job = shell.toJobView();
    String command = HarnessJson.STRICT.readTree(shell.request()).path("command").asText();
    String first = command.lines().findFirst().orElse("");
    first = first.substring(0, Math.min(200, first.length()));
    return new JobView(
        job.jobId(),
        job.kind(),
        job.status(),
        job.title(),
        job.toolCallId(),
        job.agent(),
        job.model(),
        first,
        job.waitingJobs(),
        job.turns(),
        job.toolCalls(),
        job.childThreadId(),
        job.startedAt(),
        job.deadlineAt(),
        job.endedAt(),
        job.stoppable());
  }
}
