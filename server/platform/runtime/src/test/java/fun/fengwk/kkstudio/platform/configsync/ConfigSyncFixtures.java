package fun.fengwk.kkstudio.platform.configsync;

import static org.mockito.Mockito.mock;

import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfigValidator;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentReferenceResolver;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.SharedAssetUsageQuery;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelAbilitiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelLimitDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderConfigurationCodec;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 配置同步单测共用 fixture：用真实 codec 生成可被生产 parser 解码的模型/Agent 配置。 */
final class ConfigSyncFixtures {

  static final ObjectMapper MAPPER = JsonMapper.builder().build();
  static final AgentConfigCodec AGENT_CONFIG_CODEC = new AgentConfigCodec(MAPPER);
  static final ModelRuntimeConfigParser MODEL_CONFIG_PARSER = new ModelRuntimeConfigParser(MAPPER);
  static final ModelGroupConfigCodec GROUP_CONFIG_CODEC = new ModelGroupConfigCodec(MAPPER);
  static final ProviderConfigurationCodec PROVIDER_CONFIG_CODEC =
      new ProviderConfigurationCodec(MAPPER);
  private static final AgentEditableSupport EDITABLE_SUPPORT = new AgentEditableSupport();

  /** 真实 {@code ProviderService.validateImport}：纯静态校验，仓储与上游发现以 mock 占位。 */
  static final ProviderService PROVIDER_SERVICE =
      new ProviderService(
          mock(ProviderRepository.class),
          PROVIDER_CONFIG_CODEC,
          EDITABLE_SUPPORT,
          mock(ProviderModelDiscovery.class),
          mock(ModelRepository.class),
          MODEL_CONFIG_PARSER);

  /** 真实 {@code ModelService.validateImport}：纯静态校验，仓储以 mock 占位。 */
  static final ModelService MODEL_SERVICE =
      new ModelService(
          mock(ModelRepository.class),
          mock(ProviderRepository.class),
          EDITABLE_SUPPORT,
          MODEL_CONFIG_PARSER,
          GROUP_CONFIG_CODEC);

  /** 真实 {@code AgentService.validateImport}：纯静态校验，仓储与引用解析以 mock 占位。 */
  static final AgentService AGENT_SERVICE =
      new AgentService(
          mock(AgentRepository.class),
          mock(AgentReferenceResolver.class),
          mock(ModelRepository.class),
          MODEL_CONFIG_PARSER,
          mock(AgentConfigValidator.class),
          AGENT_CONFIG_CODEC,
          mock(AgentAccessQuery.class),
          mock(SharedAssetUsageQuery.class),
          mock(EnvironmentRepository.class),
          mock(EnvironmentRegistry.class),
          mock(ApplicationEventPublisher.class));

  private ConfigSyncFixtures() {}

  /** 构造注入了真实校验器的 Parser，供解析期硬校验测试使用；无已安装插件。 */
  static ConfigSyncParser parser(ConfigSyncYaml yaml) {
    return parser(yaml, registry());
  }

  /** 同上，但带指定安装目录，用于插件条目的解析期校验。 */
  static ConfigSyncParser parser(ConfigSyncYaml yaml, PluginRegistry pluginRegistry) {
    return new ConfigSyncParser(
        yaml, PROVIDER_SERVICE, MODEL_SERVICE, AGENT_SERVICE, pluginRegistry);
  }

  static ModelConfigDTO modelConfig() {
    ModelLimitDTO limit = new ModelLimitDTO();
    limit.setContext(1000);
    limit.setOutput(100);
    ModelAbilitiesDTO abilities = new ModelAbilitiesDTO();
    abilities.setTools(true);
    abilities.setReasoning(false);
    abilities.setInputModalities(List.of(ModelInputModality.TEXT));
    ModelPricingDTO pricing = new ModelPricingDTO();
    ModelRateSetDTO base = new ModelRateSetDTO();
    base.setInput(BigDecimal.ZERO);
    base.setOutput(BigDecimal.ZERO);
    base.setCacheRead(BigDecimal.ZERO);
    base.setCacheWrite(BigDecimal.ZERO);
    base.setCacheWriteByTtl(Map.of());
    base.setReasoning(null);
    pricing.setBase(base);
    pricing.setRules(List.of());
    pricing.setChanges(List.of());
    ModelVariantDTO variant = new ModelVariantDTO();
    variant.setId("default");
    variant.setPromptCacheRetention(PromptCacheRetention.NONE);
    ModelConfigDTO config = new ModelConfigDTO();
    config.setLimit(limit);
    config.setAbilities(abilities);
    config.setPricing(pricing);
    config.setDefaultVariant("default");
    config.setVariants(List.of(variant));
    return config;
  }

