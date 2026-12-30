package fun.fengwk.kkstudio.platform.harness.dto;

import fun.fengwk.kkstudio.harness.api.job.JobSource;

/** 单个后台任务取消；无操作重放仍要求提供格式有效的 controlId。 */
public record HarnessJobCancelDTO(String controlId, JobSource source, String jobId) {}
