package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.Objects;

/** 业务扩展注入的对话消息 Entry：冻结的 {@link AgentMessage}（USER）保持 model-visible。 */
public record CustomMessagePayload(AgentMessage message) implements EntryPayload {

  public CustomMessagePayload {
    message = Objects.requireNonNull(message, "message");
    if (message.role() != AgentMessageRole.USER) {
      throw new IllegalArgumentException("custom message role must be USER");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.CUSTOM_MESSAGE;
  }
}
