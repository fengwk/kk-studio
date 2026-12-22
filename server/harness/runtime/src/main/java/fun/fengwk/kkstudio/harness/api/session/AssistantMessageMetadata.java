package fun.fengwk.kkstudio.harness.api.session;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.time.Instant;
import java.util.Objects;

/**
 * Assistant 完整响应在 Session 中持久化的不可变 Provider 元数据快照。
 *
 * <p>云端记录 Provider 的 stopReason 与非空 usage，费用按目录价计算；原生步骤记录 nativeStep，未知 usage 为空。
 *
 * <p>{@code decodeDurationMillis} 是 Harness 观测的流式生成计时（首个非空输出 delta 到成功回调观察时间的毫秒数），不是 Provider
 * 报告的事实：可选且可空，缺失或 null 表示无可信流计时（例如非流式响应或重试前的失败尝试）。
 */
public record AssistantMessageMetadata(
    GenerationStopReason stopReason,
    @Nullable ModelUsage usage,
    Long decodeDurationMillis,
    ModelSelection model,
    Instant requestedAt,
    String responseServiceTier,
    String effort,
    @Nullable NativeStepMetadata nativeStep) {

  public AssistantMessageMetadata {
    stopReason = Objects.requireNonNull(stopReason, "stopReason");
    if (usage == null && nativeStep == null) {
      throw new IllegalArgumentException("cloud assistant metadata requires usage");
    }
    if (decodeDurationMillis != null && decodeDurationMillis < 0) {
      throw new IllegalArgumentException("decodeDurationMillis must be null or non-negative");
    }
    if (responseServiceTier != null && responseServiceTier.isBlank()) {
      throw new IllegalArgumentException("responseServiceTier must be null or non-blank");
    }
  }

  public AssistantMessageMetadata(
      GenerationStopReason stopReason, ModelUsage usage, Long decodeDurationMillis) {
    this(stopReason, usage, decodeDurationMillis, null, null, null, null, null);
  }

  public AssistantMessageMetadata(
      GenerationStopReason stopReason,
      ModelUsage usage,
      Long decodeDurationMillis,
      ModelSelection model,
      Instant requestedAt,
      String responseServiceTier) {
    this(
        stopReason,
        usage,
        decodeDurationMillis,
        model,
        requestedAt,
        responseServiceTier,
        null,
        null);
  }

  /** 无可信流计时的 Provider 元数据快照。 */
  public AssistantMessageMetadata(GenerationStopReason stopReason, ModelUsage usage) {
    this(stopReason, usage, null);
  }
}
