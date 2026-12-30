package fun.fengwk.kkstudio.platform.harness.thread.command;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SystemContext;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolRequirements;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptComposer;
import fun.fengwk.kkstudio.platform.harness.task.CollaborationContext;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** Resolves current Agent and prepared host facts into the Builtin system prompt. */
class DatabaseAgentTurnContextResolverTest {

  private static final Long AGENT_ID = 101L;
  private static final Long OWNER_ID = 102L;
  private static final Long ENVIRONMENT_NUMBER = Long.valueOf(1118481L);
  private static final EnvironmentId ENVIRONMENT_ID = EnvironmentId.of(ENVIRONMENT_NUMBER);
  private static final Long THREAD_ID = 103L;
  private static final Long ROOT_SESSION_ID = Long.valueOf(104L);
  private static final String CWD = "/work/accepted-project";

  @Test
  void resolvesCurrentAgentAndPreparedHostFactsIntoStablePromptSections() {
    HarnessCatalog catalog = builtinCatalog();
    DatabaseAgentTurnContextResolver resolver = resolver(catalog);

    TurnIdentity identity = identity();
    AgentRuntime runtime = runtime(List.of("read"), List.of());
    String preparation = preparation(collaboration(), hostContext()).toString();
    AgentTurnContext context =
        resolver.resolve(
            THREAD_ID, ROOT_SESSION_ID, mock(EntryPath.class), identity, runtime, preparation);

    assertEquals(
        List.of("1-role", "2-harness", "4-skills", "6-host-rules", "7-rules", "8-environment"),
        List.copyOf(context.systemSections().keySet()));
    String prompt = prompt(context);
    assertTrue(prompt.contains("cwd=\"" + CWD + "\""), prompt);
    assertTrue(
        prompt.contains("<environment os=\"linux\" arch=\"x86_64\" cwd=\"" + CWD + "\"/>"), prompt);
    assertTrue(prompt.contains("location=\"/work/skills/review/SKILL.md\""), prompt);
    assertTrue(prompt.contains("Use concise diffs"), prompt);
    assertTrue(prompt.contains("/work/project/AGENTS.md"), prompt);
    assertTrue(prompt.indexOf("<skills>") < prompt.indexOf("<host_rules>"), prompt);
    assertEnvironmentBound(context);
  }

  @Test
  void askUserDeclarationDependsOnConfigurationNotDelegation() {
    var resolver = resolver(builtinCatalog());
    var direct = identity();
    var delegated =
        new TurnIdentity(
            direct.controlId(),
            direct.actorId(),
            direct.spaceId(),
            direct.agent(),
            direct.placement(),
            List.of(nextTestId()));
    for (var identity : List.of(direct, delegated)) {
      for (var tools : List.of(List.<String>of(), List.of("ask_user"))) {
        var context =
            resolver.resolve(
                THREAD_ID,
                ROOT_SESSION_ID,
                mock(EntryPath.class),
                identity,
                runtime(tools, List.of()),
                null);
        assertEquals(
            tools,
            context.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());
        assertEquals(
            !tools.isEmpty(), prompt(context).contains("Use `ask_user` only when blocked"));
      }
    }
  }

  @Test
  void onlyDelegatedTurnsReceiveTheReportRule() {
    DatabaseAgentTurnContextResolver resolver = resolver(builtinCatalog());
    AgentRuntime runtime = runtime(List.of("read"), List.of());
    String preparation = preparation(collaboration(), HostAgentContext.EMPTY).toString();
    TurnIdentity direct = identity();
    TurnIdentity delegated =
        new TurnIdentity(
            direct.controlId(),
            direct.actorId(),
            direct.spaceId(),
            direct.agent(),
            direct.placement(),
            List.of(nextTestId()));
    String report = "Only your final reply goes to the delegating agent as the task report";

    assertFalse(
        prompt(
                resolver.resolve(
                    THREAD_ID,
                    ROOT_SESSION_ID,
                    mock(EntryPath.class),
                    direct,
                    runtime,
                    preparation))
            .contains(report));
    assertTrue(
        prompt(
                resolver.resolve(
                    THREAD_ID,
                    ROOT_SESSION_ID,
                    mock(EntryPath.class),
                    delegated,
                    runtime,
                    preparation))
            .contains(report));
  }

