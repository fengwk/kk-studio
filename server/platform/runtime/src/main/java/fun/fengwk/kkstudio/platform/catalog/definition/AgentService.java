package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelDefaultVariantResolver;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.skill.AgentSkillNames;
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
  private final AgentAccessQuery access;
  private final SharedAssetUsageQuery sharedAssetUsage;
  private final EnvironmentRepository environments;
  private final ApplicationEventPublisher events;
  private final EnvironmentRegistry environmentRegistry;

  private final IdGenerator idGenerator;

  public AgentService(
      AgentRepository repository,
      AgentReferenceResolver references,
      ModelRepository modelRepository,
      ModelRuntimeConfigParser modelConfigParser,
      AgentConfigValidator configValidator,
      AgentAccessQuery access,
      SharedAssetUsageQuery sharedAssetUsage,
      EnvironmentRepository environments,
      EnvironmentRegistry environmentRegistry,
      ApplicationEventPublisher events,
      IdGenerator idGenerator) {
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    this.repository = Objects.requireNonNull(repository, "repository");
    this.references = Objects.requireNonNull(references, "references");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
    this.configValidator = Objects.requireNonNull(configValidator, "configValidator");
    this.access = Objects.requireNonNull(access, "access");
    this.sharedAssetUsage = Objects.requireNonNull(sharedAssetUsage, "sharedAssetUsage");
    this.environments = Objects.requireNonNull(environments, "environments");
    this.environmentRegistry = Objects.requireNonNull(environmentRegistry, "environmentRegistry");
    this.events = Objects.requireNonNull(events, "events");
  }

  public List<AgentDTO> listAgents(Long owner) {
    Map<Long, Environment> names = environmentMap(owner);
    return repository.listAll(owner).stream().map(agent -> toDto(agent, names)).toList();
  }

  @Transactional
  public AgentDTO createAgent(Long owner, AgentCreateDTO dto) {
    if (dto == null) {
      throw DomainException.validation(RESOURCE, "Agent body is required");
    }
    AgentConfig config = configValidator.from(owner, dto, hasSkills(dto.getSkillIds()));
    List<Long> skillIds = skillIds(dto.getSkillIds());
    List<Long> subagentIds = subagentIds(dto.getSubagentIds());
    Long modelId = config instanceof AgentConfig.Builtin b ? b.defaultModelId() : null;
    if (!references.lockAndValidateReferences(owner, modelId, subagentIds)) {
      throw DomainException.validation(
          RESOURCE, "model or active subagent reference is unavailable");
    }
    Agent agent =
        normalize(
            owner,
            idGenerator.nextId(),
            dto.getName(),
            dto.getDescription(),
            config,
            skillIds,
            subagentIds,
            dto.isUseProjectSkills(),
            dto.isAllowDelegation(),
            null,
            null);
    validateEnvironmentBinding(owner, null, agent);
    references.lockSkills(owner, agent.skillIds());
    try {
      repository.create(agent);
    } catch (DuplicateKeyException ex) {
      throw DomainException.duplicate(RESOURCE, "Agent name already exists", ex);
    }
    return toDto(repository.getById(owner, agent.id()));
  }

  @Transactional
  public AgentDTO updateAgent(Long owner, Long agentId, AgentUpdateDTO dto) {
    if (dto == null || dto.getExpectedVersion() == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    Agent current = references.requireAgent(owner, agentId);
    ensureVersion(current, dto.getExpectedVersion());
    AgentConfig config = configValidator.from(owner, dto, hasSkills(dto.getSkillIds()));
    List<Long> skillIds = skillIds(dto.getSkillIds());
    List<Long> subagentIds = subagentIds(dto.getSubagentIds());
    Long modelId = config instanceof AgentConfig.Builtin b ? b.defaultModelId() : null;
    if (!references.lockMutationReferences(owner, current.id(), modelId, subagentIds)) {
      throw DomainException.validation(
          RESOURCE, "model or active subagent reference is unavailable");
    }
    Agent locked = repository.getById(owner, current.id());
    if (locked == null || locked.deleted()) {
      throw DomainException.notFound(RESOURCE);
    }
    ensureVersion(locked, dto.getExpectedVersion());
    List<Long> removedSubagentIds =
        locked.subagentIds().stream().filter(id -> !subagentIds.contains(id)).toList();
    Agent updated =
        normalize(
            owner,
            locked.id(),
            locked.name(),
            dto.getDescription(),
            config,
            skillIds,
            subagentIds,
            dto.isUseProjectSkills(),
            dto.isAllowDelegation(),
            locked.createdAt(),
            locked);
    validateEnvironmentBinding(owner, locked, updated);
    references.lockSkills(owner, updated.skillIds());
    List<Long> addedSubagentIds =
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
    Set<Long> updatedSkills = Set.copyOf(updated.skillIds());
    if (locked.skillIds().stream().anyMatch(skill -> !updatedSkills.contains(skill))) {
      events.publishEvent(new SkillLibraryChanged(owner, false));
    }
    return toDto(repository.getById(owner, updated.id()));
  }

  @Transactional
  public void deleteAgent(Long owner, Long agentId, long expectedVersion) {
    Agent agent = repository.getByIdForUpdate(owner, agentId);
    if (agent == null || agent.deleted()) {
      throw DomainException.notFound(RESOURCE);
    }
    ensureVersion(agent, expectedVersion);
    references.ensureNotReferencedAsSubagent(owner, agent.id());
    List<Long> sharedSpaceIds = sharedAssetUsage.sharedAgentSpaceIds(owner, agent.id());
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
  public AgentRuntime resolveCurrentAgent(Long agentId, Long authorizedOwnerId) {
    var state = access.find(agentId).orElseThrow(() -> DomainException.notFound(RESOURCE));
    if (!authorizedOwnerId.equals(state.ownerUserId())
        || state.deleted()
        || !state.ownerEnabled()) {
      throw DomainException.notFound(RESOURCE);
    }
    Agent agent = requireActiveSnapshotAgent(repository.getById(authorizedOwnerId, agentId));
    configValidator.validateStored(agent);
    validateSubagentSelection(agent.ownerUserId(), agent);
    return new AgentRuntime(agent, null, null, subagents(agent), null);
  }

  /** Resolves the current Agent and selected model inside the caller's planning transaction. */
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public AgentRuntime resolveCurrentRuntime(
      Long agentId, Long authorizedOwnerId, ExecutionSelection modelOverride) {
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
      Long agentId,
      Long expectedOwnerUserId,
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
    for (Long subagentId : agent.subagentIds()) {
      Agent subagent = repository.getById(agent.ownerUserId(), subagentId);
      if (subagent == null || subagent.deleted()) {
        throw DomainException.conflict(
            "AGENT_REFERENCE_UNAVAILABLE", "Agent references are no longer active");
      }
      subagents.add(
          new AgentRuntime.SubagentRuntime(
              subagent.id(),
              subagent.name(),
              subagent.description(),
              localEnvironmentId(subagent)));
    }
    return List.copyOf(subagents);
  }

  private SnapshotSelection selectSnapshot(Agent agent, ExecutionSelection modelOverride) {
    if (modelOverride != null && !agent.driver().equals(modelOverride.driver())) {
      throw DomainException.validation(RESOURCE, "model override does not match Agent driver");
    }
    if (agent.config() instanceof AgentConfig.Local) {
      if (modelOverride != null) {
        validateLocalOverride(modelOverride);
      }
      return new SnapshotSelection(null, null);
    }
    AgentConfig.Builtin config = (AgentConfig.Builtin) agent.config();
    Model model;
    String variant;
    if (modelOverride == null) {
      model = modelRepository.getById(agent.ownerUserId(), config.defaultModelId());
      if (model == null) {
        throw DomainException.conflict(
            "AGENT_REFERENCE_UNAVAILABLE", "Agent references are no longer active");
      }
      variant = config.variant();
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
    configValidator.validateStored(agent);
    validateSubagentSelection(agent.ownerUserId(), agent);
    if (!repository.activeSubagents(agent.ownerUserId(), agent.subagentIds())) {
      throw DomainException.conflict(
          "AGENT_REFERENCE_UNAVAILABLE", "Agent references are no longer active");
    }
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
    return new AgentRuntime(agent, model, variant, subagents, canonicalOverride);
  }

  private record SnapshotSelection(Model model, String variant) {}

  private void validateLocalOverride(ExecutionSelection selection) {
    JsonNode settings;
    try {
      settings = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, selection.settingsJson());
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
    List<AgentSharedProjection> agents = repository.sharedProjections(keys);
    Set<EnvironmentId> environmentIds =
        agents.stream()
            .map(AgentSharedProjection::environmentId)
            .filter(Objects::nonNull)
            .map(EnvironmentId::of)
            .collect(Collectors.toSet());
    Set<EnvironmentId> readyEnvironments =
        environmentIds.isEmpty()
            ? Set.of()
            : environmentRegistry.findReadyEnvironmentIds(environmentIds);
    return agents.stream()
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
                        : readyEnvironments.contains(EnvironmentId.of(agent.environmentId()))))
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
    configValidator.fromImport(properties, skillNames != null && !skillNames.isEmpty());
    try {
      AgentSkillNames.validateAll(skillNames);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage(), error);
    }
    subagentIds(properties.getSubagentIds());
  }

  private Map<Long, Environment> environmentMap(Long owner) {
    return environments.listNewestFirst(owner).stream()
        .collect(Collectors.toMap(Environment::getId, Function.identity()));
  }

  public AgentDTO toDto(Agent agent) {
    return toDto(agent, environmentMap(agent.ownerUserId()));
  }

  private AgentDTO toDto(Agent agent, Map<Long, Environment> environmentNames) {
    AgentDTO dto = new AgentDTO();
    dto.setId(agent.id());
    dto.setName(agent.name());
    dto.setDescription(agent.description());
    dto.setDriver(agent.driver());
    if (agent.config() instanceof AgentConfig.Builtin builtin) {
      dto.setDefaultModelId(builtin.defaultModelId());
      dto.setSystemPrompt(builtin.systemPrompt());
      dto.setVariant(builtin.variant());
      dto.setTools(builtin.tools());
      dto.setLaunchArgs(List.of());
    } else {
      AgentConfig.Local local = (AgentConfig.Local) agent.config();
      Long environmentId = local.environmentId();
      dto.setEnvironmentId(environmentId);
      dto.setRuntime(local.runtime());
      dto.setModel(local.model());
      dto.setEffort(local.effort());
      dto.setNativeAgent(local.nativeAgent());
      dto.setLaunchArgs(local.launchArgs());
      dto.setTools(List.of());
      Environment environment = environmentNames.get(environmentId);
      if (environment != null) {
        dto.setEnvironmentName(environment.getName());
        dto.setEnvironmentReady(
            environmentRegistry.findReadyRoute(EnvironmentId.of(environment.getId())).isPresent());
      }
    }
    dto.setSkillIds(agent.skillIds());
    dto.setUseProjectSkills(agent.useProjectSkills());
    dto.setAllowDelegation(agent.allowDelegation());
    dto.setSubagentIds(agent.subagentIds());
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
      Long owner,
      Long id,
      String name,
      String description,
      AgentConfig config,
      List<Long> skillIds,
      List<Long> subagents,
      boolean useProjectSkills,
      boolean allowDelegation,
      Instant createdAt,
      Agent old) {
    name = validateName(name);
    validateSubagentSelection(
        owner, subagents, localEnvironmentId(config), config instanceof AgentConfig.Builtin);
    if (subagents.contains(id)) {
      throw DomainException.validation(RESOURCE, "Agent cannot reference itself as a subagent");
    }
    if (config instanceof AgentConfig.Builtin builtin) {
      effectiveVariant(owner, builtin.defaultModelId(), builtin.variant());
    }
    return Agent.builder()
        .id(id)
        .ownerUserId(owner)
        .name(name)
        .description(trim(description))
        .config(config)
        .skillIds(skillIds)
        .useProjectSkills(useProjectSkills)
        .allowDelegation(allowDelegation)
        .subagentIds(subagents)
        .version(old == null ? 0L : old.version())
        .createdAt(createdAt)
        .build();
  }

  private String effectiveVariant(Long owner, Long modelId, String requestedVariant) {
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

  private void validateSubagentSelection(Long owner, Agent agent) {
    validateSubagentSelection(
        owner,
        agent.subagentIds(),
        localEnvironmentId(agent),
        agent.config() instanceof AgentConfig.Builtin);
  }

  private void validateSubagentSelection(
      Long owner, List<Long> ids, Long parentEnvironment, boolean allowSubagents) {
    if (!allowSubagents && !ids.isEmpty()) {
      throw DomainException.validation(RESOURCE, "local Agent cannot define builtin fields");
    }
    Set<String> names = new HashSet<>();
    for (Long id : ids) {
      Agent child = references.requireAgent(owner, id);
      String key =
          Normalizer.normalize(child.name(), Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
      if (!names.add(key)) {
        throw DomainException.validation(
            RESOURCE, "Subagent names must be unique within one parent Agent");
      }
      Long childEnvironment = localEnvironmentId(child);
      if (parentEnvironment != null
          && childEnvironment != null
          && !parentEnvironment.equals(childEnvironment)) {
        throw DomainException.validation(
            RESOURCE, "Local subagent Environment must match the parent execution Environment");
      }
    }
  }

  private static List<Long> subagentIds(List<Long> values) {
    if (values == null) {
      return List.of();
    }
    List<Long> result = new ArrayList<>();
    for (Long value : values) {
      if (value == null || value <= 0) {
        throw DomainException.validation(RESOURCE, "subagentIds must contain positive IDs");
      }
      result.add(value);
    }
    List<Long> sorted = result.stream().distinct().sorted().toList();
    if (sorted.size() != result.size()) {
      throw DomainException.validation(RESOURCE, "subagentIds must not contain duplicates");
    }
    return sorted;
  }

  private void validateEnvironmentBinding(Long owner, Agent previous, Agent current) {
    if (!(current.config() instanceof AgentConfig.Local currentLocal)) {
      return;
    }
    Long environmentId = currentLocal.environmentId();
    if (previous != null
        && previous.config() instanceof AgentConfig.Local previousLocal
        && environmentId.equals(previousLocal.environmentId())) {
      // Retain an existing binding even when the Environment is offline or has been removed.
      return;
    }
    if (environments.findOwned(owner, environmentId, false) == null) {
      throw DomainException.validation(RESOURCE, "environmentId is unavailable");
    }
  }

  private static Long localEnvironmentId(Agent agent) {
    return localEnvironmentId(agent.config());
  }

  private static Long localEnvironmentId(AgentConfig config) {
    return config instanceof AgentConfig.Local local ? local.environmentId() : null;
  }

  private static boolean hasSkills(List<Long> skillIds) {
    return skillIds != null && !skillIds.isEmpty();
  }

  /** The selection order is significant and kept as submitted. */
  private static List<Long> skillIds(List<Long> values) {
    if (values == null) {
      return List.of();
    }
    if (values.size() > AgentSkillNames.MAX_NAMES) {
      throw DomainException.validation(
          RESOURCE, "skillIds must contain at most " + AgentSkillNames.MAX_NAMES + " items");
    }
    Set<Long> unique = new HashSet<>();
    for (Long value : values) {
      if (value == null || value <= 0) {
        throw DomainException.validation(RESOURCE, "skillIds must contain positive IDs");
      }
      if (!unique.add(value)) {
        throw DomainException.validation(RESOURCE, "skillIds must not contain duplicates");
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
