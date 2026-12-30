package fun.fengwk.kkstudio.studio.schedule;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

/** {@code schedule_run} 一次触发的派发记录；{@code startedAt} 是开始处理触发的时刻，不是模型开始时刻。 */
public record ScheduleRun(
    Long id,
    Instant scheduledAt,
    @Nullable Instant startedAt,
    Long actorUserId,
    ScheduleRunOutcome outcome,
    @Nullable String reason,
    @Nullable Long outputThreadId) {}