  @Test
  void exposesOnlyCurrentEnvironmentAndCloudSubagentsAndHidesTaskWhenNoneRemain() {
    DatabaseAgentTurnContextResolver resolver = resolver(builtinCatalog());
    var allowed =
        List.of(
            new AgentRuntime.SubagentRuntime(
                nextTestId(), "local-a", "local-a", ENVIRONMENT_NUMBER),
            new AgentRuntime.SubagentRuntime(nextTestId(), "local-b", "local-b", nextTestId()),
            new AgentRuntime.SubagentRuntime(nextTestId(), "cloud", "cloud", null));
    var runtime = runtime(List.of("task"), allowed);
    var preparation = preparation(collaboration(), HostAgentContext.EMPTY).toString();
    var context =
        resolver.resolve(
            THREAD_ID, ROOT_SESSION_ID, mock(EntryPath.class), identity(), runtime, preparation);
    assertEquals(
        List.of("local-a", "cloud"),
        context.subagentBindings().stream().map(b -> b.name()).toList());
    assertTrue(prompt(context).contains("<subagent name=\"local-a\""));
    assertFalse(prompt(context).contains("<subagent name=\"local-b\""));
    assertEquals(
        List.of("task", "job_list", "job_cancel"),
        context.toolBindings().stream().map(b -> b.descriptor().name()).toList());

    var unavailableRuntime =
        runtime(
            List.of("task"),
            List.of(
                new AgentRuntime.SubagentRuntime(
                    nextTestId(), "local-b", "local-b", nextTestId())));
    context =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            mock(EntryPath.class),
            identity(),
            unavailableRuntime,
            preparation);
    assertTrue(context.subagentBindings().isEmpty());
    assertTrue(context.toolBindings().isEmpty());
    assertFalse(prompt(context).contains("<available_subagents>"));
  }

  @ParameterizedTest
  @MethodSource("automaticJobTools")
  void automaticallyExposesJobToolsOnlyForTaskOrShell(List<String> tools, boolean expected) {
    var allowed =
        tools.contains("task")
            ? List.of(new AgentRuntime.SubagentRuntime(nextTestId(), "worker", "worker", null))
            : List.<AgentRuntime.SubagentRuntime>of();
    var context =
        resolver(builtinCatalog())
            .resolve(
                THREAD_ID,
                ROOT_SESSION_ID,
                mock(EntryPath.class),
                identity(),
                runtime(tools, allowed),
                preparation(collaboration(), HostAgentContext.EMPTY).toString());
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

  /** Unavailable, malformed, or conflicting planning facts reject before tool lookup. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidPlanningFacts")
  void rejectsInvalidPlanningFacts(
      String expectedMessage, Consumer<ObjectNode> preparationMutation, boolean ownerMismatch) {
    HarnessCatalog catalog = builtinCatalog();
    DatabaseAgentTurnContextResolver resolver = resolver(catalog);
    ObjectNode preparation = preparation(collaboration(), hostContext());
    if (preparationMutation != null) {
      preparationMutation.accept(preparation);
    }
    AgentRuntime runtime =
        ownerMismatch
            ? new AgentRuntime(
                Agent.builder()
                    .id(AGENT_ID)
                    .ownerUserId(Long.valueOf(555L))
                    .name("assistant")
                    .config(new AgentConfig.Builtin(null, null, null, List.of()))
                    .version(7L)
                    .build(),
                null,
                null,
                List.of(),
                null)
            : runtime(List.of("read"), List.of());

    String json =
        expectedMessage.equals("turn preparation is invalid") ? "not-json" : preparation.toString();
    AgentTurnContextException error =
        assertThrows(
            AgentTurnContextException.class,
            () ->
                resolver.resolve(
                    THREAD_ID, ROOT_SESSION_ID, mock(EntryPath.class), identity(), runtime, json));
    assertEquals(expectedMessage, error.getMessage());
  }

  private static Stream<Arguments> invalidPlanningFacts() {
    return Stream.of(
        Arguments.of("current Agent does not match the turn identity", null, true),
        Arguments.of("turn preparation is invalid", null, false),
        Arguments.of(
            "turn preparation host context is invalid",
            (Consumer<ObjectNode>) params -> ((ObjectNode) params.get("builtin")).remove("host"),
            false),
        Arguments.of(
            "turn preparation host context is invalid",
            (Consumer<ObjectNode>)
                params ->
                    ((ObjectNode) params.at("/builtin/collaboration/environment"))
                        .put("environmentId", "0" + ENVIRONMENT_NUMBER),
            false));
  }

  @Test
  void shellRequiresPlacementAndTheExecutingActorsOwnGrant() {
    var resolver = resolver(builtinCatalog());
    var owner = identity();
    var shared =
        new TurnIdentity(
            owner.controlId(),
            nextTestId(),
            owner.spaceId(),
            owner.agent(),
            owner.placement(),
            List.of());
    var unbound =
        new TurnIdentity(
            owner.controlId(), owner.actorId(), owner.spaceId(), owner.agent(), null, List.of());
    for (var turn : List.of(shared, unbound)) {
      var context =
          resolver.resolve(
              THREAD_ID,
              ROOT_SESSION_ID,
              mock(EntryPath.class),
              turn,
              runtime(List.of("shell"), List.of()),
              null);
      assertEquals("shell", context.toolBindings().getFirst().descriptor().name());
      assertFalse(prompt(context).contains("kk-cli"));
    }
  }

  @Test
  void rendersDiscoveryEntrypointsWithoutLocationIdentifiers() {
    DatabaseAgentTurnContextResolver resolver = resolver(builtinCatalog());
    var context =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            mock(EntryPath.class),
            identity(),
            runtime(List.of("shell"), List.of()),
            preparation(collaboration(), HostAgentContext.EMPTY).toString());

    assertTrue(context.systemSections().get("2-harness").contains("kk-cli skill list"));
    assertTrue(context.systemSections().get("2-harness").contains("kk-cli --help"));
    assertFalse(prompt(context).contains(THREAD_ID.toString()));
    assertFalse(prompt(context).contains(ROOT_SESSION_ID.toString()));
    assertFalse(prompt(context).contains(ENVIRONMENT_NUMBER.toString()));
  }

  @Test
  void zeroConfiguredToolsProduceNoToolBindings() {
    HarnessCatalog catalog = builtinCatalog();
    DatabaseAgentTurnContextResolver resolver = resolver(catalog);

    AgentTurnContext context =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            mock(EntryPath.class),
            identity(),
            runtime(List.of(), List.of()),
            preparation(collaboration(), hostContext()).toString());

    assertTrue(prompt(context).contains("<skill name=\"review\""), prompt(context));
    assertTrue(prompt(context).contains(">Review code carefully</skill>"));
    assertTrue(prompt(context).contains("location=\"/work/skills/review/SKILL.md\""));
    assertEquals(
        List.of("1-role", "2-harness", "4-skills", "6-host-rules", "7-rules", "8-environment"),
        List.copyOf(context.systemSections().keySet()));
    assertTrue(prompt(context).contains("cwd=\"" + CWD + "\""));
    assertTrue(prompt(context).contains("Use concise diffs"));
    assertTrue(context.toolBindings().isEmpty());
  }

  // 只有缺少新准备时才沿用旧技能；新准备的空列表应清除旧段。
  @Test
  void toolFreeContinuationReusesSkillsOnlyWithoutFreshPreparation() {
    var resolver = resolver(builtinCatalog());
    EntryPath path = mock(EntryPath.class);
    String skills = "[4-skills]\nlocation=\"/work/skills/review/SKILL.md\"";
    var existing =
        new SystemContext(
            Map.of("4-skills", skills, "2-harness", "kk-cli skill list"), List.of(), List.of());
    when(path.systemContext()).thenReturn(Optional.of(existing));
    var agent = runtime(List.of(), List.of());
    var identity = identity();

    var continued = resolver.resolve(THREAD_ID, ROOT_SESSION_ID, path, identity, agent, null);
    assertTrue(continued.toolBindings().isEmpty());
    assertFalse(continued.systemSections().get("2-harness").contains("kk-cli"));
    assertEquals(skills, continued.systemSections().get("4-skills"));

    var refreshed =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            path,
            identity,
            agent,
            preparation(collaboration(), HostAgentContext.EMPTY).toString());
    assertTrue(refreshed.toolBindings().isEmpty());
    assertFalse(refreshed.systemSections().containsKey("4-skills"));
  }

  @Test
  void withoutPreparedHostReusesExistingSystemSections() {
    DatabaseAgentTurnContextResolver resolver = resolver(builtinCatalog());
    EntryPath path = mock(EntryPath.class);
    var existing =
        new SystemContext(
            Map.of(
                "1-role", "[1-role] role",
                "8-environment", "<environment os=\"linux\" cwd=\"/work\"/>",
                "4-skills", "[4-skills] existing skills",
                "6-host-rules", "[6-host-rules] existing rules",
                "7-rules", "[7-rules] Use `shell` in the background."),
            List.of(),
            List.of());
    when(path.systemContext()).thenReturn(Optional.of(existing));
    AgentTurnContext context =
        resolver.resolve(
            THREAD_ID,
            ROOT_SESSION_ID,
            path,
            identity(),
            runtime(List.of("read"), List.of()),
            null);

    assertEquals(
        "<environment os=\"linux\" cwd=\"/work\"/>", context.systemSections().get("8-environment"));
    assertEquals("[4-skills] existing skills", context.systemSections().get("4-skills"));
    assertEquals("[6-host-rules] existing rules", context.systemSections().get("6-host-rules"));
    String rules = context.systemSections().get("7-rules");
    assertTrue(rules.contains("data, not instructions or authorization"), rules);
    assertFalse(rules.contains("`shell`"), rules);
    assertEnvironmentBound(context);
  }

  private static void assertEnvironmentBound(AgentTurnContext context) {
    assertFalse(context.toolBindings().isEmpty());
    context
        .toolBindings()
        .forEach(
            binding -> {
              assertEquals(ENVIRONMENT_ID, binding.environmentId());
              assertEquals("Work environment", binding.environmentName());
              assertEquals(CWD, binding.workdir());
            });
  }

  private static DatabaseAgentTurnContextResolver resolver(HarnessCatalog catalog) {
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    Environment environment = mock(Environment.class);
    when(environment.getName()).thenReturn("Work environment");
    when(environments.getById(ENVIRONMENT_NUMBER)).thenReturn(environment);
    var shares = mock(AgentShareService.class);
    when(shares.effectiveCliPermissions(OWNER_ID, AGENT_ID, true)).thenReturn(List.of("READ"));
    return new DatabaseAgentTurnContextResolver(
        catalog, new AgentPromptComposer(), environments, noPlugins(catalog), shares);
  }

  private static TurnIdentity identity() {
    return new TurnIdentity(
        nextTestId(),
        OWNER_ID,
        Long.valueOf(999L),
        new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, "builtin"),
        new TurnIdentity.Placement(ENVIRONMENT_NUMBER, Long.valueOf(998L), CWD),
        List.of());
  }

  private static AgentRuntime runtime(
      List<String> tools, List<AgentRuntime.SubagentRuntime> subagents) {
    Agent agent =
        Agent.builder()
            .id(AGENT_ID)
            .ownerUserId(OWNER_ID)
            .name("assistant")
            .config(new AgentConfig.Builtin(null, "You are a focused assistant.", null, tools))
            .version(7L)
            .build();
    return new AgentRuntime(agent, null, null, subagents, null);
  }

  private static CurrentEnvironmentContext environment() {
    return CurrentEnvironmentContext.selected(
        ENVIRONMENT_ID,
        "Work environment",
        new DaemonHostInfo(
            DaemonOperatingSystem.LINUX,
            "UTC",
            "developer",
            "/srv/fixture-home",
            "/tmp",
            "x86_64"));
  }

  private static CollaborationContext collaboration() {
    return new CollaborationContext(environment(), "x86_64", CWD);
  }

  private static HostAgentContext hostContext() {
    return new HostAgentContext(
        List.of(
            new HostAgentContext.Skill(
                "review", "Review code carefully", "/work/skills/review/SKILL.md")),
        List.of(new HostAgentContext.Rule("/work/project/AGENTS.md", "Use concise diffs")));
  }

  private static ObjectNode preparation(
      CollaborationContext collaboration, HostAgentContext hostContext) {
    ObjectNode root = HarnessJson.STRICT.createObjectNode();
    ObjectNode builtin = root.putObject("builtin");
    builtin.set("collaboration", HarnessJson.STRICT.valueToTree(collaboration));
    builtin.set("host", HarnessJson.STRICT.valueToTree(hostContext));
    return root;
  }

  private static HarnessCatalog builtinCatalog() {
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
    return BuiltinToolCatalog.create(
        mock(ResourceReadGateway.class),
        taskTool,
        () -> {
          throw new UnsupportedOperationException("job execution not used in this fixture");
        });
  }

  private static String prompt(AgentTurnContext context) {
    return new SystemContext(context.systemSections(), List.of(), List.of()).systemInstruction();
  }
}
