package fun.fengwk.kkstudio.harness.environment.capability;

import java.time.Duration;

/** Shell 执行的默认时长与上限。Daemon（Go）使用同一上限，修改时两边要一起改。 */
public final class ShellTimeouts {

  public static final Duration FOREGROUND_DEFAULT = Duration.ofSeconds(120);
  public static final Duration BACKGROUND_DEFAULT = Duration.ofSeconds(1800);
  public static final Duration MAX = Duration.ofSeconds(86400);

  private ShellTimeouts() {}
}
