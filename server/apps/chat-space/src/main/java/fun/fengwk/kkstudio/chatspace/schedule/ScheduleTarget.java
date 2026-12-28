package fun.fengwk.kkstudio.chatspace.schedule;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.UUID;

/** 排期目标定义；形状合法性由目标解析在持锁接纳时校验。 */
public record ScheduleTarget(
    @Nullable ScheduleTargetType type,
    @Nullable UUID threadId,
    @Nullable UUID groupId,
    @Nullable UUID environmentId,
    @Nullable String cwd,
    @Nullable WorkspaceMode workspaceMode) {}
