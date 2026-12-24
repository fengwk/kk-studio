package fun.fengwk.kkstudio.platform.configsync;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把 YAML 文档预校验为强类型候选集合。
 *
 * <p>个人文档必须携带当前格式标记，且根类别仅允许
 * providers、models、agents、environments、plugins。错误格式与旧文档统一安全拒绝。未知条目字段仍按条目契约
 * skip；结构错误、错误类型、非法有效值、缺必填与文件内重复业务名作为导入错误抛出。密钥字段的值绝不进入错误文本。
 *
 * <p>各分类的字段读取与预校验下沉到同包 {@code *Entries} 协作者；本类只负责类别顺序、文件名唯一性判定与结果装配。
 */
@Component
public final class ConfigSyncParser {

  static final String FORMAT = "kk-studio-user-config-v1";
  private static final Set<String> CATEGORIES =
      Set.of(
          "format",
          ConfigSyncKind.PROVIDERS.wireValue(),
          ConfigSyncKind.MODELS.wireValue(),
          ConfigSyncKind.AGENTS.wireValue(),
          ConfigSyncKind.ENVIRONMENTS.wireValue(),
          ConfigSyncKind.PLUGINS.wireValue());

  private final ConfigSyncYaml yaml;
  private final ConfigSyncCatalogEntries catalogEntries;
  private final ConfigSyncPlatformEntries platformEntries;
  private final ConfigSyncPluginEntries pluginEntries;

  public ConfigSyncParser(
      ConfigSyncYaml yaml,
      ProviderService providerService,
      ModelService modelService,
      AgentService agentService,
      PluginRegistry pluginRegistry) {
    this.yaml = yaml;
    this.catalogEntries =
        new ConfigSyncCatalogEntries(yaml, providerService, modelService, agentService);
    this.platformEntries = new ConfigSyncPlatformEntries(yaml);
    this.pluginEntries = new ConfigSyncPluginEntries(pluginRegistry);
  }

  /** 解析并预校验；返回的候选已剔除被 skip 的条目，重复业务名在返回前判定。 */
  public ParsedDocument parse(String yamlText) {
    Map<String, Object> document = yaml.parse(yamlText);
    if (!FORMAT.equals(document.get("format")) || !CATEGORIES.containsAll(document.keySet())) {
      throw DomainException.validation(
          "config_sync",
          "unsupported config format; export a personal config using kk-studio-user-config-v1");
    }
    List<ConfigSyncSkipped> skipped = new ArrayList<>();

    List<ProviderSpec> providers =
        parseCategory(document, ConfigSyncKind.PROVIDERS, catalogEntries::parseProvider, skipped);
    List<ModelSpec> models =
        parseCategory(document, ConfigSyncKind.MODELS, catalogEntries::parseModel, skipped);
    List<AgentSpec> agents =
        parseCategory(document, ConfigSyncKind.AGENTS, catalogEntries::parseAgent, skipped);
    agents = resolveDocumentSubagents(agents);
    List<EnvironmentSpec> environments =
        parseCategory(
            document, ConfigSyncKind.ENVIRONMENTS, platformEntries::parseEnvironment, skipped);
    List<PluginSpec> plugins =
        parseCategory(document, ConfigSyncKind.PLUGINS, pluginEntries::parsePlugin, skipped);
    plugins = pluginEntries.resolveAgentReferences(plugins, agents);
    return new ParsedDocument(providers, models, agents, environments, plugins, skipped);
  }

  /**
   * Normalize v1 references before planning; old exports used bare names even for local children.
   */
  private static List<AgentSpec> resolveDocumentSubagents(List<AgentSpec> agents) {
    return agents.stream()
        .map(
            parent -> {
              List<String> references =
                  parent.subagentNames().stream()
                      .map(
                          key -> {
                            return resolveDocumentAgentReference(key, agents);
                          })
                      .toList();
              return new AgentSpec(
                  parent.name(),
                  parent.builtinModel(),
                  parent.properties(),
                  references,
                  parent.skillNames(),
                  parent.environmentName());
            })
        .toList();
  }

  static String resolveDocumentAgentReference(String key, List<AgentSpec> agents) {
    if (key.contains("/")) {
      return key;
    }
    var matches =
        agents.stream()
            .filter(
                agent ->
                    ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, agent.name())
                        .equals(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, key)))
            .toList();
    if (matches.stream().anyMatch(agent -> agent.environmentName() == null)) {
      return key;
    }
    if (matches.size() > 1) {
      throw DomainException.validation(
          "config_sync", "ambiguous local subagent reference; specify name and environment");
    }
    return matches.isEmpty() ? key : matches.getFirst().key();
  }

  /** 按文档顺序读一类条目：读取器返回 {@code null} 表示按契约 skip 该条目，其余进入候选集合；返回前判定文件内业务名唯一。 */
  private static <S> List<S> parseCategory(
      Map<String, Object> document,
      ConfigSyncKind kind,
      CategoryEntries<S> reader,
      List<ConfigSyncSkipped> skipped) {
    List<String> declared = new ArrayList<>();
    List<S> specs = new ArrayList<>();
    for (ConfigSyncEntry entry : ConfigSyncEntrySupport.entries(document, kind)) {
      S spec = reader.read(entry, skipped, declared);
      if (spec != null) {
        specs.add(spec);
      }
    }
    ConfigSyncEntrySupport.requireDistinct(declared, kind);
    return specs;
  }

  /** 一类条目的读取器：消费已知字段、追加业务名并返回强类型候选，skip 时返回 {@code null}。 */
  @FunctionalInterface
  private interface CategoryEntries<S> {

    S read(ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared);
  }

  /** 解析得到的强类型候选项与条目级 skip。 */
  public record ParsedDocument(
      List<ProviderSpec> providers,
      List<ModelSpec> models,
      List<AgentSpec> agents,
      List<EnvironmentSpec> environments,
      List<PluginSpec> plugins,
      List<ConfigSyncSkipped> skipped) {}

  public record ProviderSpec(String name, ProviderCreateDTO properties) {

    ProviderType providerType() {
      return properties.getProviderType();
    }
  }

  public record ModelSpec(String name, ModelKind kind, ModelCreateDTO properties) {

    String providerName() {
      return properties instanceof SingleModelCreateDTO single ? single.getProviderName() : null;
    }

    ModelConfigDTO config() {
      return properties instanceof SingleModelCreateDTO single ? single.getConfig() : null;
    }

    ModelGroupConfigDTO group() {
      return properties instanceof ModelGroupCreateDTO group ? group.getGroup() : null;
    }
  }

  public record AgentSpec(
      String name,
      ModelSelection builtinModel,
      AgentEditablePropertiesDTO properties,
      List<String> subagentNames,
      List<String> skillNames,
      String environmentName) {
    public String key() {
      return environmentName == null ? name : environmentName + "/" + name;
    }

    public AgentSpec {
      subagentNames = List.copyOf(subagentNames);
      skillNames = List.copyOf(skillNames);
    }

    AgentSpec withSkillNames(List<String> names) {
      return new AgentSpec(name, builtinModel, properties, subagentNames, names, environmentName);
    }
  }

  public record EnvironmentSpec(String name, String note, DaemonConfigDTO daemonConfig) {}

  /**
   * 已安装插件的普通配置条目：安装身份加该插件 schema 归一化后的普通值文本。
   *
   * <p>只承载 wire 上的两个字段；修订、秘密与其它身份事实都不属于 portable 条目。
   */
  public record PluginSpec(String pluginId, String valuesJson) {}
}
