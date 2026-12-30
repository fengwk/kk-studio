package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;

public record ChatSpaceScheduleTargetDTO(
    ScheduleTargetType type,
    @Nullable Long spaceId,
    @Nullable Long threadId,
    @Nullable Long groupId,
    @Nullable Long environmentId,
    @Nullable String cwd,
    @Nullable WorkspaceMode workspaceMode) {}
