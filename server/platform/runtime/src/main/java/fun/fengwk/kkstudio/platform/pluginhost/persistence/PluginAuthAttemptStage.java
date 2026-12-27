package fun.fengwk.kkstudio.platform.pluginhost.persistence;

/** 交互认证尝试的一次性阶段：公开挑战待认领，或已被一次性认领待消费。 */
public enum PluginAuthAttemptStage {
  CHALLENGE,
  CLAIMED
}
