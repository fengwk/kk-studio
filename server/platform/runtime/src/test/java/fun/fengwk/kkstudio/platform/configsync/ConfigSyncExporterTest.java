package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agent;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.environment;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.groupMember;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.groupModel;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.modelConfigWithVariants;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigCodec;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Exported user files contain portable configuration only, never credentials or runtime identity.
 */
class ConfigSyncExporterTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncExporter exporter =
      new ConfigSyncExporter(
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          yaml,
          ConfigSyncFixtures.registry());

  @Test
  void rejectsNonPortablePluginDestinationWithoutEchoingItsQuery() {
    String id = "custom.outbound.plugin";
    var plugin = new ConfigSyncFixtures.LabelPlugin(id);
    var pluginExporter =
        new ConfigSyncExporter(
            ConfigSyncFixtures.MODEL_CONFIG_PARSER,
            ConfigSyncFixtures.GROUP_CONFIG_CODEC,
            yaml,
            ConfigSyncFixtures.registry(plugin));
    String values = "{\"serviceTarget\":\"https://service.example?token=marker\"}";
    var snapshot =
        ConfigSyncFixtures.snapshotWithPlugins(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(ConfigSyncFixtures.pluginRow(id, 3L, values)));
    var error =
        assertThrows(
            DomainException.class,
            () ->
                pluginExporter.export(
                    snapshot, List.of(new ConfigSyncRef(ConfigSyncKind.PLUGINS, id))));
    assertEquals(values, plugin.lastOutboundValuesJson());
    assertFalse(error.getMessage().contains("marker"));
  }

  @Test
  void localAgentWithDeletedEnvironmentRequiresRebindBeforeExport() {
    var deletedEnvironment = ConfigSyncFixtures.environment("deleted-env");
    deletedEnvironment.setDeletedAt(Instant.now());
    Agent local =
        Agent.builder()
            .name("orphan")
            .config(
                new AgentConfig.Local(
                    deletedEnvironment.getId(), "claude", null, null, null, List.of()))
            .build();
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                exporter.export(
                    snapshot(List.of(), List.of(), List.of(local), List.of(deletedEnvironment)),
                    List.of(ref(ConfigSyncKind.AGENTS, "deleted-env/orphan"))));
    assertEquals("CONFLICT", error.code().toString());
    assertEquals("AGENT_ENVIRONMENT_UNAVAILABLE", error.reason());
  }

  /** 未配置超时导出为产品默认值，重试覆盖省略 null 并保留空数组。 */
  @Test
  void exportProviderFillsDefaultTimeoutsAndPreservesRetryOverrideShape() {
    var defaulted = provider("p-default");
    var disabled =
        provider("p-disabled").toBuilder()
            .httpRetryPolicy(new ModelHttpErrorPolicy(List.of()))
            .build();
    String text =
        exporter.export(
            snapshot(List.of(defaulted, disabled), List.of(), List.of(), List.of()),
            List.of(
                ref(ConfigSyncKind.PROVIDERS, "p-default"),
                ref(ConfigSyncKind.PROVIDERS, "p-disabled")));

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> providers =
        (List<Map<String, Object>>) yaml.parse(text).get("providers");
    Map<String, Object> defaultedEntry =
        providers.stream()
            .filter(entry -> "p-default".equals(entry.get("name")))
            .findFirst()
            .orElseThrow();
    assertEquals(1_800_000L, ((Number) defaultedEntry.get("modelCallTimeoutMillis")).longValue());
    assertEquals(120_000L, ((Number) defaultedEntry.get("modelCallIdleTimeoutMillis")).longValue());
    assertFalse(defaultedEntry.containsKey("modelHttpRetryStatusCodes"));

    Map<String, Object> disabledEntry =
        providers.stream()
            .filter(entry -> "p-disabled".equals(entry.get("name")))
            .findFirst()
            .orElseThrow();
    assertEquals(List.of(), disabledEntry.get("modelHttpRetryStatusCodes"));
  }

  @Test
  void exportIncludesProviderHttpRetryOverride() {
    var configured =
        provider("p").toBuilder()
            .httpRetryPolicy(new ModelHttpErrorPolicy(List.of(408, 429)))
            .build();
    String text =
        exporter.export(
            snapshot(List.of(configured), List.of(), List.of(), List.of()),
            List.of(ref(ConfigSyncKind.PROVIDERS, "p")));

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> providers =
        (List<Map<String, Object>>) yaml.parse(text).get("providers");
    assertEquals(List.of(408, 429), providers.get(0).get("modelHttpRetryStatusCodes"));
  }

  @Test
  void agentExportsUseFlatBuiltinAndLocalShapes() {
    Model model = model("p", "m");
    Agent builtin =
        agent("builtin-agent", "m", List.of("tool"), List.of()).toBuilder()
            .config(
                new AgentConfig.Builtin(
                    model.id(), null, "default", new ArrayList<>(List.of("tool"))))
            .skillNames(List.of("skill"))
            .build();
    var environment = environment("dev-env");
    Agent local =
        Agent.builder()
            .name("local-agent")
            .config(
                new AgentConfig.Local(
                    environment.getId(),
                    "claude",
                    "sonnet",
                    "high",
                    "general-purpose",
                    List.of("--verbose")))
            .skillNames(List.of("Git Helper"))
            .useProjectSkills(true)
            .allowDelegation(true)
            .build();
    var snapshot =
        snapshot(List.of(), List.of(model), List.of(builtin, local), List.of(environment));

    String exported =
        exporter.export(
            snapshot,
            List.of(
                ref(ConfigSyncKind.AGENTS, "builtin-agent"),
                ref(ConfigSyncKind.AGENTS, "dev-env/local-agent")));
    Map<String, Object> document = yaml.parse(exported);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> agents = (List<Map<String, Object>>) document.get("agents");
    Map<String, Object> builtinEntry = agents.get(0);
    assertEquals("builtin", builtinEntry.get("driver"));
    assertEquals("m", builtinEntry.get("defaultModelName"));
    assertEquals("default", builtinEntry.get("variant"));
    assertEquals(List.of("tool"), builtinEntry.get("tools"));
    assertEquals(List.of("skill"), builtinEntry.get("skills"));
    assertFalse(builtinEntry.containsKey("useProjectSkills"));
    assertFalse(builtinEntry.containsKey("allowDelegation"));

    Map<String, Object> localEntry = agents.get(1);
    assertEquals("local", localEntry.get("driver"));
    assertEquals("dev-env", localEntry.get("environmentName"));
    assertEquals("claude", localEntry.get("runtime"));
    assertEquals("sonnet", localEntry.get("model"));
    assertEquals("high", localEntry.get("effort"));
    assertEquals("general-purpose", localEntry.get("nativeAgent"));
    assertEquals(List.of("--verbose"), localEntry.get("launchArgs"));
    assertEquals(List.of("Git Helper"), localEntry.get("skills"));
    assertEquals(true, localEntry.get("useProjectSkills"));
    assertEquals(true, localEntry.get("allowDelegation"));
    assertFalse(localEntry.containsKey("environmentId"));
    assertFalse(localEntry.containsKey("defaultModelName"));
  }

  @Test
  void exportOmitsCredentialsTokenHashesIdentityAndSharedSettings() {
    var state = snapshot(List.of(provider("p")), List.of(), List.of(), List.of(environment("env")));
    String text =
        exporter.export(
            state,
            List.of(ref(ConfigSyncKind.PROVIDERS, "p"), ref(ConfigSyncKind.ENVIRONMENTS, "env")));
    Map<String, Object> document = yaml.parse(text);

    assertEquals("kk-studio-user-config-v1", document.get("format"));
    @SuppressWarnings("unchecked")
    Map<String, Object> providerEntry =
        ((List<Map<String, Object>>) document.get("providers")).get(0);
    assertEquals(
        Set.of(
            "name",
            "providerType",
            "baseUrl",
            "modelCallTimeoutMillis",
            "modelCallIdleTimeoutMillis"),
        providerEntry.keySet());

    @SuppressWarnings("unchecked")
    Map<String, Object> environmentEntry =
        ((List<Map<String, Object>>) document.get("environments")).get(0);
    assertEquals(Set.of("name", "note", "daemonConfig"), environmentEntry.keySet());
    assertEquals("env", environmentEntry.get("name"));
    Map<?, ?> daemonConfig = (Map<?, ?>) environmentEntry.get("daemonConfig");
    assertEquals(
        Set.of(
            "bashExecutable",
            "lsp",
            "proxyUrl",
            "mcpServers",
            "builtinAgentsMdPaths",
            "localAgent"),
        daemonConfig.keySet());
    assertFalse(document.containsKey("settings"));
  }

  @Test
  void environmentExportIncludesStudioFieldsButNeverMcpSecrets() {
    var env = environment("studio");
    env.setDaemonConfig(
        DaemonConfigCodec.read(
            "{\"builtinAgentsMdPaths\":[\"~/.agents/AGENTS.md\",\"/etc/agents.md\"],"
                + "\"lsp\":{\"servers\":{\"java\":{\"command\":[\"jdtls\"],\"extensions\":[\".java\"],"
                + "\"enabled\":false,\"env\":{\"JAVA_HOME\":\"/jdk\"}}}},"
                + "\"mcpServers\":{\"tools\":{\"type\":\"stdio\",\"command\":\"mcp\","
                + "\"description\":\"Search\",\"timeoutSeconds\":90,\"cwd\":\"~/work\","
                + "\"includeTools\":[\"find\"],\"env\":{\"TOKEN\":\"private-token\"}}}}"));
    String text =
        exporter.export(
            snapshot(List.of(), List.of(), List.of(), List.of(env)),
            List.of(ref(ConfigSyncKind.ENVIRONMENTS, "studio")));
    Map<String, Object> document = yaml.parse(text);
    @SuppressWarnings("unchecked")
    Map<String, Object> config =
        (Map<String, Object>)
            ((List<Map<String, Object>>) document.get("environments")).get(0).get("daemonConfig");
    @SuppressWarnings("unchecked")
    Map<String, Object> lsp = (Map<String, Object>) config.get("lsp");
    @SuppressWarnings("unchecked")
    Map<String, Object> java =
        (Map<String, Object>) ((Map<String, Object>) lsp.get("servers")).get("java");
    assertEquals(
        List.of("~/.agents/AGENTS.md", "/etc/agents.md"), config.get("builtinAgentsMdPaths"));
    assertEquals(false, java.get("enabled"));
    assertEquals(Map.of("JAVA_HOME", "/jdk"), java.get("env"));
    @SuppressWarnings("unchecked")
    Map<String, Object> mcp =
        (Map<String, Object>) ((Map<String, Object>) config.get("mcpServers")).get("tools");
    assertEquals("Search", mcp.get("description"));
    assertEquals(90, mcp.get("timeoutSeconds"));
    assertEquals("~/work", mcp.get("cwd"));
    assertEquals(List.of("find"), mcp.get("includeTools"));
    assertFalse(mcp.containsKey("env"));
    assertFalse(text.contains("private-token"));
  }

  @Test
  void modelGroupAndSelectedVariantSurvivePortableRoundTrip() {
    Model selectedModel = model("p", "m", modelConfigWithVariants(List.of("fast", "safe"), "fast"));
    Model group = groupModel("pool", List.of(groupMember("m", "safe")));
    var state =
        snapshot(List.of(provider("p")), List.of(selectedModel, group), List.of(), List.of());
    String text =
        exporter.export(
            state, List.of(ref(ConfigSyncKind.MODELS, "m"), ref(ConfigSyncKind.MODELS, "pool")));
    var parsed = ConfigSyncFixtures.parser(yaml).parse(text);

    assertEquals(
        List.of("fast", "safe"),
        parsed.models().get(0).config().getVariants().stream().map(v -> v.getId()).toList());
    assertEquals("safe", parsed.models().get(1).group().getMembers().get(0).getVariant());
  }

  private static ConfigSyncRef ref(ConfigSyncKind kind, String name) {
    return new ConfigSyncRef(kind, name);
  }
}
