package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Assistant-side 失败或取消屏障的 durable 错误快照：stable error code、message 与可选 Provider 诊断。
 *
 * <p>{@code code} 匹配 {@code [A-Z][A-Z0-9_]*} 且不超过 {@value #CODE_MAX_LENGTH} 字符；{@code message}
 * 非全空白且原样保留完整错误正文（含换行与首尾空白）。 除了模型/压缩失败，本类型也承载 {@link #CANCELLED_CODE} 停止屏障与确定性拒绝屏障；ASSISTANT_ERROR
 * Entry 本身不进入本分支 Provider 上下文，但其 message 会被 Join 投影汇总进子任务错误报告。重试生命周期属于对应的 Driver 私有执行。
 */
public record AssistantError(String code, String message, ModelFailureMetadata metadata) {

  /** Stop 或取消屏障写入时使用的稳定 error code。 */
  public static final String CANCELLED_CODE = "CANCELLED";

  private static final Pattern CODE_PATTERN = Pattern.compile("[A-Z][A-Z0-9_]*");

  public static final int CODE_MAX_LENGTH = 64;

  public AssistantError {
    code = requireErrorCode(code);
    message = requireMessage(message);
  }

  public AssistantError(String code, String message) {
    this(code, message, null);
  }

  private static String requireErrorCode(String value) {
    Objects.requireNonNull(value, "code");
    if (!CODE_PATTERN.matcher(value).matches()) {
      throw new IllegalArgumentException("code must match [A-Z][A-Z0-9_]*");
    }
    if (value.length() > CODE_MAX_LENGTH) {
      throw new IllegalArgumentException("code must be <= " + CODE_MAX_LENGTH + " characters");
    }
    return value;
  }

  private static String requireMessage(String value) {
    Objects.requireNonNull(value, "message");
    if (value.isBlank()) {
      throw new IllegalArgumentException("message must not be blank");
    }
    return value;
  }
}
