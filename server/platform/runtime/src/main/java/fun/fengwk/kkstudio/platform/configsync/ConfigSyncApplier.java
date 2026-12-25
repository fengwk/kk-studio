package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentNameReference;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Applies a create-only plan atomically using the interactive write services. */
@AllArgsConstructor
@Component
public class ConfigSyncApplier {
  static final int IMPORT_LOCK_NAMESPACE = 0x4346_4753;
  static final int IMPORT_LOCK_KEY = 0x494D_5054;

  private final JdbcClient jdbcClient;
  private final ProviderService providerService;
  private final ProviderRepository providerRepository;
  private final ModelRepository modelRepository;
  private final ModelService modelService;
  private final AgentRepository agentRepository;
  private final AgentService agentService;
  private final EnvironmentService environmentService;
  private final PluginConfigurationService pluginConfigurationService;
  private final PluginAgentDependencies pluginAgentDependencies;

  @Transactional
  public void apply(UUID ownerUserId, ConfigSyncPlan plan) {
    jdbcClient
        .sql("select true from pg_advisory_xact_lock(?::int, ?::int)")
        .param(IMPORT_LOCK_NAMESPACE)
        .param(IMPORT_LOCK_KEY)
        .query(Boolean.class)
        .single();
    lockExistingAgents(ownerUserId, plan);
    applyProviders(ownerUserId, plan);
    lockExistingModels(ownerUserId, plan);
    for (var spec : plan.models()) {
      modelService.createModel(ownerUserId, spec.properties());
    }
    for (var spec : plan.environments()) {
      EnvironmentCreateDTO create = new EnvironmentCreateDTO();
      create.setName(spec.name());
      create.setNote(spec.note());
      create.setDaemonConfig(spec.daemonConfig());
      environmentService.create(ownerUserId, create);
    }
    applyAgents(ownerUserId, plan.agents());
    for (var plugin : plan.plugins()) {
      pluginConfigurationService.configure(
          ownerUserId,
          plugin.pluginId(),
          plugin.expectedVersion(),
          pluginAgentDependencies.importPortableValues(
              ownerUserId, plugin.pluginId(), plugin.expectedVersion(), plugin.valuesJson()),
          Map.of(),
          false);
    }
  }

