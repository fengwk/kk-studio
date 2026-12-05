package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceSchedulePatchDTO(
    String expectedVersion,
    @Nullable String title,
    @Nullable String message,
    @Nullable Boolean enabled,
    @Nullable ScheduleTriggerDTO trigger,
    @Nullable String timeZone,
    @Nullable UUID agentId,
    @Nullable ChatSpaceScheduleTargetDTO target) {}
