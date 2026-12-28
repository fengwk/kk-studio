package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;

import java.util.Objects;
import java.util.UUID;

/** Authorized user input; the two intents never fall back to each other. */
public sealed interface TurnCommand {
  UUID threadId();

  UUID actorId();

  UUID idempotencyKey();

  AgentMessage message();

  record Start(
      UUID threadId,
      UUID actorId,
      UUID idempotencyKey,
      UUID expectedHeadEntryId,
      ExecutionSelection modelOverride,
      AgentMessage message,
      TurnIdentity.AgentRef agent,
      TurnIdentity.Placement placement,
      UUID spaceId,
      String preparationJson)
      implements TurnCommand {

    public Start {
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(idempotencyKey, "idempotencyKey");
      Objects.requireNonNull(expectedHeadEntryId, "expectedHeadEntryId");
      Objects.requireNonNull(message, "message");
      Objects.requireNonNull(agent, "agent");
      Objects.requireNonNull(spaceId, "spaceId");
    }

    public Start(
        UUID threadId,
        UUID actorId,
        UUID idempotencyKey,
        UUID expectedHeadEntryId,
        ExecutionSelection modelOverride,
        AgentMessage message,
        TurnIdentity.AgentRef agent,
        TurnIdentity.Placement placement,
        UUID spaceId) {
      this(
          threadId,
          actorId,
          idempotencyKey,
          expectedHeadEntryId,
          modelOverride,
          message,
          agent,
          placement,
          spaceId,
          null);
    }
  }

  record Append(
      UUID threadId, UUID actorId, UUID idempotencyKey, UUID controlId, AgentMessage message)
      implements TurnCommand {

    public Append {
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(idempotencyKey, "idempotencyKey");
      Objects.requireNonNull(controlId, "controlId");
      Objects.requireNonNull(message, "message");
    }
  }
}
