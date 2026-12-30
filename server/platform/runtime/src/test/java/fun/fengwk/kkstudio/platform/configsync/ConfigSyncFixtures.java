package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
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
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfigValidator;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentReferenceResolver;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.SharedAssetUsageQuery;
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
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupMember;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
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
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 配置同步单测共用 fixture：用真实 codec 生成可被生产 parser 解码的模型/Agent 配置。 */
final class ConfigSyncFixtures {

  static final ObjectMapper MAPPER = JsonMapper.builder().build();
  static final ModelRuntimeConfigParser MODEL_CONFIG_PARSER = new ModelRuntimeConfigParser(MAPPER);
  static final ModelGroupConfigCodec GROUP_CONFIG_CODEC = new ModelGroupConfigCodec(MAPPER);
  private static final AgentEditableSupport EDITABLE_SUPPORT = new AgentEditableSupport();

  /** 真实 {@code ProviderService.validateImport}：纯静态校验，仓储与上游发现以 mock 占位。 */
  static final ProviderService PROVIDER_SERVICE =
      new ProviderService(
          mock(ProviderRepository.class),
          EDITABLE_SUPPORT,
          mock(ProviderModelDiscovery.class),
          mock(ModelRepository.class),
          MODEL_CONFIG_PARSER,
          TestIds.generator());

  /** 真实 {@code ModelService.validateImport}：纯静态校验，仓储以 mock 占位。 */
  static final ModelService MODEL_SERVICE =
      new ModelService(
          mock(ModelRepository.class),
          mock(ProviderRepository.class),
          EDITABLE_SUPPORT,
          MODEL_CONFIG_PARSER,
          GROUP_CONFIG_CODEC,
          TestIds.generator());

  /** 真实 {@code AgentService.validateImport}：纯静态校验，仓储与引用解析以 mock 占位。 */
  static final AgentService AGENT_SERVICE =
      new AgentService(
          mock(AgentRepository.class),
          mock(AgentReferenceResolver.class),
          mock(ModelRepository.class),
          MODEL_CONFIG_PARSER,
          new AgentConfigValidator(
              new HarnessCatalog(List.of()), noPlugins(new HarnessCatalog(List.of()))),
          mock(AgentAccessQuery.class),
          mock(SharedAssetUsageQuery.class),
          mock(EnvironmentRepository.class),
          mock(EnvironmentRegistry.class),
          mock(ApplicationEventPublisher.class),
          TestIds.generator());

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
        .groupMembers(
            members.stream()
                .map(
                    member ->
                        new ModelGroupMember(
                            UUID.nameUUIDFromBytes(
                                ("member-" + member.getModelName())
                                    .getBytes(StandardCharsets.UTF_8)),
                            member.getModelName(),
                            member.getVariant()))
                .toList())
        .version(0L)
        .build();
  }

  static ModelGroupMemberDTO groupMember(String modelName, String variant) {
    ModelGroupMemberDTO member = new ModelGroupMemberDTO();
    member.setModelName(modelName);
    member.setVariant(variant);
    return member;
  }

  static Agent agent(String name, String modelName, List<String> tools, List<String> subagents) {
    return Agent.builder()
        .id(UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)))
        .subagentIds(
            subagents.stream()
                .map(n -> UUID.nameUUIDFromBytes(n.getBytes(StandardCharsets.UTF_8)))
                .toList())
        .name(name)
        .config(
            new AgentConfig.Builtin(
                UUID.nameUUIDFromBytes(("model-" + modelName).getBytes(StandardCharsets.UTF_8)),
                null,
                null,
                new ArrayList<>(tools)))
        .version(0L)
        .build();
  }

  static Environment environment(String name) {
    Environment environment = new Environment();
    environment.setId(TestIds.next());
    environment.setName(name);
    environment.setNote("note-" + name);
    environment.setRegistrationTokenHash(RegistrationTokens.hash("token-" + name));
    DaemonConfigDTO config = new DaemonConfigDTO();

    environment.setConfigJson(DaemonConfigCodec.write(config));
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

  static final Long OWNER_USER_ID = TestIds.id(1);

  static PluginConfigurationRow pluginRow(String pluginId, long revision, String valuesJson) {
    return new PluginConfigurationRow(pluginId, revision, valuesJson);
  }

  static PluginRegistry registry(Plugin... plugins) {
    return new PluginRegistry(List.of(plugins));
  }

  static final class LabelPlugin implements Plugin {

    static final String LABEL_FIELD = "label";
    static final String DESTINATION_FIELD = "serviceTarget";

    private static final PluginConfigSchema SCHEMA =
        new PluginConfigSchema(
            new InputSchema(
                "config",
                Map.of(
                    LABEL_FIELD, new StringSchema("label"),
                    DESTINATION_FIELD, new StringSchema("outbound service URL")),
                Set.of(),
                false),
            "{}",
            Map.of());

    private final String pluginId;
    private String lastOutboundValuesJson;

    LabelPlugin(String pluginId) {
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

  /** 按纯结构 dump 完整 config sync 文档，避免内联长篇 YAML。 */
  static String documentYaml(Map<String, Object> document) {
    return new ConfigSyncYaml().dump(document);
  }
}
