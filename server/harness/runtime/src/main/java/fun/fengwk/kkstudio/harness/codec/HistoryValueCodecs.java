package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.object;
import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.orderedSet;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * history Entry payload 的包内严格 value codec：BranchSettings / ModelSelection /
 * AssistantMessageMetadata。仅供同包 {@link HistoryEntryPayloadJsonCodec} 组合使用，不复制 AgentMessage codec；
 * object/array 判定与字段集合校验统一委托 {@link JsonCodecSupport}。
 */
final class HistoryValueCodecs {

  static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private static final Set<String> BRANCH_SETTINGS_FIELDS = orderedSet("agentId", "execution");
  private static final Set<String> MODEL_SELECTION_FIELDS = orderedSet("modelName", "variant");
  private static final Set<String> METADATA_FIELDS = orderedSet("stopReason", "usage");

  /** 可选的 assistantMetadata 字段：缺失或 null 表示没有对应事实。 */
  private static final Set<String> METADATA_OPTIONAL_FIELDS =
      orderedSet(
          "nativeStep",
          "decodeDurationMillis",
          "model",
          "requestedAt",
          "responseServiceTier",
          "effort");

  private static final Set<String> USAGE_FIELDS =
      orderedSet(
          "inputTokens",
          "outputTokens",
          "cacheReadTokens",
          "cacheWriteTokens",
          "cacheWriteByTtl",
          "reasoningTokens",
          "providerTotalTokens");

  private HistoryValueCodecs() {}

  // ---------- BranchSettings ----------

  static ObjectNode encodeBranchSettings(BranchSettings settings) {
    ObjectNode node = NODES.objectNode();
    node.put("agentId", settings.agentId().toString());
    if (settings.execution() == null) {
      node.putNull("execution");
    } else {
      node.set("execution", ExecutionSelectionJsonCodec.encode(settings.execution()));
    }
    return node;
  }

  static BranchSettings decodeBranchSettings(JsonNode value, String context) {
    ObjectNode node = object(value, context);
    JsonCodecSupport.requireFields(node, BRANCH_SETTINGS_FIELDS, context);
    JsonNode execution = node.get("execution");
    return new BranchSettings(
        requiredPositiveId(node, "agentId", context),
        execution.isNull()
            ? null
            : ExecutionSelectionJsonCodec.decode(execution, context + ".execution"));
  }

  // ---------- ModelSelection ----------

  static ObjectNode encodeModelSelection(ModelSelection selection) {
    ObjectNode node = NODES.objectNode();
    node.put("modelName", selection.modelName());
    node.put("variant", selection.variant());
    return node;
  }

  static ModelSelection decodeModelSelection(JsonNode value, String context) {
    ObjectNode node = object(value, context);
    JsonCodecSupport.requireFields(node, MODEL_SELECTION_FIELDS, context);
    return new ModelSelection(
        JsonCodecSupport.requiredNonBlankText(node, "modelName", context),
        JsonCodecSupport.nullableText(node, "variant", context));
  }

  // ---------- AssistantMessageMetadata ----------

  static ObjectNode encodeAssistantMetadata(AssistantMessageMetadata metadata) {
    ObjectNode node = NODES.objectNode();
    node.put("stopReason", metadata.stopReason().name());
    ModelUsage usage = metadata.usage();
    if (usage == null) {
      node.putNull("usage");
    } else {
      ObjectNode usageNode = node.putObject("usage");
      usageNode.put("inputTokens", usage.inputTokens());
      usageNode.put("outputTokens", usage.outputTokens());
      usageNode.put("cacheReadTokens", usage.cacheReadTokens());
      usageNode.put("cacheWriteTokens", usage.cacheWriteTokens());
      ObjectNode ttlNode = usageNode.putObject("cacheWriteByTtl");
      for (var entry : usage.cacheWriteByTtl().entrySet()) {
        ttlNode.put(entry.getKey().toString(), entry.getValue());
      }
      usageNode.put("reasoningTokens", usage.reasoningTokens());
      usageNode.put("providerTotalTokens", usage.providerTotalTokens());
    }
    if (metadata.nativeStep() != null) {
      node.set("nativeStep", encodeNativeStep(metadata.nativeStep()));
    }
    if (metadata.decodeDurationMillis() != null) {
      node.put("decodeDurationMillis", metadata.decodeDurationMillis());
    }
    if (metadata.model() != null) {
      node.set("model", encodeModelSelection(metadata.model()));
    }
    if (metadata.requestedAt() != null) {
      node.put("requestedAt", metadata.requestedAt().toString());
    }
    if (metadata.responseServiceTier() != null) {
      node.put("responseServiceTier", metadata.responseServiceTier());
    }
    if (metadata.effort() != null) {
      node.put("effort", metadata.effort());
    }
    return node;
  }

