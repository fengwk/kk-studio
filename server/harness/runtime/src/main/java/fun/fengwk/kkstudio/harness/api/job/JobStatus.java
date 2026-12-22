package fun.fengwk.kkstudio.harness.api.job;

/** 后台任务的状态。 */
public enum JobStatus {
  RUNNING,
  /** 已请求停止，尚未得到终态。 */
  STOPPING,
  COMPLETED,
  FAILED,
  TIMED_OUT,
  CANCELLED,
  /** 执行方无法给出结果。 */
  UNKNOWN;

  /** 该状态是否为终态。 */
  public boolean isTerminal() {
    return this != RUNNING && this != STOPPING;
  }
}
