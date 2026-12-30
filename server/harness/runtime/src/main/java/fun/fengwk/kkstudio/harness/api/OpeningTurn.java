package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;

import java.util.Objects;
import java.util.UUID;

/** Authorized input for an execution root that does not yet have a client-visible head. */
public record OpeningTurn(
    Long actorId,
    UUID idempotencyKey,
    ExecutionSelection modelOverride,
    AgentMessage message,
    TurnIdentity.AgentRef agent,
    TurnIdentity.Placement placement,
    Long spaceId,
    String preparationJson,
    CommandKeyKind keyKind) {
  public OpeningTurn {
    if (actorId != null && actorId <= 0) {
      throw new IllegalArgumentException("actorId must be positive");
    }
    if (spaceId != null && spaceId <= 0) {
      throw new IllegalArgumentException("spaceId must be positive");
    }
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    Objects.requireNonNull(keyKind, "keyKind");
    Objects.requireNonNull(message, "message");
    Objects.requireNonNull(agent, "agent");
    Objects.requireNonNull(spaceId, "spaceId");
  }

  public OpeningTurn(
      Long actorId,
      UUID idempotencyKey,
      ExecutionSelection modelOverride,
      AgentMessage message,
      TurnIdentity.AgentRef agent,
      TurnIdentity.Placement placement,
      Long spaceId,
      String preparationJson) {
    this(
        actorId,
        idempotencyKey,
        modelOverride,
        message,
        agent,
        placement,
        spaceId,
        preparationJson,
        CommandKeyKind.EXTERNAL);
  }

  public OpeningTurn(
      Long actorId,
      UUID idempotencyKey,
      ExecutionSelection modelOverride,
      AgentMessage message,
      TurnIdentity.AgentRef agent,
      TurnIdentity.Placement placement,
      Long spaceId) {
    this(actorId, idempotencyKey, modelOverride, message, agent, placement, spaceId, null);
  }

  public TurnCommand.Start at(Long threadId, Long headEntryId) {
    return new TurnCommand.Start(
        threadId,
        actorId,
        idempotencyKey,
        headEntryId,
        modelOverride,
        message,
        agent,
        placement,
        spaceId,
        preparationJson,
        keyKind);
  }
}
