package fun.fengwk.kkstudio.web.environment.cluster;

import java.util.UUID;

/** Environment owner 内部 HTTP 路径契约。 */
public final class EnvironmentInternalPaths {

  /** Environment owner 单跳的内部 runtime/update 前缀。 */
  public static final String PREFIX = "/internal/platform/environments";

  private EnvironmentInternalPaths() {}

  /** owner 返回当前运行快照的内部路径。 */
  public static String runtimePath(UUID environmentId) {
    return PREFIX + "/" + environmentId + "/runtime";
  }

  /** owner 发起受管更新并返回当前运行快照的内部路径。 */
  public static String updatePath(UUID environmentId) {
    return PREFIX + "/" + environmentId + "/update-daemon";
  }
}
