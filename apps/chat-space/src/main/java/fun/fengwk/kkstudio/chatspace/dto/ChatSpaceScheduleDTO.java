package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

public record ChatSpaceScheduleDTO(
    UUID id,
    UUID chatSpaceId,
    String title,
    String message,
    boolean enabled,
    ScheduleTriggerDTO trigger,
    String timeZone,
    UUID ownerUserId,
    UUID agentId,
    ChatSpaceScheduleTargetDTO target,
    @Nullable Instant nextDueAt,
    long version) {}
