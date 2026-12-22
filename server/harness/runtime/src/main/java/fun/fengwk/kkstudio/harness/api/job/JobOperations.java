package fun.fengwk.kkstudio.harness.api.job;

import java.util.List;
import java.util.UUID;

/** 模型工具的自有任务操作端口，执行范围由 Runtime 校验。 */
public interface JobOperations {
  List<JobView> listOwnJobs(UUID threadId);

  String cancelOwnJob(UUID threadId, String jobId);
}