  static ModelConfigDTO modelConfigWithVariants(List<String> variantIds, String defaultVariant) {
    ModelConfigDTO config = modelConfig();
    List<ModelVariantDTO> variants = new ArrayList<>();
    for (String id : variantIds) {
      ModelVariantDTO variant = new ModelVariantDTO();
      variant.setId(id);
      variant.setPromptCacheRetention(PromptCacheRetention.NONE);
      variants.add(variant);
    }
    config.setVariants(variants);
    config.setDefaultVariant(defaultVariant);
    return config;
  }

  /** 带 limit.input 的模型配置；input 为 0 时表示显式非法值，用于未知字段不得绕过硬校验的用例。 */
  static ModelConfigDTO modelConfigWithInputLimit(int input) {
    ModelConfigDTO config = modelConfig();
    config.getLimit().setInput(input);
    return config;
  }

  static AgentConfigDTO agentConfig(List<String> tools, List<String> subagents) {
    AgentConfigDTO config = new AgentConfigDTO();
    config.setTools(tools);
    config.setSubagents(subagents);
    return config;
  }

  static Provider provider(String name) {
    return Provider.builder()
        .name(name)
        .providerType(ProviderType.OPENAI)
        .baseUrl("https://api.example.com")
        .credential("secret-key")
        .version(0L)
        .build();
  }

  static Model model(String providerName, String name) {
    return model(providerName, name, modelConfig());
  }

  static Model model(String providerName, String name, ModelConfigDTO config) {
    return Model.builder()
        .id(UUID.nameUUIDFromBytes(("model-" + name).getBytes(StandardCharsets.UTF_8)))
        .kind(ModelKind.MODEL)
        .providerName(providerName)
        .name(name)
        .modelId("gpt-4")
        .configJson(MODEL_CONFIG_PARSER.encode(config))
        .version(0L)
        .build();
  }

  /** 快照中的 GROUP 行：成员由调用方给出，便于构造「成员缺失/非 MODEL/未知 Variant」的池判定。 */
  static Model groupModel(String name, List<ModelGroupMemberDTO> members) {
    ModelGroupConfigDTO group = new ModelGroupConfigDTO();
    group.setMembers(members);
    group.setFallbackStatusCodes(List.of());
    group.setCooldownSeconds(0);
    return Model.builder()
        .id(UUID.nameUUIDFromBytes(("group-" + name).getBytes(StandardCharsets.UTF_8)))
        .kind(ModelKind.GROUP)
        .name(name)
        .groupConfigJson(GROUP_CONFIG_CODEC.encode(group))
        .groupMembers(members)
        .version(0L)
        .build();
  }

  static ModelGroupMemberDTO groupMember(String modelName, String variant) {
    ModelGroupMemberDTO member = new ModelGroupMemberDTO();
    member.setModelName(modelName);
    member.setVariant(variant);
    return member;
  }

