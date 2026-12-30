package fun.fengwk.kkstudio.harness.spi.work;

/** 一次 Work 处理调用的最小 typed 结果（如 Driver Work 或 Tool Work）。 */
public enum ProcessResult {
  /** 本地 execution 已在 Gateway 成功启动并开始运行。 */
  STARTED,

  /** 本次处理结束，不保证调用已到终态或对应 Work 已完成。例如工具可能仍在等待审批，或已恢复为 READY 并立即重排。 */
  TERMINATED,

  /** 本次处理未留下活跃本地 execution，Work 已按延迟重排以继续重试。 */
  RESCHEDULED,

  /** 当前处理不持有可继续执行的 Claim，后续不得据此推进。 */
  LOST_OWNERSHIP
}
