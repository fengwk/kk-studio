package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderJsonHelper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Anthropic Messages 流的 usage 累积：normalized 计数与 cache_creation 拆分独立维护。
 *
 * <p>消息终点只保留归一化计数、cache 写入拆分与 service tier 等契约事实，不保存厂商原始 usage JSON。
 */
final class AnthropicUsageAccumulator {

  private static final String USAGE_INTEGER_FORMAT = "usage %s must be an integer";
  private static final String USAGE_NEGATIVE_FORMAT = "usage %s must not be negative";

  private long inputTokens = 0L;
  private long cacheReadInputTokens = 0L;
  private long cacheCreationInputTokens = 0L;
  private long cacheCreation5m = 0L;
  private long cacheCreation1h = 0L;
  private long outputTokens = 0L;
  private boolean hasExplicitCacheBreakdown = false;
  private boolean hasInputTokens = false;
  private boolean hasOutputTokens = false;
  private JsonNode outputTokensDetails = null;

  private String serviceTier = null;

  /** 是否已同时给出 input/output 计数。 */
  boolean hasCompleteUsage() {
    return hasInputTokens && hasOutputTokens;
  }

  String serviceTier() {
    return serviceTier;
  }

  /** 合并一次 usage 快照：已知字段按 normalized 口径解析。 */
  void applySnapshot(JsonNode usageNode) {
    if (usageNode.has("input_tokens")) {
      this.inputTokens = usageLong(usageNode.get("input_tokens"), "input_tokens");
      this.hasInputTokens = true;
    }
    if (usageNode.has("output_tokens")) {
      this.outputTokens = usageLong(usageNode.get("output_tokens"), "output_tokens");
      this.hasOutputTokens = true;
    }
    if (usageNode.has("cache_read_input_tokens")) {
      this.cacheReadInputTokens =
          usageLong(usageNode.get("cache_read_input_tokens"), "cache_read_input_tokens");
    }
    if (usageNode.has("cache_creation_input_tokens")) {
      this.cacheCreationInputTokens =
          usageLong(usageNode.get("cache_creation_input_tokens"), "cache_creation_input_tokens");
    }
    if (usageNode.has("service_tier") && !usageNode.get("service_tier").isNull()) {
      JsonNode tierNode = usageNode.get("service_tier");
      if (!tierNode.isString() || tierNode.stringValue().isBlank()) {
        throw new ProviderException(
            ProviderErrorKind.INVALID_RESPONSE, "usage service_tier must be a non-blank string");
      }
      this.serviceTier = tierNode.stringValue();
    }
    if (usageNode.has("output_tokens_details")) {
      this.outputTokensDetails = usageNode.get("output_tokens_details").deepCopy();
    }
    extractAndValidateCacheCreationBreakdown(usageNode);
  }

  /**
   * 冻结终态 usage：先按 cache_creation 拆分守恒口径收敛 5m/1h，再交付规范化用量。
   *
   * <p>Anthropic Messages 无原生 total_tokens，不合成虚假总数。
   */
  ModelUsage freeze() {
    reconcileCacheCreationBreakdown();

    Map<Long, Long> cacheWriteByTtl = new LinkedHashMap<>();
    if (cacheCreation5m > 0) {
      cacheWriteByTtl.put(300L, cacheCreation5m);
    }
    if (cacheCreation1h > 0) {
      cacheWriteByTtl.put(3600L, cacheCreation1h);
    }

    Long reasoningTokens = reasoningTokens();
    return new ModelUsage(
        inputTokens,
        outputTokens,
        cacheReadInputTokens,
        cacheCreationInputTokens,
        Map.copyOf(cacheWriteByTtl),
        reasoningTokens,
        null);
  }

  /** 未显式声明 breakdown 时全部计入 5 分钟档；显式声明时两侧总和必须与顶层计数一致。 */
  private void reconcileCacheCreationBreakdown() {
    if (!hasExplicitCacheBreakdown) {
      this.cacheCreation5m = this.cacheCreationInputTokens;
      this.cacheCreation1h = 0L;
      return;
    }
    long sum;
    try {
      sum = Math.addExact(this.cacheCreation5m, this.cacheCreation1h);
    } catch (ArithmeticException overflow) {
      throw new ProviderException(
          ProviderErrorKind.INVALID_RESPONSE, "cache_creation tokens breakdown overflow");
    }
    if (sum != this.cacheCreationInputTokens) {
      throw new ProviderException(
          ProviderErrorKind.INVALID_RESPONSE, "cache_creation tokens breakdown mismatch");
    }
  }

