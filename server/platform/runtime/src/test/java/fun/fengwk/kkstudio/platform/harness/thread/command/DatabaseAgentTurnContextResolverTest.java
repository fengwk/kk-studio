package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.catalog.tool.TestRuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptComposer;
import fun.fengwk.kkstudio.platform.harness.task.CollaborationContext;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.harness.tool.BuiltinFileToolsTestSupport;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** Resolves only accepted frozen Agent and prepared host facts into the Builtin system prompt. */
class DatabaseAgentTurnContextResolverTest {

  private static final UUID AGENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");
  private static final UUID OWNER_ID = UUID.fromString("00000000-0000-0000-0000-000000000102");
  private static final UUID ENVIRONMENT_UUID =
      UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final EnvironmentId ENVIRONMENT_ID = EnvironmentId.of(ENVIRONMENT_UUID);
  private static final UUID THREAD_ID = UUID.fromString("00000000-0000-0000-0000-000000000103");
  private static final UUID ROOT_SESSION_ID =
      UUID.fromString("00000000-0000-0000-0000-000000000104");
  private static final String CWD = "/work/accepted-project";

  @Test
  void resolvesFrozenPreparedHostFactsAndPlacementIntoStablePromptSections() {
    TestRuntimeToolCatalogSource catalog = builtinCatalog();
    DatabaseAgentTurnContextResolver resolver =
        new DatabaseAgentTurnContextResolver(catalog, new AgentPromptComposer());

    TurnIdentity identity = identity(effectiveParameters(List.of("read")));
    AgentTurnContext context =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            mock(EntryPath.class),
            identity,
            HarnessJson.STRICT.readTree(identity.agent().effectiveParameters()));

