package fun.fengwk.kkstudio.harness.api.job;

/** 后台任务的类型。 */
public enum JobKind {
  /** 委派给子 Agent 的任务。 */
  SUBAGENT,
  /** 后台命令。 */
  SHELL,
  /** 本机程序报告的其他后台任务。 */
  OTHER
}