  /** thinking tokens 是可选明细，且不得超过输出总量。 */
  private Long reasoningTokens() {
    JsonNode outputDetails = outputTokensDetails;
    if (outputDetails == null || outputDetails.isNull()) {
      return null;
    }
    if (!outputDetails.isObject()) {
      throw new ProviderException(
          ProviderErrorKind.INVALID_RESPONSE, "output_tokens_details must be an object");
    }
    JsonNode thinking = outputDetails.get("thinking_tokens");
    if (thinking == null || thinking.isNull()) {
      return null;
    }
    Long tokens = usageLong(thinking, "thinking_tokens");
    if (tokens > outputTokens) {
      throw new ProviderException(
          ProviderErrorKind.INVALID_RESPONSE, "thinking tokens exceed output tokens");
    }
    return tokens;
  }

  private void extractAndValidateCacheCreationBreakdown(JsonNode usageNode) {
    BreakdownFields fields = new BreakdownFields();

    JsonNode nested = usageNode.get("cache_creation");
    if (nested != null) {
      if (!nested.isObject()) {
        throw new ProviderException(
            ProviderErrorKind.INVALID_RESPONSE, "cache_creation must be an object");
      }
      if (nested.has("ephemeral_5m_input_tokens")) {
        fields.declare5m(
            usageLong(nested.get("ephemeral_5m_input_tokens"), "ephemeral_5m_input_tokens"));
      }
      if (nested.has("ephemeral_5m")) {
        fields.declare5m(usageLong(nested.get("ephemeral_5m"), "ephemeral_5m_input_tokens"));
      }
      if (nested.has("ephemeral_1h_input_tokens")) {
        fields.declare1h(
            usageLong(nested.get("ephemeral_1h_input_tokens"), "ephemeral_1h_input_tokens"));
      }
      if (nested.has("ephemeral_1h")) {
        fields.declare1h(usageLong(nested.get("ephemeral_1h"), "ephemeral_1h_input_tokens"));
      }
    }

    if (usageNode.has("cache_creation_ephemeral_5m_input_tokens")) {
      fields.declare5m(
          usageLong(
              usageNode.get("cache_creation_ephemeral_5m_input_tokens"),
              "cache_creation_ephemeral_5m_input_tokens"));
    }
    if (usageNode.has("cache_creation_ephemeral_1h_input_tokens")) {
      fields.declare1h(
          usageLong(
              usageNode.get("cache_creation_ephemeral_1h_input_tokens"),
              "cache_creation_ephemeral_1h_input_tokens"));
    }

    if (fields.hasAny()) {
      if (fields.has5m) {
        this.cacheCreation5m = fields.m5;
      }
      if (fields.has1h) {
        this.cacheCreation1h = fields.h1;
      }
      hasExplicitCacheBreakdown = true;
    }
  }

  /** 同一 TTL 档位可能同时出现在嵌套与扁平字段：重复声明只允许同值。 */
  private static final class BreakdownFields {

    private long m5;
    private long h1;
    private boolean has5m;
    private boolean has1h;

    void declare5m(long value) {
      if (has5m && m5 != value) {
        throw conflictingBreakdown();
      }
      m5 = value;
      has5m = true;
    }

    void declare1h(long value) {
      if (has1h && h1 != value) {
        throw conflictingBreakdown();
      }
      h1 = value;
      has1h = true;
    }

    boolean hasAny() {
      return has5m || has1h;
    }
  }

  private static ProviderException conflictingBreakdown() {
    return new ProviderException(
        ProviderErrorKind.INVALID_RESPONSE, "conflicting cache_creation breakdown fields");
  }

  private static long usageLong(JsonNode node, String fieldName) {
    return ProviderJsonHelper.parseNonNegativeLong(
        node, fieldName, USAGE_INTEGER_FORMAT, USAGE_NEGATIVE_FORMAT);
  }
}
