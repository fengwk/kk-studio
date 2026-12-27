package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunOutcome;

import java.time.Instant;
import java.util.UUID;

public record ChatSpaceScheduleRunDTO(
    UUID id,
    Instant scheduledAt,
    @Nullable Instant startedAt,
    UUID actorUserId,
    ScheduleRunOutcome result,
    @Nullable String reason,
    @Nullable UUID outputThreadId) {}
