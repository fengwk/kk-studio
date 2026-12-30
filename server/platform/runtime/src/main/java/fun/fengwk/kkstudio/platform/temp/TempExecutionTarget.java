package fun.fengwk.kkstudio.platform.temp;

import org.jspecify.annotations.Nullable;

/** 发布执行临时文件所需的已授权目标：发起人、空间、会话位置、公开根与目录。 */
public record TempExecutionTarget(
    Long actor,
    Long space,
    @Nullable Long session,
    @Nullable Long rootThread,
    Long environment,
    String cwd) {
  public TempExecutionTarget {
    if ((session == null) != (rootThread == null)) {
      throw new IllegalArgumentException(
          "Session and public root thread must be supplied together");
    }
  }
}
