package fun.fengwk.kkstudio.harness.runtime.compaction;

import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 在压缩提交事务内从权威 Join 追加任务清单，不依赖摘要模型保留任务身份。 */
public final class CompactionJobs {
  private CompactionJobs() {}

  public static CompactionPayload append(
      CompactionPayload summary, List<ThreadJoin> jobs, List<ShellJob> shellJobs) {
    if (jobs.isEmpty() && shellJobs.isEmpty()) {
      return summary;
    }
    var inventory = new ArrayList<Map<String, String>>();
    inventory.addAll(
        jobs.stream()
            .map(
                job ->
                    Map.of(
                        "jobId",
                        job.invocationId().toString(),
                        "title",
                        job.title(),
                        "kind",
                        "SUBAGENT",
                        "agent",
                        job.agent(),
                        "thread_id",
                        job.childThreadId().toString()))
            .toList());
    for (var job : shellJobs) {
      inventory.add(
          Map.of(
              "jobId",
              job.id().toString(),
              "title",
              job.title(),
              "kind",
              "SHELL",
              "command",
              HarnessJson.STRICT
                  .readTree(job.request())
                  .path("command")
                  .asString()
                  .lines()
                  .findFirst()
                  .orElse(""),
              "deadlineAt",
              job.deadlineAt().toString()));
    }
    return new CompactionPayload(
        summary.summaryText()
            + "\n\nRunning background tasks at compaction commit (results will be delivered automatically):\n"
            + HarnessJson.STRICT.writeValueAsString(inventory),
        summary.assistantMetadata());
  }
}
