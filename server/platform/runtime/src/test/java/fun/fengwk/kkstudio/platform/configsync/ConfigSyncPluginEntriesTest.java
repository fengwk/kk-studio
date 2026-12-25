package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.AgentDependencyPlugin;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.testing.TestCatalogSources;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 插件配置与子代理引用按 portable 名称区分环境绑定：裸名称只指向无环境 Agent。 */
class ConfigSyncPluginEntriesTest {

  private static final String PLUGIN = "agent.dependent";
  private static final String ENVIRONMENT = "archlinux";
  private static final String FORMAT = "kk-studio-user-config-v1";
  private static final String AGENT_FIELD = AgentDependencyPlugin.AGENT_FIELD;

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final AgentDependencyPlugin plugin = new AgentDependencyPlugin(PLUGIN);
  private final ConfigSyncParser parser =
      ConfigSyncFixtures.parser(yaml, ConfigSyncFixtures.registry(plugin));
  private final ConfigSyncPlanner planner =
      new ConfigSyncPlanner(
          TestCatalogSources.singleLease(mock(RuntimeToolCatalog.class)),
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          ConfigSyncFixtures.agentDependencies(plugin));

  @Test
  void barePluginReferenceToEnvironmentBoundAgentIsRejected() {
    ConfigSyncPlan plan =
        plan(
            document(
                ConfigSyncFixtures.mapOf(
                    "agents", List.of(localAgent("coder")),
                    "plugins", List.of(pluginEntry("coder")))));

    assertTrue(plan.plugins().isEmpty());
    assertEquals("missing agent: coder", reason(plan.skipped(), ConfigSyncKind.PLUGINS, PLUGIN));
    assertTrue(
        plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, ENVIRONMENT + "/coder")));
  }

  @Test
  void bareSubagentReferenceToEnvironmentBoundAgentIsRejected() {
    ConfigSyncPlan plan =
        plan(
            document(
                ConfigSyncFixtures.mapOf(
                    "agents",
                    List.of(builtinAgent("parent", List.of("coder")), localAgent("coder")))));

    assertTrue(plan.agents().stream().noneMatch(agent -> "parent".equals(agent.name())));
    assertEquals(
        "missing subagent: coder", reason(plan.skipped(), ConfigSyncKind.AGENTS, "parent"));
    assertTrue(
        plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, ENVIRONMENT + "/coder")));
  }

  @Test
  void portableObjectReferencesAreAcceptedForSubagentsAndPlugins() {
    Map<String, Object> reference = Map.of("name", "coder", "environment", ENVIRONMENT);
    ConfigSyncPlan plan =
        plan(
            document(
                ConfigSyncFixtures.mapOf(
                    "agents",
                    List.of(builtinAgent("parent", List.of(reference)), localAgent("coder")),
                    "plugins",
                    List.of(pluginEntry(reference)))));

    assertTrue(plan.skipped().isEmpty(), () -> "all references must resolve: " + plan.skipped());
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "parent")));
    assertTrue(
        plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, ENVIRONMENT + "/coder")));
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.PLUGINS, PLUGIN)));
  }

  @Test
  void exportedBoundAgentReferencesReimportWithTheSamePlan() {
    var environment = ConfigSyncFixtures.environment(ENVIRONMENT);
    Agent coder =
        Agent.builder()
            .id(UUID.nameUUIDFromBytes("coder".getBytes(StandardCharsets.UTF_8)))
            .name("coder")
            .driver("local")
            .environmentId(environment.getId())
            .runtime("claude")
            .version(0L)
            .build();
    Agent parent =
        ConfigSyncFixtures.agent("parent", "m", List.of(), List.of()).toBuilder()
            .subagentIds(List.of(coder.id()))
            .build();
    var snapshot =
        ConfigSyncFixtures.snapshotWithPlugins(
            List.of(ConfigSyncFixtures.provider("p")),
            List.of(ConfigSyncFixtures.model("p", "m")),
            List.of(coder, parent),
            List.of(environment),
            List.of(ConfigSyncFixtures.pluginRow(PLUGIN, 1L, pluginValues(coder.id().toString()))));
    var graph =
        new ConfigSyncGraph(
            ConfigSyncFixtures.GROUP_CONFIG_CODEC, ConfigSyncFixtures.agentDependencies(plugin));
    var exporter =
        new ConfigSyncExporter(
            ConfigSyncFixtures.MODEL_CONFIG_PARSER,
            ConfigSyncFixtures.GROUP_CONFIG_CODEC,
            yaml,
            ConfigSyncFixtures.agentDependencies(plugin),
            ConfigSyncFixtures.registry(plugin));
    List<ConfigSyncRef> exportedRefs =
        graph.expand(
            graph.graph(snapshot),
            List.of(
                ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, "parent"),
                ConfigSyncRefs.ref(ConfigSyncKind.PLUGINS, PLUGIN)));
    String exported = exporter.export(snapshot, exportedRefs);
    ConfigSyncParser.ParsedDocument parsed = parser.parse(exported);

    JsonNode pluginReference =
        JsonValues.readTree(parsed.plugins().getFirst().valuesJson()).path(AGENT_FIELD);
    assertTrue(pluginReference.isObject());
    assertEquals("coder", pluginReference.path("name").asString());
    assertEquals(ENVIRONMENT, pluginReference.path("environment").asString());

    ConfigSyncPlan plan =
        planner.plan(
            ConfigSyncFixtures.OWNER_USER_ID,
            parsed,
            ConfigSyncFixtures.snapshot(List.of(), List.of(), List.of(), List.of()));
    assertTrue(plan.skipped().isEmpty(), () -> "reimport must not skip: " + plan.skipped());
    assertEquals(Set.copyOf(exportedRefs), Set.copyOf(plan.imported()));
    JsonNode importedPluginReference =
        JsonValues.readTree(plan.plugins().getFirst().valuesJson()).path(AGENT_FIELD);
    assertEquals(pluginReference, importedPluginReference);
  }

  private ConfigSyncPlan plan(String yamlText) {
    return planner.plan(
        ConfigSyncFixtures.OWNER_USER_ID,
        parser.parse(yamlText),
        ConfigSyncFixtures.snapshot(
            List.of(ConfigSyncFixtures.provider("p")),
            List.of(ConfigSyncFixtures.model("p", "m")),
            List.of(),
            List.of(ConfigSyncFixtures.environment(ENVIRONMENT))));
  }

  private static String document(Map<String, Object> content) {
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("format", FORMAT);
    document.putAll(content);
    return ConfigSyncFixtures.documentYaml(document);
  }

  private static Map<String, Object> localAgent(String name) {
    return Map.of(
        "name", name, "driver", "local", "environmentName", ENVIRONMENT, "runtime", "claude");
  }

  private static Map<String, Object> builtinAgent(String name, List<?> subagents) {
    return Map.of(
        "name",
        name,
        "driver",
        "builtin",
        "defaultModelName",
        "m",
        "tools",
        List.of(),
        "skills",
        List.of(),
        "subagents",
        subagents);
  }

  private static Map<String, Object> pluginEntry(Object agentReference) {
    JsonNode values = ConfigSyncFixtures.MAPPER.valueToTree(Map.of(AGENT_FIELD, agentReference));
    return Map.of("pluginId", PLUGIN, "valuesJson", JsonValues.write(values));
  }

  private static String pluginValues(String agentId) {
    return JsonValues.write(ConfigSyncFixtures.MAPPER.valueToTree(Map.of(AGENT_FIELD, agentId)));
  }

  private static String reason(List<ConfigSyncSkipped> skipped, ConfigSyncKind kind, String name) {
    return skipped.stream()
        .filter(entry -> entry.getKind() == kind && name.equals(entry.getName()))
        .map(ConfigSyncSkipped::getReason)
        .findFirst()
        .orElseThrow();
  }
}
