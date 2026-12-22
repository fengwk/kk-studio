package fun.fengwk.kkstudio.harness.api.session;

import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;

/** 原生运行时报告的步骤事实；未知字段为空，不推断用量或费用。 */
public record NativeStepMetadata(
    String runtime,
    @Nullable String model,
    @Nullable String effort,
    @Nullable Long contextTokens,
    @Nullable Long contextWindow,
    @Nullable BigDecimal costAmount,
    @Nullable String costCurrency,
    boolean truncated,
    boolean gapBefore) {
  public NativeStepMetadata {
    if (runtime == null || runtime.isBlank()) {
      throw new IllegalArgumentException("runtime must be nonblank");
    }
    if ((contextTokens != null && contextTokens < 0)
        || (contextWindow != null && contextWindow < 0)
        || (costAmount != null && costAmount.signum() < 0)) {
      throw new IllegalArgumentException("native step values must be nonnegative");
    }
    if ((costAmount == null) != (costCurrency == null)
        || (costCurrency != null && costCurrency.isBlank())) {
      throw new IllegalArgumentException("cost amount and currency must be provided together");
    }
  }
}
