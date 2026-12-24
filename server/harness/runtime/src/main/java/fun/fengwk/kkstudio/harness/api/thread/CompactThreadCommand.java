package fun.fengwk.kkstudio.harness.api.thread;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentRef;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;

import java.util.Objects;
import java.util.UUID;

/** A manual compaction intent with the qualification checked by the calling platform. */
public sealed interface CompactThreadCommand
    permits CompactThreadCommand.Idle, CompactThreadCommand.Active {
  UUID threadId();

  UUID actorId();

  record Idle(
      UUID threadId,
      UUID actorId,
      UUID expectedHeadEntryId,
      AgentRef agent,
      Placement placement,
      String authorizationSource,
      String preparationJson)
      implements CompactThreadCommand {
    public Idle {
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(expectedHeadEntryId, "expectedHeadEntryId");
      Objects.requireNonNull(agent, "agent");
      Objects.requireNonNull(authorizationSource, "authorizationSource");
    }
  }

  record Active(UUID threadId, UUID actorId, UUID turnId, TurnIdentity authorizedTarget)
      implements CompactThreadCommand {
    public Active {
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(authorizedTarget, "authorizedTarget");
    }
  }
}
