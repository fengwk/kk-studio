package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;
import java.util.UUID;

/** A stop scoped to the actor and turn that owns the execution. */
public record TurnStopCommand(
    UUID threadId, UUID actorId, UUID controlId, UUID stopRequestId, long expectedVersion) {

  public TurnStopCommand {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(controlId, "controlId");
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    if (expectedVersion < 0) {
      throw new IllegalArgumentException("expectedVersion must not be negative");
    }
  }
}
