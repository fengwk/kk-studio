package fun.fengwk.kkstudio.harness.builtin.processor;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.codec.ProviderResponseJsonCodec;

import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 校验最终 Provider response 的 canonical 不变量与压缩调用约束。
 *
 * <p>Canonical 不变量：tool call ID 唯一；arguments 是合法 JSON object；{@code FILTERED} 的 toolCalls 必须为空。stop
 * reason、call ID 与 name 非空已由 {@link ProviderResponse} / {@link ProviderToolCall} 构造器保证；usage/cost
 * 的合法性（非负、total 精确等于分项和）由 {@code ModelUsage} / {@code ModelCost} 构造器保证，此处不重复校验。Tool 是否在冻结 binding
 * 中可见、参数是否符合 Tool schema 属于 {@link ModelResponsePlanner} 的决策，不在此处校验；stop reason 与 tool call
 * 存在性正交，无等价约束。
 *
 * <p>这里只拒绝所有调用都不可能接受的 malformed response（transport 边界）。压缩摘要的完整性（无 tool intent 的 LENGTH 截断 final、空
 * final、FILTERED）由 {@link ModelExecution} 在冻结的压缩子身份事实上判定并走统一调用重试；摘要收益与父容量由 {@code
 * CompactionResultEvaluator} 在父侧校验。三者职责互不重叠。
 */
final class ModelResponseValidator {

  private static final ObjectMapper OBJECT_MAPPER = HarnessJson.STRICT;
  private static final ProviderResponseJsonCodec RESPONSE_JSON_CODEC =
      new ProviderResponseJsonCodec();

  private ModelResponseValidator() {}

  static ProviderResponse validate(ProviderResponse response) {
    Objects.requireNonNull(response, "response");
    Set<String> toolCallIds = new HashSet<>();
    for (ProviderToolCall call : response.toolCalls()) {
      if (!toolCallIds.add(call.id())) {
        throw new IllegalArgumentException("tool call ids must be unique: " + call.id());
      }
      requireJsonObject(call.argumentsJson(), "tool call argumentsJson");
    }
    if (response.stopReason() == GenerationStopReason.FILTERED && !response.toolCalls().isEmpty()) {
      throw new IllegalArgumentException("FILTERED responses must not contain tool calls");
    }
    requireNoResidualNul(response);
    return response;
  }

  private static void requireNoResidualNul(ProviderResponse response) {
    Optional<String> path = NullCharacters.firstNullPath(RESPONSE_JSON_CODEC.encodeNode(response));
    if (path.isPresent()) {
      throw new IllegalArgumentException("provider response must not contain NUL at " + path.get());
    }
  }

  private static void requireJsonObject(String value, String name) {
    try {
      JsonNode node = OBJECT_MAPPER.readTree(value);
      if (!node.isObject()) {
        throw new IllegalArgumentException(name + " must contain a JSON object");
      }
    } catch (JacksonException exception) {
      throw new IllegalArgumentException(name + " must contain JSON", exception);
    }
  }
}
