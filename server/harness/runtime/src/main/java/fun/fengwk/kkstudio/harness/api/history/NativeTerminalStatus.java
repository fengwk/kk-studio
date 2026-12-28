package fun.fengwk.kkstudio.harness.api.history;

/** 未开启任何模型回合的原生执行终止结论，与 local_execution.terminal_status 取值一致。 */
public enum NativeTerminalStatus {
  SUCCEEDED,
  FAILED,
  CANCELLED
}
