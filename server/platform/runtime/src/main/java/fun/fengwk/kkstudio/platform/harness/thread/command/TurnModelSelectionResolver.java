package fun.fengwk.kkstudio.platform.harness.thread.command;

import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.GroupMemberReference;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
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

/** Resolves the current Catalog Model row and group members into runtime selection facts. */
final class TurnModelSelectionResolver {

  private final ModelRuntimeConfigParser modelConfigParser;
  private final ModelGroupConfigCodec groupConfigCodec;
  private final Map<ProviderType, ProviderFactory> providerFactories;
  private final AgentAccessQuery access;

  TurnModelSelectionResolver(
      ModelRuntimeConfigParser modelConfigParser,
      ModelGroupConfigCodec groupConfigCodec,
      Map<ProviderType, ProviderFactory> providerFactories,
      AgentAccessQuery access) {
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
    this.groupConfigCodec = Objects.requireNonNull(groupConfigCodec, "groupConfigCodec");
    this.providerFactories =
        Map.copyOf(Objects.requireNonNull(providerFactories, "providerFactories"));
    this.access = Objects.requireNonNull(access, "access");
  }

  SelectionSnapshot resolve(UUID ownerUserId, Model model, String effectiveVariant) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(model, "model");
    if (!ownerUserId.equals(model.ownerUserId())) {
      throw TurnRejection.of("current model owner does not match Agent owner");
    }
    String modelIdentity = new FrozenModelIdentity(ownerUserId, model.id()).encode();
    if (model.kind() == ModelKind.GROUP) {
      return resolveGroup(ownerUserId, model, modelIdentity);
    }
    if (model.providerId() == null) {
      throw TurnRejection.of("model provider is unavailable: " + model.name());
    }
    MemberRuntime member =
        member(
            ownerUserId,
            new GroupMemberReference(
                model.id(),
                model.name(),
                effectiveVariant,
                model.providerId(),
                access.providerType(ownerUserId, model.providerId()),
                model.modelId(),
                model.configJson()));
    return new SelectionSnapshot(
        member.descriptor(), TurnModelBudget.contextWindow(member.parsed()), List.of(member), null);
  }

  private SelectionSnapshot resolveGroup(UUID ownerUserId, Model groupModel, String groupIdentity) {
    List<GroupMemberReference> references =
        access.groupMemberReferences(ownerUserId, groupModel.id());
    if (references.isEmpty()) {
      throw TurnRejection.of("model group has no members: " + groupModel.name());
    }
    List<ModelGroupMemberDTO> groupMembers = new ArrayList<>(references.size());
    List<MemberRuntime> members = new ArrayList<>(references.size());
    List<ModelGroupMemberExecution> executions = new ArrayList<>(references.size());
    for (GroupMemberReference reference : references) {
      ModelGroupMemberDTO dto = new ModelGroupMemberDTO();
      dto.setModelName(reference.modelName());
      dto.setVariant(reference.variant());
      groupMembers.add(dto);
    }
    ModelGroupConfigDTO group;
    try {
      group = groupConfigCodec.decode(groupModel.groupConfigJson(), groupMembers);
    } catch (RuntimeException error) {
      throw TurnRejection.of("invalid model group configuration: " + messageOrClass(error));
    }
    Set<ModelInputModality> modalities = null;
    boolean tools = true;
    boolean reasoning = true;
    boolean midConversationSystemMessages = true;
    boolean messageLevelEffort = true;
    for (GroupMemberReference reference : references) {
      MemberRuntime runtime = member(ownerUserId, reference);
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
    }
    int contextWindow =
        members.stream()
            .mapToInt(member -> TurnModelBudget.contextWindow(member.parsed()))
            .min()
            .orElseThrow();
    if (modalities == null || modalities.isEmpty()) {
      throw TurnRejection.of(
          "model group members have no common input modality: " + groupModel.name());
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
            Objects.requireNonNull(groupModel.version(), "group version"),
            executions,
            new LinkedHashSet<>(group.getFallbackStatusCodes()),
            group.getCooldownSeconds());
    return new SelectionSnapshot(descriptor, contextWindow, members, execution);
  }

  private MemberRuntime member(UUID ownerUserId, GroupMemberReference reference) {
    ProviderType providerType = providerType(reference.providerType());
    require(
        providerFactories.get(providerType),
        "provider factory not found for provider "
            + reference.providerId()
            + " ("
            + providerType
            + ")");
    ParsedAgentModelConfig parsed = parseModel(reference.config());
    String variantName = reference.variant();
    ModelVariant variant = findVariant(parsed, variantName);
    if (variant == null) {
      throw TurnRejection.of(
          "model variant not found: " + reference.modelName() + " variant=" + variantName);
    }
    String providerName = new FrozenModelIdentity(ownerUserId, reference.providerId()).encode();
    String modelName = new FrozenModelIdentity(ownerUserId, reference.modelId()).encode();
    if (reference.wireModelId() == null || reference.wireModelId().isBlank()) {
      throw TurnRejection.of("invalid model wire ID: " + reference.modelName());
    }
    ModelDescriptor descriptor =
        new ModelDescriptor(
            providerName,
            modelName,
            reference.wireModelId(),
            parsed.inputModalities(),
            parsed.tools(),
            parsed.reasoning(),
            parsed.midConversationSystemMessages(),
            parsed.messageLevelEffort());
    return new MemberRuntime(reference.modelName(), providerType, parsed, descriptor, variant);
  }

  private static ProviderType providerType(String value) {
    try {
      return ProviderType.fromWireValue(value);
    } catch (IllegalArgumentException | NullPointerException error) {
      throw TurnRejection.of("invalid provider type");
    }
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
