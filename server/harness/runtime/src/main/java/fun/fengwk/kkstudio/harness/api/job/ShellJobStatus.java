package fun.fengwk.kkstudio.harness.api.job;

/** 后台 shell 的持久状态；停止意图与执行状态正交。 */
public enum ShellJobStatus {
  READY,
  RUNNING,
  SUCCEEDED,
  FAILED,
  TIMED_OUT,
  CANCELLED,
  UNKNOWN;

  public boolean terminal() {
    return this != READY && this != RUNNING;
  }

  public boolean canTransitionTo(ShellJobStatus next) {
    return this == next
        || (this == READY && (next == RUNNING || next == CANCELLED || next == TIMED_OUT))
        || (this == RUNNING && (next.terminal() || next == READY));
  }
}
