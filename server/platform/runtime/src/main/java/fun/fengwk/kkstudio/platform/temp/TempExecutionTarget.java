package fun.fengwk.kkstudio.platform.temp;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** 发布执行临时文件所需的已授权目标：发起人、空间、会话位置与工作目录。 */
public record TempExecutionTarget(
    UUID actor, UUID space, @Nullable UUID session, UUID environment, String cwd) {}
