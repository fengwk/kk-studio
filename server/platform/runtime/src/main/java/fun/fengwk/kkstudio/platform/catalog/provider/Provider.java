package fun.fengwk.kkstudio.platform.catalog.provider;

import lombok.Builder;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** User-owned Provider row. Credentials are sensitive and never included in public DTOs. */
@Builder(toBuilder = true)
public record Provider(
    UUID id,
    UUID ownerUserId,
    String name,
    String description,
    ProviderType providerType,
    String baseUrl,
    String credential,
    @Nullable Long modelCallTimeoutMillis,
    @Nullable Long modelCallIdleTimeoutMillis,
    @Nullable ModelHttpErrorPolicy httpRetryPolicy,
    Long version,
    Instant createdAt,
    Instant updatedAt) {

  public Provider {
    // 正数规则只由 ModelCallTimeoutPolicy 判定；空列在解析策略时回填产品默认值。
    resolveTimeoutPolicy(modelCallTimeoutMillis, modelCallIdleTimeoutMillis);
  }

  /** 模型调用超时策略：未配置的列使用产品默认值。 */
  public ModelCallTimeoutPolicy timeoutPolicy() {
    return resolveTimeoutPolicy(modelCallTimeoutMillis, modelCallIdleTimeoutMillis);
  }

  /** 解析可空毫秒列；任一非空值都必须为正数。 */
  public static ModelCallTimeoutPolicy resolveTimeoutPolicy(
      @Nullable Long modelCallTimeoutMillis, @Nullable Long modelCallIdleTimeoutMillis) {
    return new ModelCallTimeoutPolicy(
        Duration.ofMillis(
            modelCallTimeoutMillis == null
                ? ModelCallTimeoutPolicy.DEFAULT.modelCallTimeout().toMillis()
                : modelCallTimeoutMillis),
        Duration.ofMillis(
            modelCallIdleTimeoutMillis == null
                ? ModelCallTimeoutPolicy.DEFAULT.modelCallIdleTimeout().toMillis()
                : modelCallIdleTimeoutMillis));
  }

  /** HTTP 重试白名单覆盖：null 表示继承系统名单，空策略表示不自动重试任何 HTTP 错误。 */
  public @Nullable List<Integer> httpRetryStatusCodes() {
    return httpRetryPolicy == null ? null : httpRetryPolicy.retryStatusCodes();
  }

  /** Do not expose credential or configuration in logs. */
  @Override
  public String toString() {
    return "Provider[id="
        + id
        + ", name="
        + name
        + ", providerType="
        + providerType
        + ", version="
        + version
        + "]";
  }
}
