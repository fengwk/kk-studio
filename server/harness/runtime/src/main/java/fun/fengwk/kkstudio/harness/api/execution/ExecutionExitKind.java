package fun.fengwk.kkstudio.harness.api.execution;

/** 一次具体执行代次的种类。远端调用不是额外调度 activity，只是挂在本地 TOOL/DRIVER/LOCAL_EXECUTION 代次上的独立事实。 */
public enum ExecutionExitKind {
  /** Studio 发起的一次 Driver body。 */
  DRIVER,
  /** Studio 发起的一次 Tool body。 */
  TOOL,
  /** 一次实际 transport invocation；父执行可以是本地 TOOL、DRIVER 或 LOCAL_EXECUTION 代次。 */
  REMOTE,
  /** The Daemon-supervised native process scope of a Local execution, independent of its Worker. */
  LOCAL_EXECUTION,
  /** Daemon-supervised background shell invocation, independent of its Worker. */
  JOB;

  /** 是否由 Studio 之外的一方执行：REMOTE、LOCAL_EXECUTION 与 JOB 的退出由远端确认，没有本地物理生命周期。 */
  public boolean external() {
    return this == REMOTE || this == LOCAL_EXECUTION || this == JOB;
  }
}
