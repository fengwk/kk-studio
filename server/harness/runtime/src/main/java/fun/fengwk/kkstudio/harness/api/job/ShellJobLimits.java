package fun.fengwk.kkstudio.harness.api.job;

/** 后台任务登记限额；不替代 Daemon 自己的调用准入。 */
public final class ShellJobLimits {
  public static final int PER_THREAD = 16;

  /** Daemon 默认共有 64 个调用名额；后台占用目标不超过一半，为前台留出余量。环境计数不加锁，允许并发登记短暂超额。 */
  public static final int PER_ENVIRONMENT = 32;

  private ShellJobLimits() {}

  public enum Admission {
    ACCEPTED,
    THREAD_LIMIT,
    ENVIRONMENT_LIMIT
  }
}
