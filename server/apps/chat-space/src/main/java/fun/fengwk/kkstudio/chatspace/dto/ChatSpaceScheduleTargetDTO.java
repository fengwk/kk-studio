package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

public record ChatSpaceScheduleTargetDTO(
    ScheduleTargetType type,
    @Nullable Long threadId,
    @Nullable Long groupId,
    @Nullable Long environmentId,
    @Nullable String cwd,
    @Nullable WorkspaceMode workspaceMode) {}
