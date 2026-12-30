package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunOutcome;

import java.time.Instant;

public record ChatSpaceScheduleRunDTO(
    Long id,
    Instant scheduledAt,
    @Nullable Instant startedAt,
    Long actorUserId,
    ScheduleRunOutcome result,
    @Nullable String reason,
    @Nullable Long outputThreadId) {}
