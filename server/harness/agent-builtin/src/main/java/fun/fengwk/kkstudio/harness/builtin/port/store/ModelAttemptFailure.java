package fun.fengwk.kkstudio.harness.builtin.port.store;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;

import java.time.Instant;
import java.util.Objects;

/**
 * 一次已失败 Model attempt 的不可变审计事实（普通重试、组降级或组耗尽时记录）。
 *
 * <p>failed attempts 记录真实失败 attempt；普通重试要求 {@link
 * ModelInvocationError#retryCandidate()}，组推进与组耗尽可追加非候选失败， 但均由 Invocation transition 限定。{@code
 * CONTEXT_LIMIT} 与 {@code CANCELLED} 拒绝进入。审计不投影为发给模型的 Provider 消息。
 */
public record ModelAttemptFailure(
    int attempt,
    long sequence,
    String text,
    String thinking,
    ModelSelection model,
    Instant requestedAt,
    ModelInvocationError error,
    Instant failedAt,
    Instant retryAt) {

  public ModelAttemptFailure {
    if (attempt <= 0) {
      throw new IllegalArgumentException("attempt must be positive");
    }
    if (sequence < 0) {
      throw new IllegalArgumentException("sequence must not be negative");
    }
    text = Objects.requireNonNull(text, "text");
    thinking = Objects.requireNonNull(thinking, "thinking");
    model = Objects.requireNonNull(model, "model");
    error = Objects.requireNonNull(error, "error");
    if (error.kind() == ProviderErrorKind.CANCELLED
        || error.kind() == ProviderErrorKind.CONTEXT_LIMIT) {
      throw new IllegalArgumentException(
          "cancelled or context-limit attempts are not model fallback audit failures");
    }
    if (requestedAt != null) {
      requestedAt = MillisecondTime.requireMillisecondPrecision(requestedAt, "requestedAt");
    }
    failedAt = MillisecondTime.requireMillisecondPrecision(failedAt, "failedAt");
    retryAt = MillisecondTime.requireMillisecondPrecision(retryAt, "retryAt");
    if (retryAt.isBefore(failedAt)) {
      throw new IllegalArgumentException("retryAt must not precede failedAt");
    }
  }
}
