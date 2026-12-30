package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

public record ScheduleDTO(
    Long id,
    @Nullable Long spaceId,
    String title,
    String message,
    boolean enabled,
    ScheduleTriggerDTO trigger,
    String timeZone,
    Long ownerUserId,
    Long agentId,
    ScheduleTargetDTO target,
    @Nullable Instant nextDueAt,
    long version) {}
