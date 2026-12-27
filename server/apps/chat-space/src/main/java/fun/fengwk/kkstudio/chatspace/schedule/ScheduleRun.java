package fun.fengwk.kkstudio.chatspace.schedule;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

/** {@code chat_space_schedule_run} 一次触发的派发记录；{@code startedAt} 是开始处理触发的时刻，不是模型开始时刻。 */
public record ScheduleRun(
    UUID id,
    Instant scheduledAt,
    @Nullable Instant startedAt,
    UUID actorUserId,
    ScheduleRunOutcome outcome,
    @Nullable String reason,
    @Nullable UUID outputThreadId) {}
