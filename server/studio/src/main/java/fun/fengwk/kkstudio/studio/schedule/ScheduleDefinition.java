package fun.fengwk.kkstudio.studio.schedule;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

/** {@code schedule} 持久化定义的领域读模型与写入模型，不承载 HTTP DTO。 */
public record ScheduleDefinition(
    Long id,
    @Nullable Long chatSpaceId,
    String title,
    String message,
    boolean enabled,
    ScheduleTrigger trigger,
    String timeZone,
    Long ownerUserId,
    Long agentId,
    ScheduleTarget target,
    @Nullable Instant nextDueAt,
    long version) {}
