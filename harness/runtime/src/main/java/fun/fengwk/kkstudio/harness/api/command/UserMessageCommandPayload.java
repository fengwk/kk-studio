package fun.fengwk.kkstudio.harness.api.command;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.Objects;
import java.util.UUID;

/** 携带一条标准 USER AgentMessage 的 typed USER_MESSAGE payload。 */
public record UserMessageCommandPayload(
    AgentMessage message, TurnIdentity identity, UUID appendToTurnId, TurnIdentity dispatchIdentity)
    implements ThreadCommandPayload {

  public UserMessageCommandPayload(AgentMessage message) {
    this(message, null, null);
  }

  public UserMessageCommandPayload(
      AgentMessage message, TurnIdentity identity, UUID appendToTurnId) {
    this(message, identity, appendToTurnId, null);
  }

  public UserMessageCommandPayload {
    message = Objects.requireNonNull(message, "message");
    if (appendToTurnId != null && identity == null) {
      throw new IllegalArgumentException("append requires a frozen execution identity");
    }
    if (message.role() != AgentMessageRole.USER) {
      throw new IllegalArgumentException("USER_MESSAGE requires a USER AgentMessage");
    }
  }

  @Override
  public ThreadCommandType type() {
    return ThreadCommandType.USER_MESSAGE;
  }
}
