package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 在一个数据库事务内落地 {@link ConfigSyncPlan}。
 *
 * <p>写入顺序遵守外键与引用依赖：Provider → Model → Environment → Agent → Plugin → Settings。新增 Agent 先以空 subagent
 * allowlist 创建，再在同一事务内统一更新为完整列表，使循环引用可解且事务外不可见中间态。任何写入失败都随异常整体回滚，绝不 捕获后继续。
 *
 * <p>插件复用唯一写入口 {@link PluginConfigurationService}：每项都比较该插件计划期的配置版本；任一项冲突或失败都让整份导入回滚，提交后才在本节点应用。
 *
 * <p>计划在写事务外形成，因此事务内先按同一份插件声明重新核验依赖的 Agent 仍然存在（行锁读取，锁持有到外层事务结束），避免提交悬空依赖。
 *
 * <p>写事务在任何资源行锁之前先取固定的配置导入事务锁，让不同实例串行写入。Provider 按名称顺序锁定或创建，包括仅被计划中单模型引用的目标，随后才写模型。
 */
@AllArgsConstructor
@Component
public class ConfigSyncApplier {

  /**
   * 仅配置导入写事务使用的双 int advisory namespace 与 key。
   *
   * <p>双 int 键空间与 harness 树锁的单 bigint {@code hashtextextended} 键空间天然隔离，也不同于 storage upload 的 {@code
   * 0x53544C4B} 和 harness join 的 {@code 0x6B6B5354}。这对值只标记配置导入，不得复用于其他互斥。
   */
  static final int IMPORT_LOCK_NAMESPACE = 0x4346_4753;

  static final int IMPORT_LOCK_KEY = 0x494D_5054;

  // void 返回的事务级锁不能直接取值：用常量 true 选行，同时保留阻塞语义；提交或回滚时由 PostgreSQL 释放。
  private static final String IMPORT_LOCK_SQL =
      "select true from pg_advisory_xact_lock(?::int, ?::int)";

  private final JdbcClient jdbcClient;
  private final ProviderService providerService;
  private final ProviderRepository providerRepository;
  private final ModelRepository modelRepository;
  private final ModelService modelService;
  private final AgentRepository agentRepository;
  private final AgentService agentService;
  private final EnvironmentRepository environmentRepository;
  private final EnvironmentService environmentService;
  private final SystemSettingsService systemSettingsService;
  private final PluginConfigurationService pluginConfigurationService;
  private final PluginAgentDependencies pluginAgentDependencies;

  /** 仅检查计划中可导入的插件；凭据状态不纳入可导出的配置快照。 */
  List<String> pluginCredentialResets(
      UUID ownerUserId, ConfigSyncPlan plan, ConfigSyncSnapshot snapshot) {
    Map<String, PluginConfigurationRow> current = new HashMap<>();
    for (PluginConfigurationRow row : snapshot.plugins()) {
      current.put(row.pluginId(), row);
    }
    return plan.plugins().stream()
        .filter(
            plugin ->
                pluginConfigurationService.wouldResetCredentials(
                    ownerUserId,
                    plugin.pluginId(),
                    current.get(plugin.pluginId()),
                    plugin.valuesJson()))
        .map(ConfigSyncPlan.PluginImport::pluginId)
        .sorted()
        .toList();
  }

  /** 事务内写入计划中的全部事实。 */
  @Transactional
  public void apply(
      UUID ownerUserId, ConfigSyncPlan plan, Set<String> confirmedPluginCredentialResets) {
    lockImport();
    applyProviders(ownerUserId, plan);
    applyModels(ownerUserId, plan.models());
    applyEnvironments(plan.environments());
    applyAgents(ownerUserId, plan.agents());
    applyPlugins(ownerUserId, plan, confirmedPluginCredentialResets);
    if (plan.settings() != null) {
      applySettings(plan.settings());
    }
  }

  /** 在本写事务内、任何资源行锁之前获取跨实例共享的配置导入锁。 */
  private void lockImport() {
    jdbcClient
        .sql(IMPORT_LOCK_SQL)
        .param(IMPORT_LOCK_NAMESPACE)
        .param(IMPORT_LOCK_KEY)
        .query(Boolean.class)
        .single();
  }

