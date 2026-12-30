package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.job.JobTitles;

import java.util.Objects;

/** 子代理委派已持久接受的回执：目标子 Thread、原任务 Join id、非空标题，以及本次是否追加到运行中的任务。 */
public record SubagentTaskReceipt(Long threadId, Long jobId, String title, boolean appended) {

  public SubagentTaskReceipt {
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    if (jobId != null && jobId <= 0) {
      throw new IllegalArgumentException("jobId must be positive");
    }
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(jobId, "jobId");
    title = JobTitles.normalize(title);
  }
}
