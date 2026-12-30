package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.util.List;

@Component
final class ExecutionThreadJobsOperation extends ExecutionThreadOperation {
  private static final int JOB_LIMIT = 100;

  ExecutionThreadJobsOperation(
      ObjectProvider<HarnessThreadService> threads,
      HarnessThreadExecutionAccess access,
      ObjectMapper json) {
    super("thread.jobs", threads, access, json);
  }

  private record Jobs(
      String threadId, @Nullable String controlId, List<Job> jobs, boolean truncated) {}

  private record Job(
      @Nullable String jobId,
      JobSource source,
      JobKind kind,
      JobStatus status,
      String title,
      boolean canCancel,
      @Nullable String cancelUnavailableReason) {}

  @Override
  Object invoke(Target target, Arguments args) {
    var result = threads().getJobs(target);
    var control = result.controlId();
    var rows =
        result.jobs().stream()
            .limit(JOB_LIMIT)
            .map(
                job -> {
                  boolean managed = job.source() == JobSource.KK;
                  return new Job(
                      managed ? job.jobId() : null,
                      job.source(),
                      job.kind(),
                      job.status(),
                      job.title(),
                      managed && control != null && job.stoppable(),
                      managed ? null : "NATIVE_JOB_ID_UNSUPPORTED");
                })
            .toList();
    return new Jobs(
        target.threadId().toString(),
        control == null ? null : control.toString(),
        rows,
        result.jobs().size() > JOB_LIMIT);
  }
}
