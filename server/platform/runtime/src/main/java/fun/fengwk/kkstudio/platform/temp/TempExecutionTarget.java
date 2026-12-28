package fun.fengwk.kkstudio.platform.temp;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** 发布执行临时文件所需的已授权目标：发起人、空间、会话位置、公开根与目录。 */
public record TempExecutionTarget(
    UUID actor,
    UUID space,
    @Nullable UUID session,
    @Nullable UUID rootThread,
    UUID environment,
    String cwd) {
  public TempExecutionTarget {
    if ((session == null) != (rootThread == null)) {
      throw new IllegalArgumentException(
          "Session and public root thread must be supplied together");
    }
  }
}
