package fun.fengwk.kkstudio.platform.environment.registry;

/** Environment 运维事件的封闭类型集合；取值与 registry 追加事件时的 wire 值一致。 */
public enum EnvironmentEventType {
  CONNECTING,
  READY,
  DISCONNECTED,
  UPDATE_FAILED
}
