package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 未开启任何模型回合的原生执行终止事实：独立闭合启动事实，不伪造 TURN_END 或空助手消息。
 *
 * <p>{@code status} 与原生执行的逻辑终态一致；{@code FAILED} 必须携带非空 {@code error}，其余状态不携带错误。原生已接收但未得到模型回复的输入以
 * {@code unansweredInput} 原样保留，不丢弃也不打开伪回合。
 */
public record NativeTerminalPayload(
    TurnIdentity identity,
    UUID ownerThreadId,
    String status,
    @Nullable AssistantError error,
    List<AgentMessage> unansweredInput)
    implements EntryPayload, IdentityPayload {

  public NativeTerminalPayload(
      TurnIdentity identity, UUID ownerThreadId, String status, @Nullable AssistantError error) {
    this(identity, ownerThreadId, status, error, List.of());
  }

  public NativeTerminalPayload {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(ownerThreadId, "ownerThreadId");
    Objects.requireNonNull(status, "status");
    if (!status.equals("SUCCEEDED") && !status.equals("FAILED") && !status.equals("CANCELLED")) {
      throw new IllegalArgumentException("invalid native terminal status: " + status);
    }
    if (status.equals("FAILED") != (error != null)) {
      throw new IllegalArgumentException(
          "FAILED native terminal requires error and other statuses forbid it");
    }
    Objects.requireNonNull(unansweredInput, "unansweredInput");
    unansweredInput = List.copyOf(unansweredInput);
    if (unansweredInput.stream()
        .anyMatch(message -> message == null || message.role() != AgentMessageRole.USER)) {
      throw new IllegalArgumentException("unanswered native input must be USER messages");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.NATIVE_TERMINAL;
  }
}
