package fun.fengwk.kkstudio.platform.pluginhost.service;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 插件普通配置声明的 Agent 依赖的宿主唯一入口。
 *
 * <p>普通配置保存与配置同步的事务内重检通过同一份 {@link Plugin#requiredAgentNames(PluginConfig)} 声明解析引用的 Agent 名称，绝不按
 * pluginId 或字段路径猜测；普通值先经插件自身 Schema
 * 归一化，只有安装目录中的插件才可解析（权威目录与安装集合本应一致，漂移即失败）。声明解析是纯解析：不访问数据库、不读取秘密、不访问外部资源。
 *
 * <p>插件拒绝自身普通配置时抛出的 {@link IllegalArgumentException} 是已知的输入边界：统一收敛为固定去敏的 {@link
 * DomainException}，不串联 cause、不回显配置值。其它异常（含未知运行时错误与致命错误）照常上抛，绝不伪装成校验失败。
 *
 * <p>需要引用 Agent 的配置保存先按所有者与稳定名称顺序对声明去重后的 Agent 取 {@code for update} 行锁；每个 Actor 只锁定并解析自己名下的 Agent。
 */
@Service
@AllArgsConstructor
public class PluginAgentDependencies {

  private static final String RESOURCE = "plugin";

  /** 固定去敏文案：插件拒绝该普通配置只说明输入无效，绝不回显配置值。 */
  private static final String INVALID_CONFIGURATION = "plugin configuration is invalid: ";

  /** 固定去敏文案：声明引用的 Agent 不存在。 */
  private static final String MISSING_AGENT = "plugins reference a missing agent";

  private final PluginRegistry registry;
  private final PluginConfigurationRepository configurationRepository;
  private final AgentRepository agentRepository;

  /** 一份待核验的插件普通配置声明：安装身份、配置版本与普通值原文。 */
  public record Declaration(String pluginId, long version, String valuesJson) {

    public Declaration {
      Objects.requireNonNull(pluginId, "pluginId");
      Objects.requireNonNull(valuesJson, "valuesJson");
    }
  }

  /**
   * 给定普通配置声明的 Agent 名称（按名称升序、去重、不可变）。
   *
   * <p>返回有序集合，使「缺失的第一个声明」在依赖图、计划与写入核验里都是稳定的，异常与跳过原因不随哈希顺序漂移。
   *
   * @throws DomainException 普通值不符合插件 Schema，或插件拒绝该配置（已知输入边界）
   * @throws IllegalStateException 插件未安装（目录与安装集合漂移）
   */
  public Set<String> declaredAgentNames(String pluginId, long version, String valuesJson) {
    Plugin plugin = requireInstalled(pluginId);
    PluginConfig config;
    try {
      config = new PluginConfig(version, plugin.configurationSchema().resolveValues(valuesJson));
    } catch (IllegalArgumentException error) {
      throw invalidConfiguration(pluginId);
    }
    try {
      return Collections.unmodifiableSortedSet(new TreeSet<>(plugin.requiredAgentNames(config)));
    } catch (IllegalArgumentException error) {
      throw invalidConfiguration(pluginId);
    }
  }

  /**
   * 事务内核验一个插件声明的 Agent 依赖仍存在：按稳定顺序对去重后的 Agent 取行锁，锁一直持有到事务结束。
   *
   * @param ownerUserId Actor / 配置所有者；只在其个人目录解析并锁定 Agent
   * @throws DomainException 声明无效或引用的 Agent 不存在（固定去敏 400）
   */
  public void requireDeclaredAgents(
      UUID ownerUserId, String pluginId, long version, String valuesJson) {
    requireDeclaredAgents(ownerUserId, List.of(new Declaration(pluginId, version, valuesJson)));
  }

  /**
   * 事务内批量预锁入口：先解析全部声明，再对合并去重后的 Agent 按稳定顺序逐个加锁，因此开始任何写入前全部引用都已确认存在。
   *
   * @param ownerUserId Actor / 配置所有者；只在其个人目录解析并锁定 Agent
   * @throws DomainException 任一声明无效或引用的 Agent 不存在（固定去敏 400）
   */
  public void requireDeclaredAgents(UUID ownerUserId, List<Declaration> declarations) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Collection<String> required = new TreeSet<>();
    for (Declaration declaration : declarations) {
      required.addAll(
          declaredAgentNames(
              declaration.pluginId(), declaration.version(), declaration.valuesJson()));
    }
    for (String agent : required) {
      if (agentRepository.getByNameForUpdate(ownerUserId, agent) == null) {
        throw DomainException.validation(RESOURCE, MISSING_AGENT);
      }
    }
  }

  /** 给定所有者当前配置中声明引用该 Agent 的插件 ID（按插件 ID 升序、去重、不可变）。 */
  public Set<String> pluginsDeclaringAgent(UUID ownerUserId, String agentName) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(agentName, "agentName");
    TreeSet<String> referencing = new TreeSet<>();
    for (PluginConfigurationRow row : configurationRepository.findAll(ownerUserId)) {
      if (registry.find(row.pluginId()).isPresent()
          && declaredAgentNames(row.pluginId(), row.version(), row.valuesJson())
              .contains(agentName)) {
        referencing.add(row.pluginId());
      }
    }
    return Collections.unmodifiableSortedSet(referencing);
  }

  private Plugin requireInstalled(String pluginId) {
    return registry
        .find(pluginId)
        .orElseThrow(() -> new IllegalStateException("plugin is not installed: " + pluginId));
  }

  private static DomainException invalidConfiguration(String pluginId) {
    return DomainException.validation(RESOURCE, INVALID_CONFIGURATION + pluginId);
  }
}
