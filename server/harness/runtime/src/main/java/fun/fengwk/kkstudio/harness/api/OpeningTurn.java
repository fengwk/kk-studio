package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;

import java.util.Objects;
import java.util.UUID;

/** Authorized input for an execution root that does not yet have a client-visible head. */
public record OpeningTurn(
    UUID actorId,
    UUID idempotencyKey,
    ExecutionSelection modelOverride,
    AgentMessage message,
    TurnIdentity.AgentRef agent,
    TurnIdentity.Placement placement,
    String authorizationSource,
    String preparationJson) {
  public OpeningTurn {
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    Objects.requireNonNull(message, "message");
    Objects.requireNonNull(agent, "agent");
    Objects.requireNonNull(authorizationSource, "authorizationSource");
  }

  public OpeningTurn(
      UUID actorId,
      UUID idempotencyKey,
      ExecutionSelection modelOverride,
      AgentMessage message,
      TurnIdentity.AgentRef agent,
      TurnIdentity.Placement placement,
      String authorizationSource) {
    this(
        actorId,
        idempotencyKey,
        modelOverride,
        message,
        agent,
        placement,
        authorizationSource,
        null);
  }

  public TurnCommand.Start at(UUID threadId, UUID headEntryId) {
    return new TurnCommand.Start(
        threadId,
        actorId,
        idempotencyKey,
        headEntryId,
        agent.agentId(),
        modelOverride,
        message,
        agent,
        placement,
        authorizationSource,
        preparationJson);
  }
}
