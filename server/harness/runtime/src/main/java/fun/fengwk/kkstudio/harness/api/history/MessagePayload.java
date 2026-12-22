package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/** Immutable durable USER, ASSISTANT or TOOL message. */
public record MessagePayload(
    AgentMessage message,
    AssistantMessageMetadata assistantMetadata,
    ToolResultMetadata toolResultMetadata)
    implements EntryPayload {
  public MessagePayload {
    message = Objects.requireNonNull(message, "message");
    switch (message.role()) {
      case USER -> {
        if (assistantMetadata != null || toolResultMetadata != null) {
          throw new IllegalArgumentException(
              "user messages must not carry assistant metadata, tool result metadata");
        }
      }
      case ASSISTANT -> {
        if (assistantMetadata == null || toolResultMetadata != null) {
          throw new IllegalArgumentException(
              "assistant messages require assistantMetadata and must not carry tool result metadata");
        }
        Set<String> toolCallIds = new HashSet<>();
        for (AgentMessageContent content : message.contents()) {
          if (content instanceof ToolCallMessageContent call
              && !toolCallIds.add(call.toolCallId())) {
            throw new IllegalArgumentException("assistant tool call ids must be unique");
          }
        }
      }
      case TOOL -> {
        if (toolResultMetadata == null || assistantMetadata != null) {
          throw new IllegalArgumentException(
              "tool messages require toolResultMetadata and must not carry assistant metadata");
        }
        ToolResultMessageContent result = (ToolResultMessageContent) message.contents().get(0);
        if (!result.toolCallId().equals(toolResultMetadata.toolCallId())) {
          throw new IllegalArgumentException(
              "tool result toolCallId must match toolResultMetadata.toolCallId");
        }
      }
    }
  }

  @Override
  public EntryType type() {
    return EntryType.MESSAGE;
  }
}
