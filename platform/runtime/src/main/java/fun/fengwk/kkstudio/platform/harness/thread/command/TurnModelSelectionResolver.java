package fun.fengwk.kkstudio.platform.harness.thread.command;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser.ParsedAgentModelConfig;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 解析 Agent 参数中冻结的模型执行身份、组成员及其能力交集。
 *
 * <p>本类只读 Agent 参数中的冻结 Catalog 快照并产出 {@link SelectionSnapshot}，不涉及 Thread 归属、环境或工具面。所有确定性拒绝统一抛
 * {@link TurnRejection}，由 {@link DatabaseTurnResolver} 在边界投影为 typed {@code Rejected}。
 */
final class TurnModelSelectionResolver {

  private final ModelRuntimeConfigParser modelConfigParser;
  private final ModelGroupConfigCodec groupConfigCodec;
  private final Map<ProviderType, ProviderFactory> providerFactories;

  TurnModelSelectionResolver(
      ModelRuntimeConfigParser modelConfigParser,
      ModelGroupConfigCodec groupConfigCodec,
      Map<ProviderType, ProviderFactory> providerFactories) {
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
    this.groupConfigCodec = Objects.requireNonNull(groupConfigCodec, "groupConfigCodec");
    this.providerFactories =
        Map.copyOf(Objects.requireNonNull(providerFactories, "providerFactories"));
  }

