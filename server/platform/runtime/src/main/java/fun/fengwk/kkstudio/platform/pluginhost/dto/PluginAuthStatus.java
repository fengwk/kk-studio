package fun.fengwk.kkstudio.platform.pluginhost.dto;

/** Only the status of the requested attempt, never a projection of a different credential. */
public enum PluginAuthStatus {
  PENDING,
  PROCESSING,
  SUCCEEDED,
  FAILED,
  UNCERTAIN,
  INACTIVE
}
