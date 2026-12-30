package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

public record ChatSpaceSchedulePatchDTO(
    String expectedVersion,
    @Nullable String title,
    @Nullable String message,
    @Nullable Boolean enabled,
    @Nullable ScheduleTriggerDTO trigger,
    @Nullable String timeZone,
    @Nullable Long agentId,
    @Nullable ChatSpaceScheduleTargetDTO target) {}