  /** Resolve model selection exclusively from the frozen Agent JSON snapshot. */
  SelectionSnapshot resolveFrozen(UUID ownerUserId, JsonNode modelNode) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(modelNode, "model");
    UUID modelOwner = uuid(modelNode, "ownerId");
    UUID modelId = uuid(modelNode, "id");
    requireSameOwner(ownerUserId, modelOwner, "model");
    ModelKind kind = enumValue(ModelKind.class, text(modelNode, "kind"), "model kind");
    long version = longValue(modelNode, "version");
    String displayName = text(modelNode, "name");
    String modelName = new FrozenModelIdentity(ownerUserId, modelId).encode();
    if (kind == ModelKind.GROUP) {
      return resolveFrozenGroup(ownerUserId, modelName, displayName, version, modelNode);
    }
    MemberRuntime member = frozenMember(ownerUserId, modelNode);
    return new SelectionSnapshot(
        member.descriptor(), TurnModelBudget.contextWindow(member.parsed()), List.of(member), null);
  }

  private SelectionSnapshot resolveFrozenGroup(
      UUID ownerUserId,
      String groupIdentity,
      String displayName,
      long version,
      JsonNode groupNode) {
    JsonNode membersNode = requiredArray(groupNode, "members");
    List<ModelGroupMemberDTO> groupMembers = new ArrayList<>(membersNode.size());
    List<MemberRuntime> members = new ArrayList<>(membersNode.size());
    List<ModelGroupMemberExecution> executions = new ArrayList<>(membersNode.size());
    ModelGroupConfigDTO group;
    try {
      for (JsonNode memberNode : membersNode) {
        UUID memberOwner = uuid(memberNode, "ownerId");
        requireSameOwner(ownerUserId, memberOwner, "group member");
        String memberName = text(memberNode, "name");
        String variant = text(memberNode, "variant");
        ModelGroupMemberDTO reference = new ModelGroupMemberDTO();
        reference.setModelName(memberName);
        reference.setVariant(variant);
        groupMembers.add(reference);
      }
      JsonNode policy = requiredObject(groupNode, "policy");
      group = groupConfigCodec.decode(policy.toString(), groupMembers);
    } catch (RuntimeException error) {
      if (error instanceof TurnRejection) {
        throw error;
      }
      throw TurnRejection.of("invalid frozen model group: " + messageOrClass(error));
    }

    Set<ModelInputModality> modalities = null;
    boolean tools = true;
    boolean reasoning = true;
    boolean midConversationSystemMessages = true;
    boolean messageLevelEffort = true;
    int contextWindow = Integer.MAX_VALUE;
    for (JsonNode memberNode : membersNode) {
      MemberRuntime runtime = frozenMember(ownerUserId, memberNode);
      members.add(runtime);
      executions.add(
          new ModelGroupMemberExecution(
              runtime.providerType(), runtime.descriptor(), runtime.variant()));
      tools &= runtime.descriptor().tools();
      reasoning &= runtime.descriptor().reasoning();
      midConversationSystemMessages &= runtime.descriptor().midConversationSystemMessages();
      messageLevelEffort &= runtime.descriptor().messageLevelEffort();
      if (modalities == null) {
        modalities = new LinkedHashSet<>(runtime.descriptor().inputModalities());
      } else {
        modalities.retainAll(runtime.descriptor().inputModalities());
      }
      contextWindow = Math.min(contextWindow, TurnModelBudget.contextWindow(runtime.parsed()));
    }
    if (members.isEmpty() || modalities == null || modalities.isEmpty()) {
      throw TurnRejection.of("model group members have no common input modality: " + displayName);
    }
    ModelDescriptor first = members.getFirst().descriptor();
    ModelDescriptor descriptor =
        new ModelDescriptor(
            first.providerName(),
            groupIdentity,
            first.modelId(),
            modalities,
            tools,
            reasoning,
            midConversationSystemMessages,
            messageLevelEffort);
    ModelGroupExecution execution =
        new ModelGroupExecution(
            groupIdentity,
            version,
            executions,
            new LinkedHashSet<>(group.getFallbackStatusCodes()),
            group.getCooldownSeconds());
    return new SelectionSnapshot(descriptor, contextWindow, members, execution);
  }

  private MemberRuntime frozenMember(UUID ownerUserId, JsonNode modelNode) {
    UUID memberOwner = uuid(modelNode, "ownerId");
    requireSameOwner(ownerUserId, memberOwner, "model");
    JsonNode frozenId = modelNode.get("id");
    UUID modelId = frozenId == null ? uuid(modelNode, "modelId") : uuid(modelNode, "id");
    UUID providerId = uuid(modelNode, "providerId");
    ProviderType providerType = providerType(text(modelNode, "providerType"));
    String providerName = new FrozenModelIdentity(ownerUserId, providerId).encode();
    require(
        providerFactories.get(providerType),
        "provider factory not found for frozen provider " + providerId + " (" + providerType + ")");
    JsonNode config = requiredObject(modelNode, "config");
    String variantName = text(modelNode, "variant");
    if (variantName == null) {
      variantName = text(modelNode, "effectiveVariant");
    }
    String displayName = text(modelNode, "name");
    String modelName = new FrozenModelIdentity(ownerUserId, modelId).encode();
    String wireModelId = text(modelNode, "wireModelId");
    if (wireModelId == null && frozenId != null) {
      wireModelId = text(modelNode, "modelId");
    }
    if (wireModelId == null || wireModelId.isBlank()) {
      throw TurnRejection.of("invalid frozen wire model ID");
    }
    ParsedAgentModelConfig parsed = parseModel(config.toString());
    ModelVariant variant = findVariant(parsed, variantName);
    if (variant == null) {
      throw TurnRejection.of("model variant not found: " + displayName + " variant=" + variantName);
    }
    ModelDescriptor descriptor =
        new ModelDescriptor(
            providerName,
            modelName,
            wireModelId,
            parsed.inputModalities(),
            parsed.tools(),
            parsed.reasoning(),
            parsed.midConversationSystemMessages(),
            parsed.messageLevelEffort());
    return new MemberRuntime(displayName, providerType, parsed, descriptor, variant);
  }

  private static void requireSameOwner(UUID expected, UUID actual, String field) {
    if (!expected.equals(actual)) {
      throw TurnRejection.of("frozen " + field + " owner does not match requested owner");
    }
  }

  private static UUID uuid(JsonNode object, String field) {
    String value = text(object, field);
    try {
      UUID parsed = UUID.fromString(value);
      if (!parsed.toString().equals(value)) {
        throw new IllegalArgumentException("non-canonical UUID");
      }
      return parsed;
    } catch (IllegalArgumentException | NullPointerException error) {
      throw TurnRejection.of("invalid frozen " + field + " UUID");
    }
  }

  private static String text(JsonNode object, String field) {
    JsonNode value = object == null ? null : object.get(field);
    return value != null && value.isString() ? value.stringValue() : null;
  }

  private static long longValue(JsonNode object, String field) {
    JsonNode value = object.get(field);
    if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
      throw TurnRejection.of("invalid frozen " + field);
    }
    return value.longValue();
  }

  private static JsonNode requiredObject(JsonNode object, String field) {
    JsonNode value = object == null ? null : object.get(field);
    if (value == null || !value.isObject()) {
      throw TurnRejection.of("invalid frozen " + field);
    }
    return value;
  }

  private static JsonNode requiredArray(JsonNode object, String field) {
    JsonNode value = object == null ? null : object.get(field);
    if (value == null || !value.isArray()) {
      throw TurnRejection.of("invalid frozen " + field);
    }
    return value;
  }

  private static ProviderType providerType(String value) {
    try {
      return ProviderType.fromWireValue(value);
    } catch (IllegalArgumentException | NullPointerException error) {
      throw TurnRejection.of("invalid frozen provider type");
    }
  }

  private static <E extends Enum<E>> E enumValue(Class<E> type, String value, String field) {
    try {
      return Enum.valueOf(type, value);
    } catch (IllegalArgumentException | NullPointerException error) {
      throw TurnRejection.of("invalid frozen " + field);
    }
  }

  /** 把冻结选择回写为仅含模型身份的显式选择：组不带 variant，单 Model 保留其 variant。 */
  static ModelSelection toSelection(SelectionSnapshot snapshot) {
    return snapshot.group() == null
        ? ModelSelection.model(
            snapshot.descriptor().modelName(), snapshot.members().getFirst().variant().id())
        : ModelSelection.group(snapshot.descriptor().modelName());
  }

  private ParsedAgentModelConfig parseModel(String config) {
    try {
      return modelConfigParser.parse(config);
    } catch (IllegalArgumentException error) {
      throw TurnRejection.of("invalid model configuration: " + messageOrClass(error));
    }
  }

  private static ModelVariant findVariant(ParsedAgentModelConfig model, String name) {
    return model.variants().stream()
        .filter(variant -> variant.id().equals(name))
        .findFirst()
        .orElse(null);
  }

  private static <T> T require(T value, String message) {
    if (value == null) {
      throw TurnRejection.of(message);
    }
    return value;
  }

  private static String messageOrClass(RuntimeException error) {
    String detail = error.getMessage();
    return detail == null || detail.isBlank() ? error.getClass().getSimpleName() : detail;
  }

  /** 一个单 Model 的已解析执行身份；模型组的每个成员各有一份。 */
  record MemberRuntime(
      String modelName,
      ProviderType providerType,
      ParsedAgentModelConfig parsed,
      ModelDescriptor descriptor,
      ModelVariant variant) {}

  /** 逻辑模型的解析结果：单 Model 只有一个成员且 {@code group} 为 null；模型组按序列出全部成员与冻结的组执行快照。 */
  record SelectionSnapshot(
      ModelDescriptor descriptor,
      int contextWindow,
      List<MemberRuntime> members,
      ModelGroupExecution group) {
    SelectionSnapshot {
      members = List.copyOf(members);
    }
  }
}
