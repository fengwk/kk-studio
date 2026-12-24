package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelDefaultVariantResolver;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryChanged;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;

import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** User-owned Agent catalog, reference validation and active configuration snapshots. */
@Service
public class AgentService {
  private static final String RESOURCE = "agent";

  private final AgentRepository repository;
  private final AgentReferenceResolver references;
  private final ModelRepository modelRepository;
  private final ModelRuntimeConfigParser modelConfigParser;
  private final AgentConfigValidator configValidator;
  private final AgentConfigCodec configCodec;
  private final AgentAccessQuery access;
  private final SharedAssetUsageQuery sharedAssetUsage;
  private final EnvironmentRepository environments;
  private final ApplicationEventPublisher events;
  private final EnvironmentRegistry environmentRegistry;

  public AgentService(
      AgentRepository repository,
      AgentReferenceResolver references,
      ModelRepository modelRepository,
      ModelRuntimeConfigParser modelConfigParser,
      AgentConfigValidator configValidator,
      AgentConfigCodec configCodec,
      AgentAccessQuery access,
      SharedAssetUsageQuery sharedAssetUsage,
      EnvironmentRepository environments,
      EnvironmentRegistry environmentRegistry,
      ApplicationEventPublisher events) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.references = Objects.requireNonNull(references, "references");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
    this.configValidator = Objects.requireNonNull(configValidator, "configValidator");
    this.configCodec = Objects.requireNonNull(configCodec, "configCodec");
    this.access = Objects.requireNonNull(access, "access");
    this.sharedAssetUsage = Objects.requireNonNull(sharedAssetUsage, "sharedAssetUsage");
    this.environments = Objects.requireNonNull(environments, "environments");
    this.environmentRegistry = Objects.requireNonNull(environmentRegistry, "environmentRegistry");
    this.events = Objects.requireNonNull(events, "events");
  }

  public List<AgentDTO> listAgents(UUID owner) {
    Map<UUID, Environment> names = environmentMap(owner);
    return repository.listAll(owner).stream().map(agent -> toDto(agent, names)).toList();
  }

  @Transactional
  public AgentDTO createAgent(UUID owner, AgentCreateDTO dto) {
    if (dto == null) {
      throw DomainException.validation(RESOURCE, "Agent body is required");
    }
    List<UUID> subagentIds = subagentIds(dto.getSubagentIds());
    UUID modelId = "builtin".equals(dto.getDriver()) ? dto.getDefaultModelId() : null;
    if (!references.lockAndValidateReferences(owner, modelId, subagentIds)) {
      throw DomainException.validation(
          RESOURCE, "model or active subagent reference is unavailable");
    }
    Agent agent = normalize(owner, UUID.randomUUID(), dto.getName(), dto, null, null);
    validateEnvironmentBinding(owner, null, agent);
    references.lockSkills(owner, agent.skillIds());
    try {
      repository.create(agent);
    } catch (DuplicateKeyException ex) {
      throw DomainException.duplicate(RESOURCE, "Agent name already exists", ex);
    }
    return toDto(repository.getById(owner, agent.id()));
  }

  public AgentDTO getAgent(UUID owner, UUID id) {
    return toDto(references.requireAgent(owner, id));
  }

  @Transactional
  public AgentDTO updateAgent(UUID owner, UUID agentId, AgentUpdateDTO dto) {
    if (dto == null || dto.getExpectedVersion() == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    Agent current = references.requireAgent(owner, agentId);
    ensureVersion(current, dto.getExpectedVersion());
    List<UUID> subagentIds = subagentIds(dto.getSubagentIds());
    UUID modelId = "builtin".equals(dto.getDriver()) ? dto.getDefaultModelId() : null;
    if (!references.lockMutationReferences(owner, current.id(), modelId, subagentIds)) {
      throw DomainException.validation(
          RESOURCE, "model or active subagent reference is unavailable");
    }
    Agent locked = repository.getById(owner, current.id());
    if (locked == null || locked.deleted()) {
      throw DomainException.notFound(RESOURCE);
    }
    ensureVersion(locked, dto.getExpectedVersion());
    List<UUID> removedSubagentIds =
        locked.subagentIds().stream().filter(id -> !subagentIds.contains(id)).toList();
    Agent updated = normalize(owner, locked.id(), locked.name(), dto, locked.createdAt(), locked);
    validateEnvironmentBinding(owner, locked, updated);
    references.lockSkills(owner, updated.skillIds());
    List<UUID> addedSubagentIds =
        updated.subagentIds().stream().filter(id -> !locked.subagentIds().contains(id)).toList();
    try {
      if (!repository.update(
          updated, dto.getExpectedVersion(), removedSubagentIds, addedSubagentIds)) {
        throw DomainException.versionConflict(RESOURCE, dto.getExpectedVersion(), locked.version());
      }
    } catch (DuplicateKeyException ex) {
      throw DomainException.duplicate(RESOURCE, "Agent name already exists", ex);
    }
    if (!removedSubagentIds.isEmpty()) {
      events.publishEvent(
          new PlatformAccessRevokedEvent.AgentDelegationRemoved(
              owner, locked.id(), removedSubagentIds));
    }
    Set<UUID> updatedSkills = Set.copyOf(updated.skillIds());
    if (locked.skillIds().stream().anyMatch(skill -> !updatedSkills.contains(skill))) {
      events.publishEvent(new SkillLibraryChanged(owner, false));
    }
    return toDto(repository.getById(owner, updated.id()));
  }

  @Transactional
  public void deleteAgent(UUID owner, UUID agentId, long expectedVersion) {
    Agent agent = repository.getByIdForUpdate(owner, agentId);
    if (agent == null || agent.deleted()) {
      throw DomainException.notFound(RESOURCE);
    }
    ensureVersion(agent, expectedVersion);
    references.ensureNotReferencedAsSubagent(owner, agent.id());
    List<UUID> sharedSpaceIds = sharedAssetUsage.sharedAgentSpaceIds(owner, agent.id());
    if (!repository.deleteOrSoftDelete(owner, agent.id(), expectedVersion)) {
      Agent actual = repository.getById(owner, agent.id());
      if (actual == null || actual.deleted()) {
        throw DomainException.notFound(RESOURCE);
      }
      throw DomainException.versionConflict(RESOURCE, expectedVersion, actual.version());
    }
    events.publishEvent(
        new PlatformAccessRevokedEvent.AssetUnavailable(
            AssetType.AGENT, agent.id(), owner, sharedSpaceIds));
  }

  /** Resolves the current Agent tools and active subagents without resolving its model. */
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public AgentRuntime resolveCurrentAgent(UUID agentId, UUID authorizedOwnerId) {
    var state = access.find(agentId).orElseThrow(() -> DomainException.notFound(RESOURCE));
    if (!authorizedOwnerId.equals(state.ownerUserId())
        || state.deleted()
        || !state.ownerEnabled()) {
      throw DomainException.notFound(RESOURCE);
    }
    Agent agent = requireActiveSnapshotAgent(repository.getById(authorizedOwnerId, agentId));
    return new AgentRuntime(
        agent, agent.ownerUserId(), agent.version(), null, null, subagents(agent), null);
  }

  /** Resolves the current Agent and selected model inside the caller's planning transaction. */
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public AgentRuntime resolveCurrentRuntime(
      UUID agentId, UUID authorizedOwnerId, ExecutionSelection modelOverride) {
    var state = access.find(agentId).orElseThrow(() -> DomainException.notFound(RESOURCE));
    if (!authorizedOwnerId.equals(state.ownerUserId())
        || state.deleted()
        || !state.ownerEnabled()) {
      throw DomainException.notFound(RESOURCE);
    }
    Agent agent = requireActiveSnapshotAgent(repository.getById(authorizedOwnerId, agentId));
    SnapshotSelection selection = selectSnapshot(agent, modelOverride);
    return runtime(agent, selection.model(), selection.variant(), modelOverride);
  }

  /** Resolves the selected default or overridden model under the same trusted Agent owner. */
  @Transactional
  public AgentRuntime resolveRuntime(
      UUID agentId,
      UUID expectedOwnerUserId,
      long expectedVersion,
      ExecutionSelection modelOverride) {
    Agent candidate = requireActiveSnapshotAgent(repository.getById(expectedOwnerUserId, agentId));
    ensureVersion(candidate, expectedVersion);
    SnapshotSelection selection = selectSnapshot(candidate, modelOverride);

    Agent agent =
        requireActiveSnapshotAgent(repository.getByIdForShare(expectedOwnerUserId, agentId));
    if (access.find(agentId).filter(state -> state.ownerEnabled()).isEmpty()) {
      throw DomainException.notFound(RESOURCE);
    }
    ensureVersion(agent, expectedVersion);
    Model selected = selection.model();
    if (selected != null) {
      Model locked = modelRepository.getByIdForShare(expectedOwnerUserId, selected.id());
      if (locked == null
          || locked.kind() != selected.kind()
          || locked.version() != selected.version()) {
        throw DomainException.conflict("TURN_SELECTION_CHANGED", "Selected model changed");
      }
      selected = locked;
    }
    return runtime(agent, selected, selection.variant(), modelOverride);
  }

  private static Agent requireActiveSnapshotAgent(Agent agent) {
    if (agent == null || agent.deleted()) {
      throw DomainException.notFound(RESOURCE);
    }
    return agent;
  }

  private List<AgentRuntime.SubagentRuntime> subagents(Agent agent) {
    List<AgentRuntime.SubagentRuntime> subagents = new ArrayList<>();
    for (UUID subagentId : agent.subagentIds()) {
      Agent subagent = repository.getById(agent.ownerUserId(), subagentId);
      if (subagent == null || subagent.deleted()) {
        throw DomainException.conflict(
            "AGENT_REFERENCE_UNAVAILABLE", "Agent references are no longer active");
      }
      subagents.add(
          new AgentRuntime.SubagentRuntime(
              subagent.id(), subagent.name(), subagent.description(), subagent.environmentId()));
    }
    return List.copyOf(subagents);
  }

  private SnapshotSelection selectSnapshot(Agent agent, ExecutionSelection modelOverride) {
    if (modelOverride != null && !agent.driver().equals(modelOverride.driver())) {
      throw DomainException.validation(RESOURCE, "model override does not match Agent driver");
    }
    if (!"builtin".equals(agent.driver())) {
      if (modelOverride != null) {
        validateLocalOverride(modelOverride);
      }
      return new SnapshotSelection(null, null);
    }
    Model model;
    String variant;
    if (modelOverride == null) {
      model = modelRepository.getById(agent.ownerUserId(), agent.defaultModelId());
      if (model == null) {
        throw DomainException.conflict(
            "AGENT_REFERENCE_UNAVAILABLE", "Agent references are no longer active");
      }
      variant = agent.variant();
    } else {
      BuiltinExecution.Selection selection;
      try {
        selection = BuiltinExecution.parse(modelOverride);
      } catch (IllegalArgumentException ex) {
        throw DomainException.validation(RESOURCE, "model override is invalid", ex);
      }
      model = modelRepository.getById(agent.ownerUserId(), selection.modelId());
      if (model == null || !agent.ownerUserId().equals(model.ownerUserId())) {
        throw DomainException.validation(RESOURCE, "model override is unavailable");
      }
      variant = selection.variant();
    }
    return new SnapshotSelection(model, effectiveVariant(model, variant));
  }

  /** The Agent keeps its own configuration; the Driver applies the separate override. */
  private AgentRuntime runtime(
      Agent agent, Model model, String variant, ExecutionSelection override) {
    validateSubagentSelection(agent.ownerUserId(), agent.subagentIds(), agent.environmentId());
    if (!repository.activeSubagents(agent.ownerUserId(), agent.subagentIds())) {
      throw DomainException.conflict(
          "AGENT_REFERENCE_UNAVAILABLE", "Agent references are no longer active");
    }
    AgentConfigDTO config = new AgentConfigDTO();
    config.setEnvironmentId(agent.environmentId());
    config.setTools(agent.tools());
    config.setSubagents(agent.subagentNames());
    configValidator.validate(config);
    if (model != null && model.kind() == ModelKind.GROUP) {
      model =
          model.toBuilder()
              .groupMembers(modelRepository.listGroupMembers(agent.ownerUserId(), model.id()))
              .build();
    }
    List<AgentRuntime.SubagentRuntime> subagents = subagents(agent);
    ExecutionSelection canonicalOverride = null;
    if (override != null) {
      canonicalOverride = model != null ? BuiltinExecution.of(model.id(), variant) : override;
    }
    return new AgentRuntime(
        agent, agent.ownerUserId(), agent.version(), model, variant, subagents, canonicalOverride);
  }

  private record SnapshotSelection(Model model, String variant) {}

  private void validateLocalOverride(ExecutionSelection selection) {
    JsonNode settings;
    try {
      settings = HarnessJson.STRICT_DECIMAL.readTree(selection.settingsJson());
    } catch (JacksonException error) {
      throw DomainException.validation(RESOURCE, "local model override is invalid", error);
    }
    if (settings == null || !settings.isObject()) {
      throw DomainException.validation(RESOURCE, "local model override must be an object");
    }
    Iterator<String> fields = settings.propertyNames().iterator();
    while (fields.hasNext()) {
      String field = fields.next();
      if (!"model".equals(field) && !"effort".equals(field)) {
        throw DomainException.validation(
            RESOURCE, "local model override contains an unknown field");
      }
    }
    String model = localOverrideValue(settings, "model");
    String effort = localOverrideValue(settings, "effort");
    if (model == null && effort == null) {
      throw DomainException.validation(RESOURCE, "local override must include model or effort");
    }
  }

  private String localOverrideValue(JsonNode settings, String field) {
    JsonNode value = settings.get(field);
    if (value == null) {
      return null;
    }
    if (!value.isTextual() || value.asText().isBlank()) {
      throw DomainException.validation(RESOURCE, "local override " + field + " must not be blank");
    }
    return value.asText();
  }

  /** Projects matching, unarchived Agents in input order; callers authorize the keys. */
  public List<AgentSharedProjection> sharedProjections(List<AgentSharedProjection.Key> keys) {
    return repository.sharedProjections(keys).stream()
        .map(
            agent ->
                new AgentSharedProjection(
                    agent.ownerId(),
                    agent.id(),
                    agent.name(),
                    agent.description(),
                    agent.driver(),
                    agent.environmentId(),
                    agent.runtime(),
                    agent.environmentName(),
                    agent.environmentId() == null
                        ? null
                        : environmentRegistry
                            .findReadyRoute(EnvironmentId.of(agent.environmentId()))
                            .isPresent()))
        .toList();
  }

  /**
   * Statically validates a portable Agent, whose skills are names until the import resolves them.
   */
  public void validateImport(
      String name, AgentEditablePropertiesDTO properties, List<String> skillNames) {
    validateName(name);
    if (properties == null) {
      throw DomainException.validation(RESOURCE, "Agent properties are required");
    }
    String driver = properties.getDriver();
    if (!"builtin".equals(driver) && !"local".equals(driver)) {
      throw DomainException.validation(RESOURCE, "driver must be builtin or local");
    }
    List<String> tools = nullableStrings("tools", properties.getTools());
    try {
      AgentSkillNames.validateAll(skillNames);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage(), error);
    }
    List<UUID> subagents = subagentIds(properties.getSubagentIds());
    if ("builtin".equals(driver)) {
      if (properties.getRuntime() != null
          || properties.getModel() != null
          || properties.getEffort() != null
          || properties.getNativeAgent() != null
          || properties.getEnvironmentId() != null
          || (properties.getLaunchArgs() != null && !properties.getLaunchArgs().isEmpty())) {
        throw DomainException.validation(
            RESOURCE, "builtin Agent cannot define local runtime fields");
      }
      return;
    }
    if (properties.getDefaultModelId() != null
        || properties.getVariant() != null
        || properties.getSystemPrompt() != null
        || !tools.isEmpty()
        || !subagents.isEmpty()) {
      throw DomainException.validation(RESOURCE, "local Agent cannot define builtin fields");
    }
    List<String> launchArgs = nullableStrings("launchArgs", properties.getLaunchArgs());
    validateLocalRuntime(
        properties.getRuntime(),
        trim(properties.getNativeAgent()),
        launchArgs,
        !skillNames.isEmpty() || properties.isUseProjectSkills());
  }

  private Map<UUID, Environment> environmentMap(UUID owner) {
    return environments.listNewestFirst(owner).stream()
        .collect(Collectors.toMap(Environment::getId, Function.identity()));
  }

  public AgentDTO toDto(Agent agent) {
    return toDto(agent, environmentMap(agent.ownerUserId()));
  }

  private AgentDTO toDto(Agent agent, Map<UUID, Environment> environmentNames) {
    AgentDTO dto = new AgentDTO();
    dto.setId(agent.id());
    dto.setName(agent.name());
    dto.setDescription(agent.description());
    dto.setDriver(agent.driver());
    dto.setEnvironmentId(agent.environmentId());
    Environment environment = environmentNames.get(agent.environmentId());
    if (environment != null) {
      dto.setEnvironmentName(environment.getName());
      dto.setEnvironmentReady(
          environmentRegistry.findReadyRoute(EnvironmentId.of(environment.getId())).isPresent());
    }
    dto.setSystemPrompt(agent.systemPrompt());
    dto.setDefaultModelId(agent.defaultModelId());
    dto.setVariant(agent.variant());
    dto.setTools(agent.tools());
    dto.setSkillIds(agent.skillIds());
    dto.setUseProjectSkills(agent.useProjectSkills());
    dto.setSubagentIds(agent.subagentIds());
    dto.setRuntime(agent.runtime());
    dto.setModel(agent.model());
    dto.setEffort(agent.effort());
    dto.setNativeAgent(agent.nativeAgent());
    dto.setLaunchArgs(agent.launchArgs());
    if (!agent.deleted()) {
      dto.setSharedSpaceCount(
          sharedAssetUsage.visibleSharedAgentCount(agent.ownerUserId(), agent.id()));
    }
    dto.setVersion(agent.version());
    dto.setCreatedAt(agent.createdAt());
    dto.setUpdatedAt(agent.updatedAt());
    return dto;
  }

  private Agent normalize(
      UUID owner,
      UUID id,
      String name,
      AgentEditablePropertiesDTO dto,
      Instant createdAt,
      Agent old) {
    if (dto == null) {
      throw DomainException.validation(RESOURCE, "Agent body is required");
    }
    name = validateName(name);
    String driver = dto.getDriver();
    if (!"builtin".equals(driver) && !"local".equals(driver)) {
      throw DomainException.validation(RESOURCE, "driver must be builtin or local");
    }
    String description = trim(dto.getDescription());
    List<String> tools = nullableStrings("tools", dto.getTools());
    List<UUID> skillIds = skillIds(dto.getSkillIds());
    List<UUID> subagents = subagentIds(dto.getSubagentIds());
    validateSubagentSelection(
        owner, subagents, "local".equals(driver) ? dto.getEnvironmentId() : null);
    if (subagents.contains(id)) {
      throw DomainException.validation(RESOURCE, "Agent cannot reference itself as a subagent");
    }
    String systemPrompt = null, runtime = null, model = null, effort = null, nativeAgent = null;
    UUID modelId = null;
    String variant = null;
    if ("builtin".equals(driver)) {
      if (dto.getRuntime() != null
          || dto.getModel() != null
          || dto.getEffort() != null
          || dto.getNativeAgent() != null
          || dto.getEnvironmentId() != null
          || (dto.getLaunchArgs() != null && !dto.getLaunchArgs().isEmpty())) {
        throw DomainException.validation(
            RESOURCE, "builtin Agent cannot define local runtime fields");
      }
      modelId = dto.getDefaultModelId();
      if (modelId == null) {
        throw DomainException.validation(RESOURCE, "defaultModelId is required for builtin Agents");
      }
      systemPrompt = trim(dto.getSystemPrompt());
      variant = trim(dto.getVariant());
      effectiveVariant(owner, modelId, variant);
      AgentConfigDTO config = new AgentConfigDTO();
      config.setTools(tools);
      config.setSubagents(List.of());
      try {
        configValidator.validate(config);
        configCodec.encode(config);
      } catch (IllegalArgumentException ex) {
        throw DomainException.validation(RESOURCE, ex.getMessage(), ex);
      }
    } else {
      if (dto.getDefaultModelId() != null
          || dto.getVariant() != null
          || dto.getSystemPrompt() != null
          || !tools.isEmpty()
          || !subagents.isEmpty()) {
        throw DomainException.validation(RESOURCE, "local Agent cannot define builtin fields");
      }
      runtime = dto.getRuntime();
      model = trim(dto.getModel());
      effort = trim(dto.getEffort());
      nativeAgent = trim(dto.getNativeAgent());
      List<String> args = nullableStrings("launchArgs", dto.getLaunchArgs());
      validateLocalRuntime(
          runtime, nativeAgent, args, !skillIds.isEmpty() || dto.isUseProjectSkills());
      if (dto.getEnvironmentId() == null) {
        throw DomainException.validation(RESOURCE, "environmentId is required for local Agents");
      }
      AgentConfigDTO config = new AgentConfigDTO();
      config.setEnvironmentId(dto.getEnvironmentId());
      config.setTools(List.of());
      config.setSubagents(List.of());
      try {
        configValidator.validate(config);
        configCodec.encode(config);
      } catch (IllegalArgumentException ex) {
        throw DomainException.validation(RESOURCE, ex.getMessage(), ex);
      }
      return Agent.builder()
          .id(id)
          .ownerUserId(owner)
          .name(name)
          .description(description)
          .driver(driver)
          .environmentId(dto.getEnvironmentId())
          .defaultModelId(null)
          .systemPrompt(null)
          .variant(null)
          .tools(List.of())
          .skillIds(skillIds)
          .useProjectSkills(dto.isUseProjectSkills())
          .subagentIds(List.of())
          .runtime(runtime)
          .model(model)
          .effort(effort)
          .nativeAgent(nativeAgent)
          .launchArgs(args)
          .configJson("{}")
          .version(old == null ? 0L : old.version())
          .createdAt(createdAt)
          .build();
    }
    return Agent.builder()
        .id(id)
        .ownerUserId(owner)
        .name(name)
        .description(description)
        .driver(driver)
        .environmentId(null)
        .defaultModelId(modelId)
        .systemPrompt(systemPrompt)
        .variant(variant)
        .tools(tools)
        .skillIds(skillIds)
        .useProjectSkills(dto.isUseProjectSkills())
        .subagentIds(subagents)
        .runtime(null)
        .model(null)
        .effort(null)
        .nativeAgent(null)
        .launchArgs(List.of())
        .configJson("{}")
        .version(old == null ? 0L : old.version())
        .createdAt(createdAt)
        .build();
  }

  private String effectiveVariant(UUID owner, UUID modelId, String requestedVariant) {
    Model model = modelRepository.getById(owner, modelId);
    if (model == null || !owner.equals(model.ownerUserId())) {
      throw DomainException.validation(RESOURCE, "default model is unavailable");
    }
    return effectiveVariant(model, requestedVariant);
  }

  private String effectiveVariant(Model model, String requestedVariant) {
    if (model.kind() != ModelKind.MODEL) {
      if (requestedVariant != null) {
        throw DomainException.validation(RESOURCE, "model group does not accept a variant");
      }
      return null;
    }
    try {
      return ModelDefaultVariantResolver.resolveConfiguredVariant(
          model.name(), requestedVariant, modelConfigParser.decode(model.configJson()));
    } catch (IllegalArgumentException | IllegalStateException ex) {
      throw DomainException.validation(RESOURCE, ex.getMessage(), ex);
    }
  }

  private void validateSubagentSelection(UUID owner, List<UUID> ids, UUID parentEnvironment) {
    Set<String> names = new HashSet<>();
    for (UUID id : ids) {
      Agent child = references.requireAgent(owner, id);
      String key =
          Normalizer.normalize(child.name(), Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
      if (!names.add(key)) {
        throw DomainException.validation(
            RESOURCE, "Subagent names must be unique within one parent Agent");
      }
      if (parentEnvironment != null
          && child.environmentId() != null
          && !parentEnvironment.equals(child.environmentId())) {
        throw DomainException.validation(
            RESOURCE, "Local subagent Environment must match the parent execution Environment");
      }
    }
  }

  private static List<UUID> subagentIds(List<UUID> values) {
    if (values == null) {
      return List.of();
    }
    List<UUID> result = new ArrayList<>();
    for (UUID value : values) {
      if (value == null) {
        throw DomainException.validation(RESOURCE, "subagentIds must not contain null items");
      }
      result.add(value);
    }
    List<UUID> sorted = result.stream().distinct().sorted().toList();
    if (sorted.size() != result.size()) {
      throw DomainException.validation(RESOURCE, "subagentIds must not contain duplicates");
    }
    return sorted;
  }

  private static void validateLocalRuntime(
      String runtime, String nativeAgent, List<String> launchArgs, boolean usesSkills) {
    if (runtime == null || !LocalRuntimeIds.ALL.contains(runtime)) {
      throw DomainException.validation(RESOURCE, "unsupported local Agent runtime");
    }
    if (nativeAgent != null && !"claude".equals(runtime)) {
      throw DomainException.validation(RESOURCE, "nativeAgent is supported only by claude");
    }
    if (LocalRuntimeIds.NO_LAUNCH_ARGS.contains(runtime) && !launchArgs.isEmpty()) {
      throw DomainException.validation(RESOURCE, runtime + " runtime does not accept launchArgs");
    }
    if (usesSkills && LocalRuntimeIds.NO_SKILLS.contains(runtime)) {
      throw DomainException.validation(
          RESOURCE, runtime + " runtime does not support Agent skills");
    }
  }

  private void validateEnvironmentBinding(UUID owner, Agent previous, Agent current) {
    if (!"local".equals(current.driver())) {
      return;
    }
    UUID environmentId = current.environmentId();
    if (previous != null
        && "local".equals(previous.driver())
        && environmentId.equals(previous.environmentId())) {
      // Retain an existing binding even when the Environment is offline or has been removed.
      return;
    }
    if (environments.findOwned(owner, environmentId, false) == null) {
      throw DomainException.validation(RESOURCE, "environmentId is unavailable");
    }
  }

  /** The selection order is significant and kept as submitted. */
  private static List<UUID> skillIds(List<UUID> values) {
    if (values == null) {
      return List.of();
    }
    if (values.size() > AgentSkillNames.MAX_NAMES) {
      throw DomainException.validation(
          RESOURCE, "skillIds must contain at most " + AgentSkillNames.MAX_NAMES + " items");
    }
    Set<UUID> unique = new HashSet<>();
    for (UUID value : values) {
      if (value == null) {
        throw DomainException.validation(RESOURCE, "skillIds must not contain null items");
      }
      if (!unique.add(value)) {
        throw DomainException.validation(RESOURCE, "skillIds must not contain duplicates");
      }
    }
    return List.copyOf(values);
  }

  private static List<String> nullableStrings(String field, List<String> values) {
    if (values == null) {
      return List.of();
    }
    for (String value : values) {
      if (value == null) {
        throw DomainException.validation(RESOURCE, field + " must not contain null items");
      }
    }
    return List.copyOf(values);
  }

  private static String validateName(String name) {
    if (name == null
        || name.isBlank()
        || !name.equals(name.strip())
        || name.length() > 64
        || name.contains("/")) {
      throw DomainException.validation(RESOURCE, "invalid Agent name");
    }
    return name;
  }

  private static String trim(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return value.trim();
  }

  private static void ensureVersion(Agent agent, long expected) {
    if (agent.version() != expected) {
      throw DomainException.versionConflict(RESOURCE, expected, agent.version());
    }
  }
}