  static AssistantMessageMetadata decodeAssistantMetadata(JsonNode value) {
    ObjectNode node = object(value, "assistantMetadata");
    JsonCodecSupport.requireFields(
        node, METADATA_FIELDS, METADATA_OPTIONAL_FIELDS, "assistantMetadata");
    GenerationStopReason stopReason =
        JsonCodecSupport.readEnum(
            GenerationStopReason.class,
            JsonCodecSupport.text(node, "stopReason"),
            "assistantMetadata.stopReason");
    ModelUsage usage = null;
    if (node.hasNonNull("usage")) {
      ObjectNode usageNode = object(node.get("usage"), "assistantMetadata.usage");
      JsonCodecSupport.requireFields(usageNode, USAGE_FIELDS, "assistantMetadata.usage");
      usage =
          new ModelUsage(
              JsonCodecSupport.requiredNonNegativeLong(
                  usageNode, "inputTokens", "assistantMetadata.usage"),
              JsonCodecSupport.requiredNonNegativeLong(
                  usageNode, "outputTokens", "assistantMetadata.usage"),
              JsonCodecSupport.requiredNonNegativeLong(
                  usageNode, "cacheReadTokens", "assistantMetadata.usage"),
              JsonCodecSupport.requiredNonNegativeLong(
                  usageNode, "cacheWriteTokens", "assistantMetadata.usage"),
              decodeTtlTokens(
                  object(
                      usageNode.get("cacheWriteByTtl"), "assistantMetadata.usage.cacheWriteByTtl"),
                  "assistantMetadata.usage.cacheWriteByTtl"),
              JsonCodecSupport.nullableNonNegativeLong(
                  usageNode, "reasoningTokens", "assistantMetadata.usage"),
              JsonCodecSupport.nullableNonNegativeLong(
                  usageNode, "providerTotalTokens", "assistantMetadata.usage"));
    }
    Long decodeDurationMillis =
        JsonCodecSupport.nullableNonNegativeLong(node, "decodeDurationMillis", "assistantMetadata");
    ModelSelection model =
        node.hasNonNull("model")
            ? decodeModelSelection(node.get("model"), "assistantMetadata.model")
            : null;
    String requestedAtText =
        JsonCodecSupport.nullableText(node, "requestedAt", "assistantMetadata");
    Instant requestedAt = requestedAtText == null ? null : Instant.parse(requestedAtText);
    String responseServiceTier =
        JsonCodecSupport.nullableText(node, "responseServiceTier", "assistantMetadata");
    String effort = JsonCodecSupport.nullableText(node, "effort", "assistantMetadata");
    return new AssistantMessageMetadata(
        stopReason,
        usage,
        decodeDurationMillis,
        model,
        requestedAt,
        responseServiceTier,
        effort,
        node.hasNonNull("nativeStep") ? decodeNativeStep(node.get("nativeStep")) : null);
  }

  private static ObjectNode encodeNativeStep(NativeStepMetadata value) {
    ObjectNode n = NODES.objectNode();
    n.put("runtime", value.runtime());
    n.put("truncated", value.truncated());
    n.put("gapBefore", value.gapBefore());
    if (value.model() != null) {
      n.put("model", value.model());
    }
    if (value.effort() != null) {
      n.put("effort", value.effort());
    }
    if (value.contextTokens() != null) {
      n.put("contextTokens", value.contextTokens());
    }
    if (value.contextWindow() != null) {
      n.put("contextWindow", value.contextWindow());
    }
    if (value.costAmount() != null) {
      n.put("costAmount", value.costAmount().toPlainString());
      n.put("costCurrency", value.costCurrency());
    }
    return n;
  }

  private static NativeStepMetadata decodeNativeStep(JsonNode value) {
    ObjectNode n = object(value, "nativeStep");
    JsonCodecSupport.requireFields(
        n,
        orderedSet("runtime", "truncated", "gapBefore"),
        orderedSet(
            "model", "effort", "contextTokens", "contextWindow", "costAmount", "costCurrency"),
        "nativeStep");
    String amount = JsonCodecSupport.nullableText(n, "costAmount", "nativeStep");
    return new NativeStepMetadata(
        JsonCodecSupport.text(n, "runtime"),
        JsonCodecSupport.nullableText(n, "model", "nativeStep"),
        JsonCodecSupport.nullableText(n, "effort", "nativeStep"),
        JsonCodecSupport.nullableNonNegativeLong(n, "contextTokens", "nativeStep"),
        JsonCodecSupport.nullableNonNegativeLong(n, "contextWindow", "nativeStep"),
        amount == null ? null : new BigDecimal(amount),
        JsonCodecSupport.nullableText(n, "costCurrency", "nativeStep"),
        JsonCodecSupport.requiredBoolean(n, "truncated", "nativeStep"),
        JsonCodecSupport.requiredBoolean(n, "gapBefore", "nativeStep"));
  }

  // ---------- 通用 JSON 工具方法 ----------

  private static Map<Long, Long> decodeTtlTokens(ObjectNode node, String context) {
    Map<Long, Long> tokens = new LinkedHashMap<>();
    for (String key : node.propertyNames()) {
      long ttl;
      try {
        ttl = Long.parseLong(key);
      } catch (NumberFormatException error) {
        throw new IllegalArgumentException(context + " keys must be positive integer seconds");
      }
      if (ttl <= 0) {
        throw new IllegalArgumentException(context + " keys must be positive integer seconds");
      }
      JsonNode value = node.get(key);
      if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
        throw new IllegalArgumentException(context + "." + key + " must be a non-negative integer");
      }
      tokens.put(ttl, value.longValue());
    }
    return Map.copyOf(tokens);
  }

  static <E extends Enum<E>> E nullableEnum(
      Class<E> kind, ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value.isNull()) {
      return null;
    }
    return JsonCodecSupport.readEnum(kind, JsonCodecSupport.text(node, field), context);
  }

  /** 仅接受 canonical（小写、{@code UUID.toString()} 往返一致）UUID；非规范写法一律拒绝。 */
  static UUID requiredPositiveId(ObjectNode node, String field, String context) {
    return Uuids.parseCanonical(
        JsonCodecSupport.requiredNonBlankText(node, field, context), context + "." + field);
  }

  static UUID nullablePositiveId(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw new IllegalArgumentException(context + "." + field + " must be text or null");
    }
    return Uuids.parseCanonical(value.stringValue(), context + "." + field);
  }
}
