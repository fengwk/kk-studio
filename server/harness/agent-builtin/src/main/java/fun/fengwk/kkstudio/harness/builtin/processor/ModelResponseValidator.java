package fun.fengwk.kkstudio.harness.builtin.processor;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRedactedThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallDiagnostic;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;

import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 校验最终 Provider response 的 canonical 不变量与压缩调用约束。
 *
 * <p>Canonical 不变量：stop reason 非空；tool call ID 唯一；call ID/name 非空；arguments 是合法 JSON object； {@code
 * FILTERED} 的 toolCalls 必须为空。usage/cost 的合法性（非负、total 精确等于分项和）由 {@code ModelUsage} / {@code
 * ModelCost} 构造器保证，此处不重复校验。Tool 是否在冻结 binding 中可见、参数是否符合 Tool schema 属于 {@link
 * ModelResponsePlanner} 的决策，不在此处校验；stop reason 与 tool call 存在性正交，无等价约束。
 *
 * <p>这里只拒绝所有调用都不可能接受的 malformed response（transport 边界）。压缩摘要的完整性（无 tool intent 的 LENGTH 截断 final、空
 * final、FILTERED）由 {@link ModelExecution} 在冻结的压缩子身份事实上判定并走统一调用重试；摘要收益与父容量由 {@code
 * CompactionResultEvaluator} 在父侧校验。三者职责互不重叠。
 */
final class ModelResponseValidator {

  private static final ObjectMapper OBJECT_MAPPER = HarnessJson.STRICT;

  private ModelResponseValidator() {}

  static ProviderResponse validate(ProviderResponse response) {
    Objects.requireNonNull(response, "response");
    if (response.stopReason() == null) {
      throw new IllegalArgumentException("provider response requires a stop reason");
    }
    Set<String> toolCallIds = new HashSet<>();
    for (ProviderToolCall call : response.toolCalls()) {
      if (call.id() == null || call.id().isBlank()) {
        throw new IllegalArgumentException("tool call ids must not be blank");
      }
      if (call.name() == null || call.name().isBlank()) {
        throw new IllegalArgumentException("tool call names must not be blank");
      }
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
    requireNoNul(response.requestId(), "requestId");
    requireNoNul(response.serviceTier(), "serviceTier");
    for (ProviderToolCall call : response.toolCalls()) {
      requireNoNul(call.id(), "tool call id");
      requireNoNul(call.name(), "tool call name");
      requireNoNul(call.argumentsJson(), "tool call argumentsJson");
      requireNoNul(call.historyAction(), "tool call historyAction");
    }
    for (ProviderToolCallDiagnostic diagnostic : response.toolCallDiagnostics()) {
      requireNoNul(diagnostic.id(), "diagnostic id");
      requireNoNul(diagnostic.name(), "diagnostic name");
      requireNoNul(diagnostic.partialArguments(), "diagnostic partialArguments");
      requireNoNul(diagnostic.message(), "diagnostic message");
    }
    int index = 0;
    for (ProviderContentBlock block : response.blocks()) {
      String path = "blocks[" + index + "]";
      if (block instanceof ProviderTextBlock text) {
        requireNoNul(text.text(), path + ".text");
        requireNoOpaqueNul(text.providerBlockData(), path + ".providerBlockData");
      } else if (block instanceof ProviderThinkingBlock thinking) {
        requireNoNul(thinking.thinking(), path + ".thinking");
        requireNoOpaqueNul(thinking.providerBlockData(), path + ".providerBlockData");
      } else if (block instanceof ProviderToolCallBlock call) {
        requireNoNul(call.toolCall().argumentsJson(), path + ".argumentsJson");
        requireNoOpaqueNul(call.providerBlockData(), path + ".providerBlockData");
      } else if (block instanceof ProviderRedactedThinkingBlock redacted) {
        requireNoNul(redacted.data(), path + ".data");
        requireNoOpaqueNul(redacted.providerBlockData(), path + ".providerBlockData");
      } else if (block instanceof ProviderOpaqueBlock opaque) {
        requireNoNul(opaque.blockType(), path + ".blockType");
        requireNoOpaqueNul(opaque.providerBlockData(), path + ".providerBlockData");
      }
      index++;
    }
  }

  private static void requireNoOpaqueNul(ProviderBlockData data, String path) {
    if (data == null) {
      return;
    }
    requireNoNul(data.signature(), path + ".signature");
    requireNoNul(data.encryptedContent(), path + ".encryptedContent");
    requireNoNul(data.itemId(), path + ".itemId");
    requireNoNul(data.itemType(), path + ".itemType");
    requireNoNul(data.contentType(), path + ".contentType");
    Optional<String> nativePath = NullCharacters.firstNullPath(data.nativeFields());
    if (nativePath.isPresent()) {
      throw new IllegalArgumentException(
          "provider response must not contain NUL at "
              + path
              + ".nativeFields"
              + (nativePath.get().isEmpty() ? "" : "." + nativePath.get()));
    }
  }

  private static void requireNoNul(String value, String path) {
    if (value != null && value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("provider response must not contain NUL at " + path);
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