  /** Lock pre-existing Agent dependencies of the whole plan before Provider or Model writes. */
  private void lockExistingAgents(UUID ownerUserId, ConfigSyncPlan plan) {
    Set<String> importedNames = new HashSet<>();
    Set<String> referencedNames = new LinkedHashSet<>();
    for (var spec : plan.agents()) {
      importedNames.add(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, spec.key()));
      referencedNames.addAll(spec.subagentNames());
    }
    for (var plugin : plan.plugins()) {
      referencedNames.addAll(
          pluginAgentDependencies.declaredPortableAgentNames(
              plugin.pluginId(), plugin.expectedVersion(), plugin.valuesJson()));
    }
    referencedNames.removeIf(
        name -> importedNames.contains(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, name)));

    Map<UUID, Agent> existingById = new HashMap<>();
    for (String name : referencedNames) {
      Agent candidate =
          agentRepository.getByReference(ownerUserId, AgentNameReference.fromKey(name));
      if (candidate == null) {
        throw DomainException.validation("agent", "portable Agent reference is not active");
      }
      existingById.put(candidate.id(), candidate);
    }
    List<Agent> existing = new ArrayList<>(existingById.values());
    existing.sort(Comparator.comparing(Agent::id, UuidOrder.COMPARATOR));
    for (Agent candidate : existing) {
      Agent locked = agentRepository.getByIdForUpdate(ownerUserId, candidate.id());
      if (locked == null || locked.deleted()) {
        throw DomainException.validation("agent", "portable Agent reference is not active");
      }
    }
  }

  /** Successive create calls must reuse the same ordered locks for existing Models and Groups. */
  private void lockExistingModels(UUID ownerUserId, ConfigSyncPlan plan) {
    Set<String> imported = new HashSet<>();
    Set<String> references = new LinkedHashSet<>();
    for (var model : plan.models()) {
      imported.add(model.name());
      if (model.properties() instanceof ModelGroupCreateDTO group && group.getGroup() != null) {
        group.getGroup().getMembers().stream()
            .map(ModelGroupMemberDTO::getModelName)
            .forEach(references::add);
      }
    }
    for (var agent : plan.agents()) {
      if (agent.builtinModel() != null) {
        references.add(agent.builtinModel().modelName());
      }
    }
    references.removeAll(imported);
    if (!references.isEmpty()
        && modelRepository.lockReferences(ownerUserId, List.copyOf(references)).size()
            != references.size()) {
      throw DomainException.notFound("model");
    }
  }

  /** Acquire referenced Provider locks in name order before model writes. */
  private void applyProviders(UUID ownerUserId, ConfigSyncPlan plan) {
    Map<String, ConfigSyncParser.ProviderSpec> targets = new TreeMap<>();
    for (var spec : plan.providers()) {
      targets.put(spec.name(), spec);
    }
    for (var spec : plan.models()) {
      if (spec.properties() instanceof SingleModelCreateDTO single) {
        targets.putIfAbsent(single.getProviderName(), null);
      }
    }
    for (var target : targets.entrySet()) {
      if (target.getValue() != null) {
        providerService.createProvider(ownerUserId, target.getValue().properties());
      } else if (providerRepository.getByNameForUpdate(ownerUserId, target.getKey()) == null) {
        throw DomainException.notFound("provider");
      }
    }
  }

  /** Only rows inserted in this transaction are eligible for edge updates. */
  private void applyAgents(UUID ownerUserId, List<ConfigSyncParser.AgentSpec> agents) {
    Map<String, UUID> environmentIds = resolveEnvironmentIds(ownerUserId, agents);
    Map<String, UUID> skillIds = lockSkills(ownerUserId, agents);
    for (var spec : agents) {
      AgentCreateDTO create = new AgentCreateDTO();
      copyAgent(ownerUserId, spec, create, environmentIds, skillIds);
      create.setName(spec.name());
      create.setSubagentIds(List.of());
      agentService.createAgent(ownerUserId, create);
    }
    for (var spec : agents) {
      if (spec.subagentNames().isEmpty()) {
        continue;
      }
      Agent current =
          agentRepository.getByReference(ownerUserId, AgentNameReference.fromKey(spec.key()));
      AgentUpdateDTO update = new AgentUpdateDTO();
      copyAgent(ownerUserId, spec, update, environmentIds, skillIds);
      update.setExpectedVersion(current.version());
      update.setSubagentIds(
          spec.subagentNames().stream()
              .map(
                  name -> {
                    Agent subagent =
                        agentRepository.getByReference(
                            ownerUserId, AgentNameReference.fromKey(name));
                    if (subagent == null || subagent.deleted()) {
                      throw DomainException.validation(
                          "agent", "portable subagent reference is not active");
                    }
                    return subagent.id();
                  })
              .toList());
      agentService.updateAgent(ownerUserId, current.id(), update);
    }
  }

  /**
   * Lock the skills of all imported Agents at once so successive creates cannot lock out of order.
   */
  private Map<String, UUID> lockSkills(UUID ownerUserId, List<ConfigSyncParser.AgentSpec> agents) {
    Set<String> names = new LinkedHashSet<>();
    agents.forEach(spec -> names.addAll(spec.skillNames()));
    Map<String, UUID> ids = agentRepository.lockSkillsByName(ownerUserId, names);
    if (!ids.keySet().containsAll(names)) {
      throw DomainException.notFound("skill");
    }
    return ids;
  }

  private Map<String, UUID> resolveEnvironmentIds(
      UUID ownerUserId, List<ConfigSyncParser.AgentSpec> agents) {
    if (agents.stream().noneMatch(spec -> spec.environmentName() != null)) {
      return Map.of();
    }
    Map<String, UUID> ids = new HashMap<>();
    for (EnvironmentDTO environment : environmentService.list(ownerUserId)) {
      ids.put(environment.getName(), UUID.fromString(environment.getId()));
    }
    return ids;
  }

  private void copyAgent(
      UUID ownerUserId,
      ConfigSyncParser.AgentSpec spec,
      AgentEditablePropertiesDTO target,
      Map<String, UUID> environmentIds,
      Map<String, UUID> skillIds) {
    AgentEditablePropertiesDTO source = spec.properties();
    target.setDescription(source.getDescription());
    target.setDriver(source.getDriver());
    target.setSystemPrompt(source.getSystemPrompt());
    target.setVariant(source.getVariant());
    target.setTools(source.getTools());
    target.setSkillIds(spec.skillNames().stream().map(skillIds::get).toList());
    target.setUseProjectSkills(source.isUseProjectSkills());
    target.setRuntime(source.getRuntime());
    target.setModel(source.getModel());
    target.setEffort(source.getEffort());
    target.setNativeAgent(source.getNativeAgent());
    target.setLaunchArgs(source.getLaunchArgs());
    if (spec.environmentName() != null) {
      UUID environmentId = environmentIds.get(spec.environmentName());
      if (environmentId == null) {
        throw DomainException.validation("agent", "portable environment reference is not active");
      }
      target.setEnvironmentId(environmentId);
    }
    if (spec.builtinModel() != null) {
      Model model = modelRepository.getByName(ownerUserId, spec.builtinModel().modelName());
      if (model == null) {
        throw DomainException.notFound("model");
      }
      target.setDefaultModelId(model.id());
    }
  }
}
