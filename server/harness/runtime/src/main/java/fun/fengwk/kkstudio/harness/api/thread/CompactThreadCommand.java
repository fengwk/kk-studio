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
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(controlId, "controlId");
      Objects.requireNonNull(authorizedTarget, "authorizedTarget");
    }
  }
}
