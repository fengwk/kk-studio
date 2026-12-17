package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

public record ChatSpaceScheduleRunDTO(
    UUID id,
    Instant scheduledAt,
    @Nullable Instant startedAt,
    String timeZone,
    UUID actorUserId,
    Result result,
    @Nullable String reason,
    @Nullable UUID outputThreadId) {
  public enum Result {
    SUBMITTED,
    SKIPPED,
    NOT_SUBMITTED
  }
}
