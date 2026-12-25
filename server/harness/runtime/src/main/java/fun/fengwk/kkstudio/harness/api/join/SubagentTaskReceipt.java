package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.job.JobTitles;

import java.util.Objects;
import java.util.UUID;

/** 子代理委派已持久接受的回执：目标子 Thread、原任务 Join id、非空标题，以及本次是否追加到运行中的任务。 */
public record SubagentTaskReceipt(UUID threadId, UUID jobId, String title, boolean appended) {

  public SubagentTaskReceipt {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(jobId, "jobId");
    title = JobTitles.normalize(title);
  }
}
