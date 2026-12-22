package fun.fengwk.kkstudio.harness.api.job;

/** 首次取消意图，持久化后不可改写。 */
public enum ShellJobCancelReason {
  USER,
  MODEL,
  OWNER_STOPPED,
  ACCESS_REVOKED
}
