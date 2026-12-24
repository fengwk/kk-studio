package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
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
      UUID agentId,
      ExecutionSelection modelOverride,
      AgentMessage message,
      TurnIdentity.AgentRef agent,
      TurnIdentity.Placement placement,
      String authorizationSource,
      String preparationJson)
      implements TurnCommand {

    public Start {
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(idempotencyKey, "idempotencyKey");
      Objects.requireNonNull(expectedHeadEntryId, "expectedHeadEntryId");
      Objects.requireNonNull(agentId, "agentId");
      Objects.requireNonNull(message, "message");
      Objects.requireNonNull(agent, "agent");
      Objects.requireNonNull(authorizationSource, "authorizationSource");
      if (!agentId.equals(agent.agentId())) {
        throw new IllegalArgumentException("agent reference does not match the selected agentId");
      }
    }

    public Start(
        UUID threadId,
        UUID actorId,
        UUID idempotencyKey,
        UUID expectedHeadEntryId,
        UUID agentId,
        ExecutionSelection modelOverride,
        AgentMessage message,
        TurnIdentity.AgentRef agent,
        TurnIdentity.Placement placement,
        String authorizationSource) {
      this(
          threadId,
          actorId,
          idempotencyKey,
          expectedHeadEntryId,
          agentId,
          modelOverride,
          message,
          agent,
          placement,
          authorizationSource,
          null);
    }
  }

  record Append(UUID threadId, UUID actorId, UUID idempotencyKey, UUID turnId, AgentMessage message)
      implements TurnCommand {

    public Append {
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(actorId, "actorId");
      Objects.requireNonNull(idempotencyKey, "idempotencyKey");
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(message, "message");
    }
  }
}
