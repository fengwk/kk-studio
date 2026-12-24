package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.contributor.api.ContributionId;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.AgentSpec;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Tests Agent dependency resolution for model, subagent, and runtime tool availability. */
class ConfigSyncAgentPlanningTest {

  // Missing model and subagent references produce precise skip reasons.
  @Test
  void reportsMissingModelAndSubagentDependencies() {
    RuntimeToolCatalog tools = mock(RuntimeToolCatalog.class);
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    List<ConfigSyncRef> imported = new ArrayList<>();
    var plan =
        new ConfigSyncAgentPlanning()
            .plan(
                List.of(
                    agent(
                        "missing-model", new ModelSelection("absent", null), List.of(), List.of()),
                    agent("missing-subagent", null, List.of(), List.of("ghost")),
                    agent("missing-environment", null, List.of(), List.of(), "absent-env")),
                ConfigSyncFixtures.snapshot(List.of(), List.of(), List.of(), List.of()),
                Set.of(),
                Set.of("env"),
                tools,
                skipped,
                imported);

    assertEquals("missing model: absent", reason(skipped, "missing-model"));
    assertEquals("missing subagent: ghost", reason(skipped, "missing-subagent"));
    assertEquals(
        "missing environment: absent-env", reason(skipped, "absent-env/missing-environment"));
    assertTrue(plan.pool().isEmpty());
    assertTrue(imported.isEmpty());
  }

  // Only selectable catalog tools satisfy dependencies; an absent tools list is allowed.
  @Test
  void requiresSelectableToolsButAllowsSelectableContributions() {
    RuntimeToolCatalog tools = mock(RuntimeToolCatalog.class);
    ToolContribution hiddenContribution = contribution(ToolVisibility.INTERNAL);
    ToolContribution selectableContribution = contribution(ToolVisibility.SELECTABLE);
    when(tools.findTool("hidden")).thenReturn(Optional.of(hiddenContribution));
    when(tools.findTool("selectable")).thenReturn(Optional.of(selectableContribution));
    when(tools.findTool("unknown")).thenReturn(Optional.empty());
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    List<ConfigSyncRef> imported = new ArrayList<>();
    var plan =
        new ConfigSyncAgentPlanning()
            .plan(
                List.of(
                    agent("unknown-tool", null, List.of("unknown"), List.of()),
                    agent("hidden-tool", null, List.of("hidden"), List.of()),
                    agent("selectable-tool", null, List.of("selectable"), List.of()),
                    agent("no-tool-list", null, null, List.of())),
                ConfigSyncFixtures.snapshot(List.of(), List.of(), List.of(), List.of()),
                Set.of(),
                Set.of("env"),
                tools,
                skipped,
                imported);

    assertEquals("unsupported or unknown agent tool: unknown", reason(skipped, "unknown-tool"));
    assertEquals("unsupported or unknown agent tool: hidden", reason(skipped, "hidden-tool"));
    assertEquals(
        List.of("selectable-tool", "no-tool-list"),
        plan.ordered().stream().map(AgentSpec::name).toList());
    assertEquals(
        List.of(
            new ConfigSyncRef(ConfigSyncKind.AGENTS, "selectable-tool"),
            new ConfigSyncRef(ConfigSyncKind.AGENTS, "no-tool-list")),
        imported);
  }

  // Removing a candidate invalidates dependents on the next dependency-resolution pass.
  @Test
  void removesCandidatesUntilSubagentDependenciesReachAFixedPoint() {
    RuntimeToolCatalog tools = mock(RuntimeToolCatalog.class);
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    var plan =
        new ConfigSyncAgentPlanning()
            .plan(
                List.of(
                    agent("parent", null, List.of(), List.of("child")),
                    agent("child", new ModelSelection("absent", null), List.of(), List.of())),
                ConfigSyncFixtures.snapshot(List.of(), List.of(), List.of(), List.of()),
                Set.of(),
                Set.of("env"),
                tools,
                skipped,
                new ArrayList<>());

    assertTrue(plan.pool().isEmpty());
    assertEquals("missing subagent: child", reason(skipped, "parent"));
    assertEquals("missing model: absent", reason(skipped, "child"));
  }

  // Missing skills are listed one by one while the Agent and its dependents still import.
  @Test
  void keepsAgentAndAvailableSkillsWhenSomeSkillsAreMissing() {
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    List<ConfigSyncRef> imported = new ArrayList<>();
    var plan =
        new ConfigSyncAgentPlanning()
            .plan(
                List.of(
                    agent("child", null, List.of(), List.of())
                        .withSkillNames(List.of("gone", "b", "Lost", "a")),
                    agent("parent", null, List.of(), List.of("child"))),
                ConfigSyncFixtures.withSkillLibrary(
                    ConfigSyncFixtures.snapshot(List.of(), List.of(), List.of(), List.of()),
                    "a",
                    "b",
                    "lost"),
                Set.of(),
                Set.of(),
                mock(RuntimeToolCatalog.class),
                skipped,
                imported);

    assertEquals(
        List.of(
            new ConfigSyncSkipped(ConfigSyncKind.AGENTS, "child", "missing skill: gone"),
            new ConfigSyncSkipped(ConfigSyncKind.AGENTS, "child", "missing skill: Lost")),
        skipped);
    assertEquals(List.of("b", "a"), plan.ordered().getFirst().skillNames());
    assertEquals(
        List.of(
            new ConfigSyncRef(ConfigSyncKind.AGENTS, "child"),
            new ConfigSyncRef(ConfigSyncKind.AGENTS, "parent")),
        imported);
    assertEquals(Set.of("child", "parent"), plan.pool());
  }

  private static AgentSpec agent(
      String name, ModelSelection selection, List<String> tools, List<String> subagents) {
    return agent(name, selection, tools, subagents, null);
  }

  private static AgentSpec agent(
      String name,
      ModelSelection selection,
      List<String> tools,
      List<String> subagents,
      String environmentName) {
    AgentEditablePropertiesDTO properties = new AgentEditablePropertiesDTO();
    properties.setDriver(environmentName == null ? "builtin" : "local");
    properties.setTools(tools);
    return new AgentSpec(name, selection, properties, subagents, List.of(), environmentName);
  }

  private static ToolContribution contribution(ToolVisibility visibility) {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            "sample",
            "Test tool",
            "text",
            new InputSchema("test", Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            Duration.ZERO);
    Tool tool = mock(Tool.class);
    when(tool.descriptor()).thenReturn(descriptor);
    when(tool.requirements()).thenReturn(ToolRequirements.none());
    return new ToolContribution(
        new ContributionId(new ContributorId("test"), "sample"),
        new AgentToolDefinition(descriptor, visibility),
        tool,
        ToolRequirements.none(),
        0);
  }

  private static String reason(List<ConfigSyncSkipped> skipped, String name) {
    return skipped.stream()
        .filter(entry -> name.equals(entry.getName()))
        .map(ConfigSyncSkipped::getReason)
        .findFirst()
        .orElseThrow();
  }
}