    assertEquals(
        List.of("1-role", "2-collaboration", "4-skills", "6-host-rules"),
        List.copyOf(context.systemSections().keySet()));
    String prompt = context.systemInstruction();
    assertTrue(prompt.contains("<cwd>" + CWD + "</cwd>"), prompt);
    assertTrue(
        prompt.contains(
            "<environment>Work environment (" + ENVIRONMENT_UUID + ", linux/x86_64)</environment>"),
        prompt);
    assertTrue(prompt.contains("<location>/work/skills/review/SKILL.md</location>"), prompt);
    assertTrue(prompt.contains("Use concise diffs"), prompt);
    assertTrue(prompt.contains("/work/project/AGENTS.md"), prompt);
    assertTrue(prompt.indexOf("[4-skills]") < prompt.indexOf("[6-host-rules]"), prompt);
    assertEquals(1, catalog.openLeases());
    assertEquals(1, catalog.closedLeases());
  }

  @Test
  void exposesOnlyCurrentEnvironmentAndCloudSubagentsAndHidesTaskWhenNoneRemain() {
    var parameters = effectiveParameters(List.of("task"));
    var children = parameters.putArray("subagents");
    for (String name : List.of("local-a", "local-b", "cloud")) {
      var child = children.addObject();
      child.put("id", UUID.randomUUID().toString());
      child.put("name", name);
      child.put("description", name);
      if (name.equals("cloud")) {
        child.putNull("environmentId");
      } else {
        child.put(
            "environmentId",
            (name.equals("local-a") ? ENVIRONMENT_UUID : UUID.randomUUID()).toString());
      }
    }
    var resolver =
        new DatabaseAgentTurnContextResolver(builtinCatalog(), new AgentPromptComposer());
    var identity = identity(parameters);
    var context =
        resolver.resolve(THREAD_ID, ROOT_SESSION_ID, mock(EntryPath.class), identity, parameters);
    assertEquals(List.of("local-a", "cloud"), context.agentConfig().getSubagents());
    assertEquals(
        List.of("local-a", "cloud"),
        context.subagentBindings().stream().map(b -> b.name()).toList());
    assertTrue(context.systemInstruction().contains("<name>local-a</name>"));
    assertFalse(context.systemInstruction().contains("<name>local-b</name>"));
    assertEquals(
        List.of("task", "job_list", "job_cancel"),
        context.toolBindings().stream().map(b -> b.descriptor().name()).toList());
    var unavailable = children.get(1).deepCopy();
    children.removeAll();
    children.add(unavailable);
    context =
        resolver.resolve(
            THREAD_ID, ROOT_SESSION_ID, mock(EntryPath.class), identity(parameters), parameters);
    assertTrue(context.subagentBindings().isEmpty());
    assertTrue(context.agentConfig().getSubagents().isEmpty());
    assertTrue(context.toolBindings().isEmpty());
    assertFalse(context.systemInstruction().contains("<available_subagents>"));
  }

  @ParameterizedTest
  @MethodSource("automaticJobTools")
  void automaticallyExposesJobToolsOnlyForTaskOrShell(List<String> tools, boolean expected) {
    var parameters = effectiveParameters(tools);
    if (tools.contains("task")) {
      var child = parameters.putArray("subagents").addObject();
      child.put("id", UUID.randomUUID().toString());
      child.put("name", "worker");
      child.putNull("environmentId");
    }
    var context =
        new DatabaseAgentTurnContextResolver(builtinCatalog(), new AgentPromptComposer())
            .resolve(
                THREAD_ID,
                ROOT_SESSION_ID,
                mock(EntryPath.class),
                identity(parameters),
                parameters);
    var names =
        context.toolBindings().stream().map(binding -> binding.descriptor().name()).toList();
    assertEquals(expected, names.contains("job_list"));
    assertEquals(expected, names.contains("job_cancel"));
  }

  static Stream<Arguments> automaticJobTools() {
    return Stream.of(
        Arguments.of(List.of("task"), true),
        Arguments.of(List.of("shell"), true),
        Arguments.of(List.of("read"), false),
        Arguments.of(List.of(), false));
  }

  /** Unavailable, malformed, or conflicting frozen facts reject the turn before tool lookup. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFrozenFacts")
  void rejectsInvalidFrozenFacts(String expectedMessage, Consumer<ObjectNode> mutate) {
    RuntimeToolCatalogSource catalog = mock(RuntimeToolCatalogSource.class);
    DatabaseAgentTurnContextResolver resolver =
        new DatabaseAgentTurnContextResolver(catalog, new AgentPromptComposer());
    ObjectNode parameters = effectiveParameters(List.of("read"));
    mutate.accept(parameters);
    TurnIdentity identity = identity(parameters);

    AgentTurnContextException error =
        assertThrows(
            AgentTurnContextException.class,
            () ->
                resolver.resolve(
                    THREAD_ID,
                    ROOT_SESSION_ID,
                    mock(EntryPath.class),
                    identity,
                    HarnessJson.STRICT.readTree(identity.agent().effectiveParameters())));

    assertEquals(expectedMessage, error.getMessage());
    verifyNoInteractions(catalog);
  }

  private static Stream<Arguments> invalidFrozenFacts() {
    return Stream.of(
        invalid("frozen Agent metadata is unavailable", params -> params.remove("agent")),
        invalid(
            "frozen host context is unavailable for the selected Environment",
            params -> params.remove("builtinPromptHost")),
        invalid(
            "frozen Agent identity does not match turn identity",
            params -> ((ObjectNode) params.get("agent")).put("ownerId", AGENT_ID.toString())),
        invalid(
            "frozen Agent version does not match turn identity",
            params -> ((ObjectNode) params.get("agent")).put("version", 8)),
        invalid(
            "invalid frozen Agent field: id",
            params -> ((ObjectNode) params.get("agent")).put("id", "not-a-uuid")));
  }

  private static Arguments invalid(String message, Consumer<ObjectNode> mutate) {
    return Arguments.of(message, mutate);
  }

  @Test
  void rendersFrozenMcpAndPluginNamesOnlyWhenShellIsEnabled() {
    DatabaseAgentTurnContextResolver resolver =
        new DatabaseAgentTurnContextResolver(builtinCatalog(), new AgentPromptComposer());
    TurnIdentity identity = identity(effectiveParameters(List.of("shell")));
    AgentTurnContext context =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            mock(EntryPath.class),
            identity,
            HarnessJson.STRICT.readTree(identity.agent().effectiveParameters()));

    assertTrue(context.systemSections().get("3-kk-cli").contains("shared-mcp"));
    assertTrue(context.systemSections().get("3-kk-cli").contains("actor-plugin"));
    assertTrue(context.systemInstruction().contains("<thread_id>" + THREAD_ID + "</thread_id>"));
  }

  @Test
  void zeroConfiguredToolsDoesNotAcquireBuiltinCatalogLease() {
    RuntimeToolCatalogSource catalog = mock(RuntimeToolCatalogSource.class);
    DatabaseAgentTurnContextResolver resolver =
        new DatabaseAgentTurnContextResolver(catalog, new AgentPromptComposer());

    TurnIdentity identity = identity(effectiveParameters(List.of()));
    AgentTurnContext context =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            mock(EntryPath.class),
            identity,
            HarnessJson.STRICT.readTree(identity.agent().effectiveParameters()));

    assertEquals(
        List.of("1-role", "2-collaboration", "6-host-rules"),
        List.copyOf(context.systemSections().keySet()));
    assertTrue(context.systemInstruction().contains("<cwd>" + CWD + "</cwd>"));
    assertTrue(context.systemInstruction().contains("Use concise diffs"));
    assertFalse(context.systemSections().containsKey("4-skills"));
    verifyNoInteractions(catalog);
  }

  private static TurnIdentity identity(ObjectNode parameters) {
    return new TurnIdentity(
        UUID.randomUUID(),
        OWNER_ID,
        new TurnIdentity.AgentSnapshot(
            AGENT_ID,
            OWNER_ID,
            "7",
            "builtin",
            new BranchSettings("assistant", new ExecutionSelection("builtin", "{}")),
            parameters.toString()),
        new TurnIdentity.Placement(ENVIRONMENT_UUID, CWD),
        "{\"spaceId\":\"00000000-0000-0000-0000-000000000105\"}",
        UUID.randomUUID(),
        0);
  }

  /** Mirrors the serialized Frozen host payload written by BuiltinHostPreparation. */
  private static ObjectNode effectiveParameters(List<String> tools) {
    // Use the production Frozen record shape; the resolver has no live host-reader dependency.
    ObjectNode parameters = HarnessJson.STRICT.createObjectNode();
    ObjectNode agent = parameters.putObject("agent");
    agent.put("id", AGENT_ID.toString());
    agent.put("ownerId", OWNER_ID.toString());
    agent.put("name", "Frozen assistant");
    agent.putNull("description");
    agent.put("driver", "builtin");
    agent.putNull("defaultModelId");
    agent.put("systemPrompt", "You are a focused assistant.");
    agent.putNull("variant");
    agent.set("tools", HarnessJson.STRICT.valueToTree(tools));
    agent.set("skills", HarnessJson.STRICT.valueToTree(List.of("review")));
    agent.putNull("runtime");
    agent.putNull("model");
    agent.putNull("effort");
    agent.putNull("nativeAgent");
    agent.set("launchArgs", HarnessJson.STRICT.createArrayNode());
    agent.put("version", 7);
    parameters.set("subagents", HarnessJson.STRICT.createArrayNode());

    CurrentEnvironmentContext environment =
        CurrentEnvironmentContext.selected(
            ENVIRONMENT_ID,
            "Work environment",
            "Fixture environment",
            new DaemonHostInfo(
                DaemonOperatingSystem.LINUX,
                "UTC",
                "developer",
                "/srv/fixture-home",
                "/tmp",
                "x86_64"));
    HostAgentContext hostContext =
        new HostAgentContext(
            List.of(
                new HostAgentContext.Skill(
                    "review", "Review code carefully", "/work/skills/review/SKILL.md")),
            List.of(new HostAgentContext.Rule("/work/project/AGENTS.md", "Use concise diffs")),
            List.of());
    CollaborationContext collaboration =
        new CollaborationContext(
            UUID.fromString("00000000-0000-0000-0000-000000000105"),
            "Project space",
            ROOT_SESSION_ID,
            UUID.fromString("00000000-0000-0000-0000-000000000106"),
            environment,
            "x86_64",
            CWD,
            List.of("shared-mcp"),
            List.of("actor-plugin"));
    TurnPreparation.FrozenBuiltin frozen =
        new TurnPreparation.FrozenBuiltin(collaboration, hostContext);
    parameters.set("builtinPromptHost", HarnessJson.STRICT.valueToTree(frozen));
    return parameters;
  }

  private static TestRuntimeToolCatalogSource builtinCatalog() {
    Tool taskTool = mock(Tool.class);
    when(taskTool.descriptor())
        .thenReturn(
            new ToolDescriptor(
                "task",
                "Delegate work",
                "task",
                new InputSchema(null, Map.of(), Set.of(), false),
                ToolSideEffect.NON_IDEMPOTENT,
                Duration.ZERO));
    when(taskTool.requirements()).thenReturn(ToolRequirements.none());
    return TestRuntimeToolCatalogSource.of(
        HarnessCatalog.from(
            List.of(
                new BuiltinHarnessContributor(
                    BuiltinFileToolsTestSupport.fileTools(),
                    taskTool,
                    () -> {
                      throw new UnsupportedOperationException(
                          "job execution not used in this fixture");
                    }))));
  }
}
