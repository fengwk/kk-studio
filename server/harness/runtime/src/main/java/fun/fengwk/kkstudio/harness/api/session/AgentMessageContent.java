package fun.fengwk.kkstudio.harness.api.session;

/**
 * AgentMessage 的有序内容块；assistant 块可携带对应 Provider 的原生字段。
 *
 * <p>durable 类型（可持久化/编解码）：text / thinking / redacted_thinking / json / tool_call / tool_result /
 * provider_native / resource / temp_file。请求中的 attachment 与 temp_attachment 仅携带待解析的引用，不能直接写入历史。
 */
public sealed interface AgentMessageContent
    permits TextMessageContent,
        NativeAssistantBlockContent,
        ThinkingMessageContent,
        RedactedThinkingMessageContent,
        JsonMessageContent,
        ToolCallMessageContent,
        ToolResultMessageContent,
        ResourceMessageContent,
        TempFileMessageContent,
        TempReceiptMessageContent,
        AttachmentMessageContent {}