  /** 在任何模型加锁前按名称取得全部目标 Provider；null spec 表示只引用、不写入。 */
  private void applyProviders(UUID ownerUserId, ConfigSyncPlan plan) {
    Set<String> plannedModels =
        plan.models().stream().map(ConfigSyncParser.ModelSpec::name).collect(Collectors.toSet());
    Map<String, ConfigSyncParser.ProviderSpec> targets = new TreeMap<>();
    for (ConfigSyncParser.ProviderSpec spec : plan.providers()) {
      targets.put(spec.name(), spec);
    }
    for (ConfigSyncParser.ModelSpec spec : plan.models()) {
      if (spec.properties() instanceof SingleModelCreateDTO single) {
        targets.putIfAbsent(single.getProviderName(), null);
      }
    }
    for (var target : targets.entrySet()) {
      ConfigSyncParser.ProviderSpec spec = target.getValue();
      if (spec != null) {
        // 在同一顺序中锁住已有行或插入新行，并按文件事实恢复配置。
        providerService.importProvider(ownerUserId, spec.properties(), plannedModels);
      } else if (providerRepository.getByNameForUpdate(ownerUserId, target.getKey()) == null) {
        throw DomainException.notFound("provider");
      }
    }
  }

  private void applyModels(UUID ownerUserId, List<ConfigSyncParser.ModelSpec> models) {
    for (ConfigSyncParser.ModelSpec spec : models) {
      Model existing = modelRepository.getByName(ownerUserId, spec.name());
      if (existing == null) {
        modelService.createModel(ownerUserId, spec.properties());
      } else {
        modelService.updateModel(
            ownerUserId, spec.name(), toUpdate(spec.properties(), existing.version()));
      }
    }
  }

  /** 文件只描述创建形态的完整模型定义；导入覆盖现有行时补上计划期 CAS 版本。 */
  private static ModelUpdateDTO toUpdate(ModelCreateDTO create, long expectedVersion) {
    return switch (create) {
      case SingleModelCreateDTO single -> {
        SingleModelUpdateDTO update = new SingleModelUpdateDTO();
        update.setName(single.getName());
        update.setDescription(single.getDescription());
        update.setProviderName(single.getProviderName());
        update.setModelId(single.getModelId());
        update.setConfig(single.getConfig());
        update.setExpectedVersion(expectedVersion);
        yield update;
      }
      case ModelGroupCreateDTO group -> {
        ModelGroupUpdateDTO update = new ModelGroupUpdateDTO();
        update.setName(group.getName());
        update.setDescription(group.getDescription());
        update.setGroup(group.getGroup());
        update.setExpectedVersion(expectedVersion);
        yield update;
      }
    };
  }

  private void applyEnvironments(List<ConfigSyncParser.EnvironmentSpec> environments) {
    for (ConfigSyncParser.EnvironmentSpec spec : environments) {
      Environment existing = environmentRepository.getByName(spec.name());
      if (existing == null) {
        environmentService.importEnvironment(
            spec.name(), spec.note(), spec.registrationTokenHash(), spec.daemonConfig());
      } else {
        environmentService.updateImportedEnvironment(
            EnvironmentId.of(existing.getId()),
            spec.note(),
            spec.registrationTokenHash(),
            spec.daemonConfig(),
            existing.getVersion());
      }
    }
  }

  private void applyAgents(UUID ownerUserId, List<ConfigSyncParser.AgentSpec> agents) {
    // Resolve legacy portable names only against this owner's catalog before writing references.
    for (ConfigSyncParser.AgentSpec spec : agents) {
      if (agentRepository.getByName(ownerUserId, spec.name()) == null) {
        AgentCreateDTO create = buildAgentCreate(ownerUserId, spec);
        agentService.createAgent(ownerUserId, create);
      }
    }
    for (ConfigSyncParser.AgentSpec spec : agents) {
      Agent current = agentRepository.getByName(ownerUserId, spec.name());
      if (current == null || current.archived()) {
        throw DomainException.notFound("agent");
      }
      AgentUpdateDTO update = buildAgentUpdate(ownerUserId, spec);
      update.setExpectedVersion(current.version());
      agentService.updateAgent(ownerUserId, spec.name(), update);
    }
  }

