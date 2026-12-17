package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * durable 会话消息。
 *
 * <p>系统指令由每次请求的 systemInstruction 承载，消息角色只有 USER / ASSISTANT / TOOL。USER 消息不携带 metadata，且只允许携带私有
 * {@code injectedContext}；ASSISTANT 消息必须携带 {@link AssistantMessageMetadata} 且不能携带 tool result
 * metadata，原生 CLI {@link NativeToolCall} 与 Harness tool call 分开记录。assistant tool call id 必须唯一，以保证
 * callIndex/prefix 校验的确定性。TOOL 消息必须携带 {@link ToolResultMetadata} 且不能携带 assistant metadata，且唯一的
 * {@link ToolResultMessageContent#toolCallId()} 必须与 metadata 匹配。Fork 中 {@code localHistory}
 * 只保存共享摘要，替代原始 Local 记录。
 */
public record MessagePayload(
    AgentMessage message,
    AssistantMessageMetadata assistantMetadata,
    ToolResultMetadata toolResultMetadata,
    String injectedContext,
    List<NativeToolCall> nativeToolCalls,
    LocalHistorySummary localHistory)
    implements EntryPayload {

  /** A message without Local execution data. */
  public MessagePayload(
      AgentMessage message,
      AssistantMessageMetadata assistantMetadata,
      ToolResultMetadata toolResultMetadata) {
    this(message, assistantMetadata, toolResultMetadata, null, List.of(), null);
  }

  public MessagePayload(
      AgentMessage message,
      AssistantMessageMetadata assistantMetadata,
      ToolResultMetadata toolResultMetadata,
      String injectedContext,
      List<NativeToolCall> nativeToolCalls) {
    this(message, assistantMetadata, toolResultMetadata, injectedContext, nativeToolCalls, null);
  }

  public MessagePayload {
    message = Objects.requireNonNull(message, "message");
    nativeToolCalls = List.copyOf(Objects.requireNonNull(nativeToolCalls, "nativeToolCalls"));
    if (injectedContext != null && injectedContext.isBlank()) {
      throw new IllegalArgumentException("injectedContext must be non-blank");
    }
    if (localHistory != null
        && (injectedContext != null
            || !nativeToolCalls.isEmpty()
            || (localHistory.sharedContextInjected()
                ? message.role() != AgentMessageRole.USER
                : message.role() != AgentMessageRole.ASSISTANT))) {
      throw new IllegalArgumentException(
          "Invalid Local history summary for message role or source");
    }
    switch (message.role()) {
      case USER -> {
        if (assistantMetadata != null || toolResultMetadata != null || !nativeToolCalls.isEmpty()) {
          throw new IllegalArgumentException(
              "user messages must not carry assistant metadata, tool result metadata, or native tool calls");
        }
      }
      case ASSISTANT -> {
        if (assistantMetadata == null || toolResultMetadata != null || injectedContext != null) {
          throw new IllegalArgumentException(
              "assistant messages require assistantMetadata and must not carry tool result metadata or injectedContext");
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
        if (toolResultMetadata == null
            || assistantMetadata != null
            || injectedContext != null
            || !nativeToolCalls.isEmpty()) {
          throw new IllegalArgumentException(
              "tool messages require toolResultMetadata and must not carry assistant metadata, injectedContext, or native tool calls");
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
