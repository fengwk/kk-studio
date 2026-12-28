package fun.fengwk.kkstudio.chatspace.schedule;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

/** {@code chat_space_schedule} 持久化定义的领域读模型与写入模型，不承载 HTTP DTO。 */
public record ScheduleDefinition(
    UUID id,
    UUID chatSpaceId,
    String title,
    String message,
    boolean enabled,
    ScheduleTrigger trigger,
    String timeZone,
    UUID ownerUserId,
    UUID agentId,
    ScheduleTarget target,
    @Nullable Instant nextDueAt,
    long version) {}
