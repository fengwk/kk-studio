package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

public record ChatSpaceScheduleDTO(
    Long id,
    @Nullable Long chatSpaceId,
    String title,
    String message,
    boolean enabled,
    ScheduleTriggerDTO trigger,
    String timeZone,
    Long ownerUserId,
    Long agentId,
    ChatSpaceScheduleTargetDTO target,
    @Nullable Instant nextDueAt,
    long version) {}
