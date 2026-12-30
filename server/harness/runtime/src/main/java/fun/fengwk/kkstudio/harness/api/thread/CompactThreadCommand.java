package fun.fengwk.kkstudio.harness.api.thread;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.AgentRef;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;

import java.util.Objects;

/** A manual compaction intent with the qualification checked by the calling platform. */
public sealed interface CompactThreadCommand
    permits CompactThreadCommand.Idle, CompactThreadCommand.Active {
  Long threadId();

  record Idle(
      Long threadId,
      Long actorId,
      Long expectedHeadEntryId,
      AgentRef agent,
      Placement placement,
      Long spaceId,
      String preparationJson)
      implements CompactThreadCommand {
    public Idle {
      if (threadId != null && threadId <= 0) {
        throw new IllegalArgumentException("threadId must be positive");
      }
      if (actorId != null && actorId <= 0) {
        throw new IllegalArgumentException("actorId must be positive");
      }
      if (expectedHeadEntryId != null && expectedHeadEntryId <= 0) {
        throw new IllegalArgumentException("expectedHeadEntryId must be positive");
      }
      if (spaceId != null && spaceId <= 0) {
        throw new IllegalArgumentException("spaceId must be positive");
      }
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(expectedHeadEntryId, "expectedHeadEntryId");
      Objects.requireNonNull(agent, "agent");
      Objects.requireNonNull(spaceId, "spaceId");
    }
  }

  record Active(Long threadId, Long actorId, Long controlId, TurnIdentity authorizedTarget)
      implements CompactThreadCommand {
    public Active {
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
      Objects.requireNonNull(authorizedTarget, "authorizedTarget");
    }
  }
}
