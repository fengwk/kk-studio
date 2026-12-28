package fun.fengwk.kkstudio.platform.harness.dto;

/** 单个后台任务取消；无操作重放仍要求提供格式有效的 controlId。 */
public record HarnessJobCancelDTO(String controlId) {}
