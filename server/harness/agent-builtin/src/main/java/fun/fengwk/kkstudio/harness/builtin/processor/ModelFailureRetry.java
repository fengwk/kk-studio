package fun.fengwk.kkstudio.harness.builtin.processor;

import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;

import java.time.Duration;

/**
 * 一次模型失败的普通重试资格：先经 {@link ModelInvocationError#retryCandidate()} 排除 {@code retryable:false}、
 * CONTEXT_LIMIT 与 CANCELLED 三种否决；带 HTTP 状态时再由现读的 {@link
 * fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy} 白名单唯一决定；非 HTTP 候选走共享 {@link
 * fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy} 预算。
 *
 * <p>单模型失败与模型组成员失败共用同一判定；调用点保持在失败判定当时，不改写配置读取时机。
 */
final class ModelFailureRetry {

  private ModelFailureRetry() {}

  static Duration delay(ModelInvocationError error, Duration backoff, Duration maxDelay) {
    Long retryAfterMillis = error.metadata() == null ? null : error.metadata().retryAfterMillis();
    if (retryAfterMillis == null) {
      return backoff;
    }
    long mergedMillis = Math.max(backoff.toMillis(), retryAfterMillis);
    return Duration.ofMillis(Math.min(mergedMillis, maxDelay.toMillis()));
  }

  static boolean isRetryable(
      ModelInvocationError error, ModelProcessorConfig config, String providerName) {
    if (!error.retryCandidate()) {
      return false;
    }
    if (error.httpStatus() != null) {
      return config.httpErrorPolicyProvider().apply(providerName).allowsRetry(error.httpStatus());
    }
    return true;
  }
}
