package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 子代理的裸名称只指向无环境 Agent。 */
class ConfigSyncSubagentReferencesTest {

  private static final String ENVIRONMENT = "archlinux";
  private static final String FORMAT = "kk-studio-user-config-v1";

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncParser parser = ConfigSyncFixtures.parser(yaml);
  private final HarnessCatalog toolCatalog = mock(HarnessCatalog.class);
  private final ConfigSyncPlanner planner =
      new ConfigSyncPlanner(
          toolCatalog,
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          noPlugins(toolCatalog));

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
  void portableObjectReferencesAreAcceptedForSubagents() {
    Map<String, Object> reference = Map.of("name", "coder", "environment", ENVIRONMENT);
    ConfigSyncPlan plan =
        plan(
            document(
                ConfigSyncFixtures.mapOf(
                    "agents",
                    List.of(builtinAgent("parent", List.of(reference)), localAgent("coder")))));

    assertTrue(plan.skipped().isEmpty(), () -> "all references must resolve: " + plan.skipped());
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "parent")));
    assertTrue(
        plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, ENVIRONMENT + "/coder")));
  }

  @Test
  void exportedBoundAgentReferencesReimportWithTheSamePlan() {
    var environment = ConfigSyncFixtures.environment(ENVIRONMENT);
    Agent coder =
        Agent.builder()
            .id(UUID.nameUUIDFromBytes("coder".getBytes(StandardCharsets.UTF_8)))
            .name("coder")
            .config(
                new AgentConfig.Local(environment.getId(), "claude", null, null, null, List.of()))
            .version(0L)
            .build();
    Agent parent =
        ConfigSyncFixtures.agent("parent", "m", List.of(), List.of()).toBuilder()
            .subagentIds(List.of(coder.id()))
            .build();
    var snapshot =
        ConfigSyncFixtures.snapshot(
            List.of(ConfigSyncFixtures.provider("p")),
            List.of(ConfigSyncFixtures.model("p", "m")),
            List.of(coder, parent),
            List.of(environment));
    var graph = new ConfigSyncGraph(ConfigSyncFixtures.GROUP_CONFIG_CODEC);
    var exporter =
        new ConfigSyncExporter(
            ConfigSyncFixtures.MODEL_CONFIG_PARSER,
            ConfigSyncFixtures.GROUP_CONFIG_CODEC,
            yaml,
            ConfigSyncFixtures.registry());
    List<ConfigSyncRef> exportedRefs =
        graph.expand(
            graph.graph(snapshot), List.of(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, "parent")));
    String exported = exporter.export(snapshot, exportedRefs);
    ConfigSyncParser.ParsedDocument parsed = parser.parse(exported);

    ConfigSyncPlan plan =
        planner.plan(
            ConfigSyncFixtures.OWNER_USER_ID,
            parsed,
            ConfigSyncFixtures.snapshot(List.of(), List.of(), List.of(), List.of()));
    assertTrue(plan.skipped().isEmpty(), () -> "reimport must not skip: " + plan.skipped());
    assertEquals(Set.copyOf(exportedRefs), Set.copyOf(plan.imported()));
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

  private static String reason(List<ConfigSyncSkipped> skipped, ConfigSyncKind kind, String name) {
    return skipped.stream()
        .filter(entry -> entry.getKind() == kind && name.equals(entry.getName()))
        .map(ConfigSyncSkipped::getReason)
        .findFirst()
        .orElseThrow();
  }
}
