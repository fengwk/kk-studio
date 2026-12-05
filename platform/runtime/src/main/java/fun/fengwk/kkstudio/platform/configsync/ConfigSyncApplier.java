package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;

import java.util.List;
import java.util.Map;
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
    applyProviders(ownerUserId, plan);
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
    for (var spec : agents) {
      AgentCreateDTO create = new AgentCreateDTO();
      copyAgent(ownerUserId, spec, create);
      create.setName(spec.name());
      create.setSubagentIds(List.of());
      agentService.createAgent(ownerUserId, create);
    }
    for (var spec : agents) {
      if (spec.subagentNames().isEmpty()) {
        continue;
      }
      Agent current = agentRepository.getByName(ownerUserId, spec.name());
      AgentUpdateDTO update = new AgentUpdateDTO();
      copyAgent(ownerUserId, spec, update);
      update.setExpectedVersion(current.version());
      update.setSubagentIds(
          spec.subagentNames().stream()
              .map(
                  name -> {
                    Agent subagent = agentRepository.getByName(ownerUserId, name);
                    if (subagent == null || subagent.archived()) {
                      throw DomainException.validation(
                          "agent", "portable subagent reference is not active");
                    }
                    return subagent.id();
                  })
              .toList());
      agentService.updateAgent(ownerUserId, spec.name(), update);
    }
  }

  private void copyAgent(
      UUID ownerUserId, ConfigSyncParser.AgentSpec spec, AgentEditablePropertiesDTO target) {
    AgentEditablePropertiesDTO source = spec.properties();
    target.setDescription(source.getDescription());
    target.setDriver(source.getDriver());
    target.setSystemPrompt(source.getSystemPrompt());
    target.setVariant(source.getVariant());
    target.setTools(source.getTools());
    target.setSkills(source.getSkills());
    target.setRuntime(source.getRuntime());
    target.setModel(source.getModel());
    target.setEffort(source.getEffort());
    target.setNativeAgent(source.getNativeAgent());
    target.setLaunchArgs(source.getLaunchArgs());
    if (spec.builtinModel() != null) {
      Model model = modelRepository.getByName(ownerUserId, spec.builtinModel().modelName());
      if (model == null) {
        throw DomainException.notFound("model");
      }
      target.setDefaultModelId(model.id());
    }
  }
}