  /**
   * 插件按计划顺序串行写入唯一提交入口，各自比较计划期配置版本。
   *
   * <p>导入只承载普通值，秘密补丁恒为空（全部 KEEP），因此绝不复制或恢复任何凭据。
   */
  private void applyPlugins(
      UUID ownerUserId, ConfigSyncPlan plan, Set<String> confirmedPluginCredentialResets) {
    // 计划到写入之间删除的 Agent 无法被配置版本 CAS 发现：先按同一声明批量预锁，再开始任何插件写入。
    pluginAgentDependencies.requireDeclaredAgents(
        ownerUserId,
        plan.plugins().stream()
            .map(
                plugin ->
                    new PluginAgentDependencies.Declaration(
                        plugin.pluginId(), plugin.expectedVersion(), plugin.valuesJson()))
            .toList());
    for (ConfigSyncPlan.PluginImport plugin : plan.plugins()) {
      pluginConfigurationService.configure(
          ownerUserId,
          plugin.pluginId(),
          plugin.expectedVersion(),
          plugin.valuesJson(),
          Map.of(),
          confirmedPluginCredentialResets.contains(plugin.pluginId()));
    }
  }

  private void applySettings(ConfigSyncPlan.SettingsUpdate update) {
    SystemSettingsSectionsDTO sections = update.sections();
    SystemSettingsUpdateDTO dto = new SystemSettingsUpdateDTO();
    dto.setTool(sections.getTool());
    dto.setAiRuntime(sections.getAiRuntime());
    dto.setEnvironment(sections.getEnvironment());
    dto.setBackendNetwork(sections.getBackendNetwork());
    dto.setMux(sections.getMux());
    dto.setStorageMedia(sections.getStorageMedia());
    dto.setAdvanced(sections.getAdvanced());
    // 使用计划期快照版本做 CAS：计划到 apply 之间 settings 若被并发修改会正常冲突并随事务整体回滚。
    dto.setExpectedVersion(update.expectedVersion());
    systemSettingsService.update(dto);
  }

  private AgentCreateDTO buildAgentCreate(UUID ownerUserId, ConfigSyncParser.AgentSpec spec) {
    AgentCreateDTO create = new AgentCreateDTO();
    copyAgent(ownerUserId, spec, create);
    create.setName(spec.name());
    create.setSubagentIds(List.of());
    return create;
  }

  private AgentUpdateDTO buildAgentUpdate(UUID ownerUserId, ConfigSyncParser.AgentSpec spec) {
    AgentUpdateDTO update = new AgentUpdateDTO();
    copyAgent(ownerUserId, spec, update);
    update.setSubagentIds(resolveSubagentIds(ownerUserId, spec));
    return update;
  }

  private void copyAgent(
      UUID ownerUserId, ConfigSyncParser.AgentSpec spec, AgentEditablePropertiesDTO target) {
    AgentEditablePropertiesDTO source = spec.properties();
    target.setDescription(source.getDescription());
    target.setDriver("builtin");
    target.setSystemPrompt(source.getSystemPrompt());
    target.setDefaultModelId(resolveDefaultModelId(ownerUserId, spec));
    target.setVariant(spec.builtinModel().variant());
    target.setTools(source.getTools());
    target.setSkills(source.getSkills());
  }

  private UUID resolveDefaultModelId(UUID ownerUserId, ConfigSyncParser.AgentSpec spec) {
    Model model = modelRepository.getByName(ownerUserId, spec.builtinModel().modelName());
    if (model == null) {
      throw DomainException.notFound("model");
    }
    return model.id();
  }

  private List<UUID> resolveSubagentIds(UUID ownerUserId, ConfigSyncParser.AgentSpec spec) {
    return spec.subagentNames().stream()
        .map(
            name -> {
              Agent subagent = agentRepository.getByName(ownerUserId, name);
              if (subagent == null || subagent.archived()) {
                throw DomainException.validation(
                    "agent", "portable subagent reference is not an active Agent");
              }
              return subagent.id();
            })
        .toList();
  }
}
