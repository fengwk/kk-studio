package fun.fengwk.kkstudio.harness.api.job;

import java.util.List;

/** 模型工具的自有任务操作端口，执行范围由 Runtime 校验。 */
public interface JobOperations {
  List<JobView> listOwnJobs(Long threadId);

  String cancelOwnJob(Long threadId, String jobId);
}
