package fun.fengwk.kkstudio.platform.catalog.model;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.PromptCacheCapabilities;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCapabilitiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.PromptCacheOptionDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.persistence.PostgresqlIntegrityViolationClassifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Owner-scoped Model and Model Group CRUD with provider/member locking, reference validation and
 * optimistic version checks.
 *
 * <p>MODEL 配置的 JSON 形状委托给 {@link ModelRuntimeConfigParser}，组配置委托给 {@link
 * ModelGroupConfigCodec}；组的只读能力摘要由 {@link ModelGroupConfigDerivation} 从成员派生。
 */
@Service
public class ModelService {

  private static final String RESOURCE = "model";
  private static final String PROVIDER_RESOURCE = "provider";
  private static final int NAME_MAX_LENGTH = 128;
  private static final int MODEL_ID_MAX_LENGTH = 256;

  private final ModelRepository repository;
  private final ProviderRepository providerRepository;
  private final AgentEditableSupport editableSupport;
  private final ModelRuntimeConfigParser runtimeConfigParser;
  private final ModelGroupConfigCodec groupCodec;

  public ModelService(
      ModelRepository repository,
      ProviderRepository providerRepository,
      AgentEditableSupport editableSupport,
      ModelRuntimeConfigParser runtimeConfigParser,
      ModelGroupConfigCodec groupCodec) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.providerRepository = Objects.requireNonNull(providerRepository, "providerRepository");
    this.editableSupport = Objects.requireNonNull(editableSupport, "editableSupport");
    this.runtimeConfigParser = Objects.requireNonNull(runtimeConfigParser, "runtimeConfigParser");
    this.groupCodec = Objects.requireNonNull(groupCodec, "groupCodec");
  }

  public List<ModelDTO> listModels(UUID ownerUserId) {
    return repository.listAll(ownerUserId).stream()
        .map(model -> toDto(ownerUserId, model))
        .toList();
  }

  public ModelDTO getModel(UUID ownerUserId, String modelName) {
    String name = canonicalName(modelName);
    Model model = repository.getByName(ownerUserId, name);
    if (model == null) {
      throw DomainException.notFound(RESOURCE);
    }
    return toDto(ownerUserId, model);
  }

  /** Resolves draft capabilities without requiring a persisted Model. */
  public ModelCapabilitiesDTO capabilities(UUID ownerUserId, String providerName, String modelId) {
    Provider provider = providerRepository.getByName(ownerUserId, providerName);
    if (provider == null) {
      throw DomainException.notFound(PROVIDER_RESOURCE);
    }
    if (modelId == null || modelId.isBlank() || !modelId.equals(modelId.strip())) {
      throw DomainException.validation(
          RESOURCE, "modelId must be non-blank without surrounding whitespace");
    }
    if (modelId.length() > MODEL_ID_MAX_LENGTH) {
      throw DomainException.validation(
          RESOURCE, "modelId exceeds maximum length: " + MODEL_ID_MAX_LENGTH);
    }
    PromptCacheCapabilities capabilities =
        PromptCacheCapabilities.resolve(provider.providerType(), provider.baseUrl(), modelId);
    ModelCapabilitiesDTO dto = new ModelCapabilitiesDTO();
    dto.setPromptCacheOptions(
        capabilities.options().stream()
            .map(
                option -> {
                  PromptCacheOptionDTO optionDTO = new PromptCacheOptionDTO();
                  optionDTO.setRetention(option.retention());
                  optionDTO.setTtlSeconds(option.ttlSeconds());
                  optionDTO.setWriteMultiplier(option.writeMultiplier());
                  return optionDTO;
                })
            .toList());
    dto.setDefaultPromptCacheRetention(capabilities.defaultRetention());
    dto.setPromptCacheState(capabilities.promptCacheState());
    return dto;
  }

  @Transactional
  public ModelDTO createModel(UUID ownerUserId, ModelCreateDTO createDTO) {
    Mutation mutation = mutation(createDTO);
    Map<String, Model> members = Map.of();
    if (mutation.kind() == ModelKind.MODEL) {
      mutation = lockProviderAndValidate(ownerUserId, mutation);
    } else {
      members = lockMembers(ownerUserId, null, mutation.group());
      validateMembers(ownerUserId, mutation.group(), members);
    }
    Model model =
        Model.builder()
            .id(UUID.randomUUID())
            .ownerUserId(ownerUserId)
            .name(mutation.name())
            .kind(mutation.kind())
            .providerId(mutation.providerId())
            .providerName(mutation.providerName())
            .modelId(mutation.modelId())
            .description(mutation.description())
            .configJson(mutation.configJson())
            .groupConfigJson(mutation.groupConfigJson())
            .build();
    try {
      if (!repository.create(ownerUserId, model)) {
        throw new IllegalStateException("create model failed");
      }
    } catch (DuplicateKeyException error) {
      throw DomainException.duplicate(
          RESOURCE, RESOURCE + " name already exists: " + model.name(), error);
    } catch (DataIntegrityViolationException error) {
      if (PostgresqlIntegrityViolationClassifier.isForeignKeyViolation(error)) {
        throw DomainException.notFound(PROVIDER_RESOURCE);
      }
      throw error;
    }
    if (model.kind() == ModelKind.GROUP) {
      persistMembers(ownerUserId, model.id(), mutation.group(), members);
    }
    return toDto(ownerUserId, repository.getById(ownerUserId, model.id()));
  }

  @Transactional
  public ModelDTO updateModel(UUID ownerUserId, String modelName, ModelUpdateDTO updateDTO) {
    Long expected = expectedVersion(updateDTO);
    if (expected == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    String name = canonicalName(modelName);
    Mutation mutation = mutation(updateDTO);
    Model groupCandidate = null;
    Map<String, Model> members = Map.of();
    if (mutation.kind() == ModelKind.MODEL) {
      mutation = lockProviderAndValidate(ownerUserId, mutation);
    } else {
      groupCandidate = repository.getByName(ownerUserId, name);
      if (groupCandidate == null) {
        throw DomainException.notFound(RESOURCE);
      }
      if (groupCandidate.kind() != ModelKind.GROUP) {
        throw DomainException.validation(RESOURCE, "model type cannot be changed");
      }
      ensureExpectedVersion(groupCandidate, expected);
      members = lockMembers(ownerUserId, groupCandidate, mutation.group());
    }
    Model current = requireModelForUpdate(ownerUserId, name);
    ensureExpectedVersion(current, expected);
    if (groupCandidate != null && !groupCandidate.id().equals(current.id())) {
      throw DomainException.conflict("MODEL_CHANGED", "Model group changed during update");
    }
    if (current.kind() != mutation.kind()) {
      throw DomainException.validation(RESOURCE, "model type cannot be changed");
    }
    if (mutation.kind() == ModelKind.MODEL) {
      for (String removedVariant : removedVariants(current.configJson(), mutation.configJson())) {
        if (repository.hasVariantReferences(ownerUserId, current.id(), removedVariant)) {
          throw DomainException.inUse(
              RESOURCE,
              "model variant is still referenced: " + name + " variant=" + removedVariant);
        }
      }
    } else {
      validateMembers(ownerUserId, mutation.group(), members);
    }
    Model model =
        current.toBuilder()
            .name(mutation.name())
            .providerId(mutation.providerId())
            .providerName(mutation.providerName())
            .modelId(mutation.modelId())
            .description(mutation.description())
            .configJson(mutation.configJson())
            .groupConfigJson(mutation.groupConfigJson())
            .build();
    ModelGroupConfigDTO group = mutation.group();
    boolean membersChanged =
        group != null
            && !group.getMembers().equals(repository.listGroupMembers(ownerUserId, model.id()));
    persist(ownerUserId, model, expected);
    if (membersChanged) {
      persistMembers(ownerUserId, model.id(), group, members);
    }
    Model saved = repository.getById(ownerUserId, model.id());
    return group == null ? toDto(ownerUserId, saved) : toGroupDto(ownerUserId, saved, group);
  }

  /** Applies an ID-based versioned update and translates persistence conflicts to domain errors. */
  private void persist(UUID ownerUserId, Model model, long expected) {
    try {
      if (!repository.updateByName(ownerUserId, model, expected)) {
        Model reread = repository.getById(ownerUserId, model.id());
        if (reread == null) {
          throw DomainException.notFound(RESOURCE);
        }
        throw DomainException.versionConflict(RESOURCE, expected, reread.version());
      }
    } catch (DuplicateKeyException error) {
      throw DomainException.duplicate(
          RESOURCE, RESOURCE + " name already exists: " + model.name(), error);
    } catch (DataIntegrityViolationException error) {
      if (PostgresqlIntegrityViolationClassifier.isForeignKeyViolation(error)) {
        throw DomainException.notFound(PROVIDER_RESOURCE);
      }
      throw error;
    }
  }

  @Transactional
  public void deleteModel(UUID ownerUserId, String modelName, long expected) {
    String name = canonicalName(modelName);
    Model model = requireModelForUpdate(ownerUserId, name);
    ensureExpectedVersion(model, expected);
    if (repository.hasAgents(ownerUserId, model.id())) {
      throw DomainException.inUse(RESOURCE, RESOURCE + " in use by agents: " + name);
    }
    if (repository.hasGroupsReferencing(ownerUserId, model.id())) {
      throw DomainException.inUse(RESOURCE, RESOURCE + " in use by model groups: " + name);
    }
    if (!repository.deleteByName(ownerUserId, name, expected)) {
      Model reread = repository.getByName(ownerUserId, name);
      if (reread == null) {
        throw DomainException.notFound(RESOURCE);
      }
      throw DomainException.versionConflict(RESOURCE, expected, reread.version());
    }
  }

  /** 与写入共用字段、结构化配置与组结构校验，不读写数据库。 */
  public void validateImport(String name, ModelCreateDTO properties) {
    canonicalName(name);
    mutation(properties);
  }

  /** 将 model 行映射为公开 DTO；GROUP 的 config 是从成员派生的只读能力摘要，不承载组级价格或 Variant。 */
  public ModelDTO toDto(UUID ownerUserId, Model model) {
    if (model.kind() == ModelKind.MODEL) {
      SingleModelDTO dto = new SingleModelDTO();
      dto.setId(model.id());
      dto.setName(model.name());
      dto.setDescription(model.description());
      dto.setProviderName(model.providerName());
      dto.setModelId(model.modelId());
      dto.setConfig(decodeConfig(model));
      dto.setVersion(model.version());
      dto.setCreatedAt(model.createdAt());
      dto.setUpdatedAt(model.updatedAt());
      return dto;
    }
    return toGroupDto(ownerUserId, model, decodeGroup(ownerUserId, model));
  }

  private ModelGroupDTO toGroupDto(UUID ownerUserId, Model model, ModelGroupConfigDTO group) {
    ModelGroupDTO dto = new ModelGroupDTO();
    dto.setId(model.id());
    dto.setName(model.name());
    dto.setDescription(model.description());
    dto.setGroup(group);
    dto.setConfig(deriveGroupConfig(ownerUserId, group));
    dto.setVersion(model.version());
    dto.setCreatedAt(model.createdAt());
    dto.setUpdatedAt(model.updatedAt());
    return dto;
  }

  private Model requireModelForUpdate(UUID ownerUserId, String name) {
    Model model = repository.getByNameForUpdate(ownerUserId, name);
    if (model == null) {
      throw DomainException.notFound(RESOURCE);
    }
    return model;
  }

  private Provider requireProviderForUpdate(UUID ownerUserId, String providerName) {
    Provider provider = providerRepository.getByNameForUpdate(ownerUserId, providerName);
    if (provider == null) {
      throw DomainException.notFound(PROVIDER_RESOURCE);
    }
    return provider;
  }

  /** Validates cache intents with the same protocol/endpoint/model decision used by Config Sync. */
  public static void validateVariantCapabilities(
      String providerName,
      ProviderType providerType,
      String endpoint,
      String modelId,
      ModelConfigDTO config) {
    PromptCacheCapabilities capabilities =
        PromptCacheCapabilities.resolve(providerType, endpoint, modelId);
    for (ModelVariantDTO variant : config.getVariants()) {
      PromptCacheRetention retention = variant.getPromptCacheRetention();
      if (retention == null) {
        throw DomainException.validation(
            RESOURCE, "promptCacheRetention is required for variant: " + variant.getId());
      }
      if (!capabilities.supports(retention)
          && !(capabilities.options().isEmpty() && retention == capabilities.defaultRetention())) {
        throw DomainException.validation(
            RESOURCE,
            "provider "
                + providerName
                + " does not support prompt cache retention "
                + retention
                + " for model "
                + modelId
                + " variant: "
                + variant.getId());
      }
    }
  }

  private Mutation lockProviderAndValidate(UUID ownerUserId, Mutation mutation) {
    Provider provider = requireProviderForUpdate(ownerUserId, mutation.providerName());
    ModelConfigDTO config = decodeConfig(mutation.configJson());
    validateVariantCapabilities(
        provider.name(), provider.providerType(), provider.baseUrl(), mutation.modelId(), config);
    return new Mutation(
        mutation.name(),
        mutation.kind(),
        mutation.providerName(),
        provider.id(),
        mutation.modelId(),
        mutation.description(),
        mutation.configJson(),
        mutation.groupConfigJson(),
        mutation.group());
  }

  /** Lock the old and new single-model members in UUID order before locking the group. */
  private Map<String, Model> lockMembers(
      UUID ownerUserId, Model existing, ModelGroupConfigDTO group) {
    List<String> names =
        group.getMembers().stream().map(ModelGroupMemberDTO::getModelName).distinct().toList();
    return repository
        .lockMembers(ownerUserId, existing == null ? null : existing.id(), names)
        .stream()
        .collect(Collectors.toMap(Model::name, Function.identity()));
  }

  /** 成员必须是已存在的单 MODEL，Variant 由该 Model 当前 config 声明，且成员之间存在共同输入模态。 */
  private void validateMembers(
      UUID ownerUserId, ModelGroupConfigDTO group, Map<String, Model> locked) {
    List<ModelConfigDTO> memberConfigs = new ArrayList<>();
    for (int index = 0; index < group.getMembers().size(); index++) {
      ModelGroupMemberDTO member = group.getMembers().get(index);
      String path = "group.members[" + index + "]";
      Model model = locked.get(member.getModelName());
      if (model == null) {
        Model found = repository.getByName(ownerUserId, member.getModelName());
        if (found != null && found.kind() == ModelKind.GROUP) {
          throw DomainException.validation(
              RESOURCE, path + ".modelName must reference a MODEL, not a GROUP");
        }
        throw DomainException.validation(
            RESOURCE, path + ".modelName references an unknown model: " + member.getModelName());
      }
      ModelConfigDTO config;
      try {
        config = runtimeConfigParser.decode(model.configJson());
      } catch (IllegalArgumentException error) {
        throw DomainException.validation(
            RESOURCE, path + ".modelName has an invalid config: " + error.getMessage(), error);
      }
      boolean declared =
          config.getVariants().stream()
              .anyMatch(variant -> variant.getId().equals(member.getVariant()));
      if (!declared) {
        throw DomainException.validation(
            RESOURCE,
            path
                + ".variant is not declared by model "
                + member.getModelName()
                + ": "
                + member.getVariant());
      }
      memberConfigs.add(config);
    }
    try {
      ModelGroupConfigDerivation.derive(memberConfigs);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage(), error);
    }
  }

  /** 更新后从 config 中删掉的 Variant；调用方据此拒绝仍被 Agent/组引用的删除。 */
  private List<String> removedVariants(String previousConfigJson, String nextConfigJson) {
    ModelConfigDTO before = runtimeConfigParser.decode(previousConfigJson);
    ModelConfigDTO after = runtimeConfigParser.decode(nextConfigJson);
    List<String> removed = new ArrayList<>();
    for (ModelVariantDTO variant : before.getVariants()) {
      boolean retained =
          after.getVariants().stream()
              .anyMatch(candidate -> candidate.getId().equals(variant.getId()));
      if (!retained) {
        removed.add(variant.getId());
      }
    }
    return removed;
  }

  private ModelConfigDTO decodeConfig(Model model) {
    if (model.configJson() == null || model.configJson().isBlank()) {
      throw DomainException.validation(RESOURCE, "model config is required: " + model.name());
    }
    return runtimeConfigParser.decode(model.configJson());
  }

  private ModelConfigDTO decodeConfig(String configJson) {
    if (configJson == null || configJson.isBlank()) {
      throw DomainException.validation(RESOURCE, "model config is required");
    }
    return runtimeConfigParser.decode(configJson);
  }

  private ModelGroupConfigDTO decodeGroup(UUID ownerUserId, Model model) {
    if (model.groupConfigJson() == null || model.groupConfigJson().isBlank()) {
      throw DomainException.validation(RESOURCE, "model group config is required: " + model.name());
    }
    return decodeStoredGroup(ownerUserId, model, model.groupConfigJson());
  }

  /** 持久化的组配置必须由写入路径保证合法：损坏时按内部错误处理，而不是请求错误。 */
  private ModelGroupConfigDTO decodeStoredGroup(
      UUID ownerUserId, Model model, String groupConfigJson) {
    try {
      return groupCodec.decode(
          groupConfigJson, repository.listGroupMembers(ownerUserId, model.id()));
    } catch (DomainException error) {
      throw new IllegalStateException(
          "stored model group config is invalid: " + model.name(), error);
    }
  }

  private void persistMembers(
      UUID ownerUserId, UUID groupId, ModelGroupConfigDTO group, Map<String, Model> locked) {
    List<UUID> memberIds = new ArrayList<>(group.getMembers().size());
    List<String> variants = new ArrayList<>(group.getMembers().size());
    for (ModelGroupMemberDTO member : group.getMembers()) {
      memberIds.add(locked.get(member.getModelName()).id());
      variants.add(member.getVariant());
    }
    repository.replaceGroupMembers(ownerUserId, groupId, memberIds, variants);
  }

  private ModelConfigDTO deriveGroupConfig(UUID ownerUserId, ModelGroupConfigDTO group) {
    List<ModelConfigDTO> members = new ArrayList<>(group.getMembers().size());
    for (ModelGroupMemberDTO member : group.getMembers()) {
      Model memberModel = repository.getByName(ownerUserId, member.getModelName());
      if (memberModel == null || memberModel.kind() != ModelKind.MODEL) {
        throw DomainException.validation(
            RESOURCE, "group member model is missing: " + member.getModelName());
      }
      members.add(decodeConfig(memberModel));
    }
    try {
      return ModelGroupConfigDerivation.derive(members);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage(), error);
    }
  }

  private static void ensureExpectedVersion(Model model, long expected) {
    if (model.version() != expected) {
      throw DomainException.versionConflict(RESOURCE, expected, model.version());
    }
  }

  private static Long expectedVersion(ModelUpdateDTO updateDTO) {
    if (updateDTO == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " body must not be null");
    }
    return updateDTO.getExpectedVersion();
  }

  private Mutation mutation(ModelCreateDTO properties) {
    if (properties == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " body must not be null");
    }
    return switch (properties) {
      case SingleModelCreateDTO single -> modelMutation(
          single.getName(),
          single.getDescription(),
          single.getProviderName(),
          single.getModelId(),
          single.getConfig());
      case ModelGroupCreateDTO group -> groupMutation(
          group.getName(), group.getDescription(), group.getGroup());
    };
  }

  private Mutation mutation(ModelUpdateDTO properties) {
    if (properties == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " body must not be null");
    }
    return switch (properties) {
      case SingleModelUpdateDTO single -> modelMutation(
          single.getName(),
          single.getDescription(),
          single.getProviderName(),
          single.getModelId(),
          single.getConfig());
      case ModelGroupUpdateDTO group -> groupMutation(
          group.getName(), group.getDescription(), group.getGroup());
    };
  }

  private Mutation modelMutation(
      String rawName,
      String rawDescription,
      String providerName,
      String rawModelId,
      ModelConfigDTO config) {
    String name = canonicalName(rawName);
    editableSupport.validateMaxLength(RESOURCE, "name", name, NAME_MAX_LENGTH);
    if (providerName == null || providerName.isBlank()) {
      throw DomainException.validation(RESOURCE, "providerName must not be blank");
    }
    if (!providerName.equals(providerName.strip())) {
      throw DomainException.validation(
          RESOURCE, "providerName must not contain surrounding whitespace");
    }
    String modelId = editableSupport.trimToNull(rawModelId);
    if (modelId == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " modelId must not be blank");
    }
    if (!rawModelId.equals(modelId)) {
      throw DomainException.validation(
          RESOURCE, RESOURCE + " modelId must not contain surrounding whitespace");
    }
    editableSupport.validateMaxLength(RESOURCE, "modelId", modelId, MODEL_ID_MAX_LENGTH);
    if (config == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " config must not be null");
    }
    String configJson;
    try {
      configJson = runtimeConfigParser.encode(config);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage(), error);
    }
    return new Mutation(
        name,
        ModelKind.MODEL,
        providerName,
        null,
        modelId,
        editableSupport.trimToNull(rawDescription),
        configJson,
        null,
        null);
  }

  private Mutation groupMutation(String rawName, String rawDescription, ModelGroupConfigDTO group) {
    String name = canonicalName(rawName);
    editableSupport.validateMaxLength(RESOURCE, "name", name, NAME_MAX_LENGTH);
    if (group == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " group must not be null");
    }
    String groupConfigJson = groupCodec.encode(group);
    return new Mutation(
        name,
        ModelKind.GROUP,
        null,
        null,
        null,
        editableSupport.trimToNull(rawDescription),
        null,
        groupConfigJson,
        group);
  }

  private static String canonicalName(String name) {
    if (name == null || name.isBlank()) {
      throw DomainException.validation(RESOURCE, RESOURCE + " name must not be blank");
    }
    if (!name.equals(name.strip())) {
      throw DomainException.validation(
          RESOURCE, RESOURCE + " name must not contain surrounding whitespace");
    }
    return name;
  }

  /** 已规范化的写入内容；GROUP 额外携带已通过结构校验的组 DTO，避免后续再从 JSON 解码重复校验。 */
  private record Mutation(
      String name,
      ModelKind kind,
      String providerName,
      UUID providerId,
      String modelId,
      String description,
      String configJson,
      String groupConfigJson,
      ModelGroupConfigDTO group) {}
}
