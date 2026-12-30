package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;
import java.util.UUID;

/** A stop scoped to the actor and turn that owns the execution. */
public record TurnStopCommand(
    Long threadId, Long actorId, Long controlId, UUID stopRequestId, long expectedVersion) {

  public TurnStopCommand {
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    if (actorId != null && actorId <= 0) {
      throw new IllegalArgumentException("actorId must be positive");
    }
    if (controlId != null && controlId <= 0) {
      throw new IllegalArgumentException("controlId must be positive");
    }
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(controlId, "controlId");
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    if (expectedVersion < 0) {
      throw new IllegalArgumentException("expectedVersion must not be negative");
    }
  }
}
