package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.UUID;

public record ChatSpaceScheduleTargetDTO(
    ScheduleTargetType type,
    @Nullable UUID threadId,
    @Nullable UUID groupId,
    @Nullable UUID environmentId,
    @Nullable String cwd,
    @Nullable WorkspaceMode workspaceMode) {}
