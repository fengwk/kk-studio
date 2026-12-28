package fun.fengwk.kkstudio.chatspace.schedule;

/** 单次触发派发结局：只描述派发结果，不是 Agent 执行状态。 */
public enum ScheduleRunOutcome {
  SUBMITTED,
  SKIPPED,
  NOT_SUBMITTED
}