  static Agent agent(String name, String modelName, AgentConfigDTO config) {
    return Agent.builder()
        .id(UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)))
        .subagentIds(
            config.getSubagents().stream()
                .map(n -> UUID.nameUUIDFromBytes(n.getBytes(StandardCharsets.UTF_8)))
                .toList())
        .name(name)
        .driver("builtin")
        .defaultModelId(
            UUID.nameUUIDFromBytes(("model-" + modelName).getBytes(StandardCharsets.UTF_8)))
        .tools(new ArrayList<>(config.getTools()))
        .subagentNames(new ArrayList<>(config.getSubagents()))
        .configJson(AGENT_CONFIG_CODEC.encode(config))
        .version(0L)
        .build();
  }

  static Environment environment(String name) {
    Environment environment = new Environment();
    environment.setId(UUID.randomUUID());
    environment.setName(name);
    environment.setNote("note-" + name);
    environment.setRegistrationTokenHash(RegistrationTokens.hash("token-" + name));
    DaemonConfigDTO config = new DaemonConfigDTO();

    environment.setDaemonConfig(config);
    return environment;
  }

  static ConfigSyncSnapshot snapshot(
      List<Provider> providers,
      List<Model> models,
      List<Agent> agents,
      List<Environment> environments) {
    return snapshotWithPlugins(providers, models, agents, environments, List.of());
  }

  static ConfigSyncSnapshot snapshotWithPlugins(
      List<Provider> providers,
      List<Model> models,
      List<Agent> agents,
      List<Environment> environments,
      List<PluginConfigurationRow> plugins) {
    return new ConfigSyncSnapshot(providers, models, agents, Set.of(), environments, plugins);
  }

  static ConfigSyncSnapshot withSkillLibrary(ConfigSyncSnapshot snapshot, String... names) {
    return new ConfigSyncSnapshot(
        snapshot.providers(),
        snapshot.models(),
        snapshot.agents(),
        Set.of(names),
        snapshot.environments(),
        snapshot.plugins());
  }

  static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

  static PluginConfigurationRow pluginRow(String pluginId, long revision, String valuesJson) {
    return new PluginConfigurationRow(OWNER_USER_ID, pluginId, revision, valuesJson);
  }

  static PluginRegistry registry(Plugin... plugins) {
    return new PluginRegistry(List.of(plugins));
  }

  /** 宿主依赖服务替身：Graph/Planner 只做纯声明解析，仓库替身不会被调用。 */
  static PluginAgentDependencies agentDependencies(Plugin... plugins) {
    return new PluginAgentDependencies(
        registry(plugins), mock(PluginConfigurationRepository.class), mock(AgentRepository.class));
  }

  static PluginAgentDependencies agentDependencies(
      AgentRepository definitionRepository, Plugin... plugins) {
    return new PluginAgentDependencies(
        registry(plugins), mock(PluginConfigurationRepository.class), definitionRepository);
  }

  /**
   * 合成插件：普通配置声明一个 Agent UUID 字段，供依赖与 portable-name 映射测试使用。
   *
   * <p>用于证明「插件声明 Agent 依赖」的通用机制，不引用也不猜测任何具体插件的字段或实现。名称以 {@code "!"} 开头表示插件拒绝该普通配置
   * （真实的插件会纯解析内嵌结构化配置并抛输入错误），用于证明输入边界异常被收敛为固定去敏校验失败。
   */
  static final class AgentDependencyPlugin implements Plugin {

    static final String AGENT_FIELD = "promptAgentId";
    static final String DESTINATION_FIELD = "serviceTarget";

    private static final PluginConfigSchema SCHEMA =
        new PluginConfigSchema(
            new InputSchema(
                "config",
                Map.of(
                    AGENT_FIELD, new StringSchema("prompt Agent UUID or portable name"),
                    DESTINATION_FIELD, new StringSchema("outbound service URL")),
                Set.of(),
                false),
            "{}",
            Map.of());

    private final String pluginId;
    private String lastOutboundValuesJson;

    AgentDependencyPlugin(String pluginId) {
      this.pluginId = pluginId;
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(pluginId, "Synthetic " + pluginId, "1.0.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }

    @Override
    public Set<URI> outboundDestinations(PluginConfig config) {
      lastOutboundValuesJson = config.valuesJson();
      JsonNode destination = JsonValues.readTree(config.valuesJson()).get(DESTINATION_FIELD);
      if (destination == null || !destination.isTextual()) {
        return Set.of();
      }
      return Set.of(URI.create(destination.textValue()));
    }

    String lastOutboundValuesJson() {
      return lastOutboundValuesJson;
    }

    @Override
    public Set<String> agentIdFields(PluginConfig config) {
      JsonNode node = JsonValues.readTree(config.valuesJson());
      JsonNode agent = node.get(AGENT_FIELD);
      if (agent == null || !agent.isString() || agent.stringValue().isBlank()) {
        return Set.of();
      }
      if (agent.stringValue().startsWith("!")) {
        throw new IllegalArgumentException("invalid Agent reference");
      }
      return Set.of(AGENT_FIELD);
    }
  }

  /**
   * 合成插件：声明解析抛非输入边界异常。
   *
   * <p>用于证明未知运行时错误绝不被伪装成校验失败或 skip，而是照常上抛。
   */
  static final class FailingAgentDeclarationPlugin implements Plugin {

    private final String pluginId;

    FailingAgentDeclarationPlugin(String pluginId) {
      this.pluginId = pluginId;
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(pluginId, "Failing " + pluginId, "1.0.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return AgentDependencyPlugin.SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }

    @Override
    public Set<String> agentIdFields(PluginConfig config) {
      throw new IllegalStateException("declaration failure for " + pluginId);
    }
  }

  static List<String> listOf(String... values) {
    return new ArrayList<>(Arrays.asList(values));
  }

  /** 读取与本 fixture 同包的测试 YAML 资源。 */
  static String resourceYaml(String name) {
    try (InputStream in = ConfigSyncFixtures.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing test yaml resource: " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  /** 通用「Provider p + Model m」文档基座；具体测试再追加 Agent 等段落。 */
  static String providerAndModelYaml() {
    return "format: kk-studio-user-config-v1\nproviders:\n  - name: p\n    providerType: openai\n"
        + resourceYaml("model-entry.yaml");
  }

  static Map<String, Object> mapOf(Object... keyValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int index = 0; index < keyValues.length; index += 2) {
      map.put((String) keyValues[index], keyValues[index + 1]);
    }
    return map;
  }

  /** 把 typed Agent Model config 序列化为 config sync 纯结构，便于构造文件内 Model 条目。 */
  static Map<String, Object> modelConfigMap(ModelConfigDTO config) {
    return new ConfigSyncYaml().toMap(config, "config");
  }

  /** 把 typed Agent config 序列化为 config sync 纯结构。 */
  static Map<String, Object> agentConfigMap(AgentConfigDTO config) {
    return new ConfigSyncYaml().toMap(config, "config");
  }

  /** 按纯结构 dump 完整 config sync 文档，避免内联长篇 YAML。 */
  static String documentYaml(Map<String, Object> document) {
    return new ConfigSyncYaml().dump(document);
  }
}
