package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceScheduleTargetDTO(
    Type type,
    @Nullable UUID threadId,
    @Nullable UUID groupId,
    @Nullable UUID environmentId,
    @Nullable String cwd) {
  public enum Type {
    NEW_SESSION,
    CONTINUE,
    BRANCH
  }
}
