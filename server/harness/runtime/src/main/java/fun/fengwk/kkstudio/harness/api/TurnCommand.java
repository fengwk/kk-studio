package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;

import java.util.Objects;
import java.util.UUID;

/** Authorized user input; the two intents never fall back to each other. */
public sealed interface TurnCommand {
  Long threadId();

  Long actorId();

  UUID idempotencyKey();

  AgentMessage message();

  CommandKeyKind keyKind();

  record Start(
      Long threadId,
      Long actorId,
      UUID idempotencyKey,
      Long expectedHeadEntryId,
      ExecutionSelection modelOverride,
      AgentMessage message,
      TurnIdentity.AgentRef agent,
      TurnIdentity.Placement placement,
      Long spaceId,
      String preparationJson,
      CommandKeyKind keyKind)
      implements TurnCommand {

    public Start {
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
      Objects.requireNonNull(idempotencyKey, "idempotencyKey");
      Objects.requireNonNull(keyKind, "keyKind");
      Objects.requireNonNull(expectedHeadEntryId, "expectedHeadEntryId");
      Objects.requireNonNull(message, "message");
      Objects.requireNonNull(agent, "agent");
      Objects.requireNonNull(spaceId, "spaceId");
    }

    public Start(
        Long threadId,
        Long actorId,
        UUID idempotencyKey,
        Long expectedHeadEntryId,
        ExecutionSelection modelOverride,
        AgentMessage message,
        TurnIdentity.AgentRef agent,
        TurnIdentity.Placement placement,
        Long spaceId,
        String preparationJson) {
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
          preparationJson,
          CommandKeyKind.EXTERNAL);
    }

    public Start(
        Long threadId,
        Long actorId,
        UUID idempotencyKey,
        Long expectedHeadEntryId,
        ExecutionSelection modelOverride,
        AgentMessage message,
        TurnIdentity.AgentRef agent,
        TurnIdentity.Placement placement,
        Long spaceId) {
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
      Long threadId,
      Long actorId,
      UUID idempotencyKey,
      Long controlId,
      AgentMessage message,
      CommandKeyKind keyKind)
      implements TurnCommand {

    public Append(
        Long threadId, Long actorId, UUID idempotencyKey, Long controlId, AgentMessage message) {
      this(threadId, actorId, idempotencyKey, controlId, message, CommandKeyKind.EXTERNAL);
    }

    public Append {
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
      Objects.requireNonNull(idempotencyKey, "idempotencyKey");
      Objects.requireNonNull(keyKind, "keyKind");
      Objects.requireNonNull(controlId, "controlId");
      Objects.requireNonNull(message, "message");
    }
  }
}
