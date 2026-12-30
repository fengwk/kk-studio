package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.Comparator;
import java.util.List;

/** 读取一次性配置同步快照；插件配置仅包含当前调用者已有的配置行。 */
@AllArgsConstructor
@Component
public class ConfigSyncSnapshotReader {

  private final ProviderRepository providerRepository;
  private final ModelRepository modelRepository;
  private final AgentRepository agentRepository;
  private final EnvironmentRepository environmentRepository;
  private final PluginConfigurationRepository pluginConfigurationRepository;
  private final PluginRegistry pluginRegistry;
  private final McpServerService servers;
  private final SkillPackageService packages;

  /**
   * 读取配置同步支持类别的当前事实。
   *
   * <p>整个读取在一个只读 REPEATABLE_READ 事务中完成，使 inventory/export 的注解直接加入，checkImport 与 import 各自获得一致的计划快照。
   *
   * <p>插件配置取自已安装插件的当前配置行，只含 pluginId、修订与普通值。
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConfigSyncSnapshot read(Long ownerUserId) {
    List<PluginConfigurationRow> plugins =
        pluginConfigurationRepository.findAll(ownerUserId).stream()
            .filter(row -> pluginRegistry.find(row.pluginId()).isPresent())
            .sorted(Comparator.comparing(PluginConfigurationRow::pluginId))
            .toList();
    List<Model> models = modelRepository.listAll(ownerUserId);
    if (models.stream().anyMatch(model -> model.kind() == ModelKind.GROUP)) {
      var members = modelRepository.listAllGroupMembers(ownerUserId);
      models =
          models.stream()
              .map(
                  model ->
                      model.kind() == ModelKind.GROUP
                          ? model.toBuilder()
                              .groupMembers(members.getOrDefault(model.id(), List.of()))
                              .build()
                          : model)
              .toList();
    }
    List<Environment> environments =
        environmentRepository.listIncludingDeleted(ownerUserId).stream()
            .peek(environment -> environment.setRegistrationTokenHash(null))
            .toList();
    return new ConfigSyncSnapshot(
        providerRepository.listAll(ownerUserId),
        models,
        agentRepository.listAll(ownerUserId),
        environments,
        plugins,
        servers.list(ownerUserId),
        packages.list(ownerUserId),
        environmentRepository.selectedNames(ownerUserId));
  }
}
