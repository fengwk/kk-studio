package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Focused contract tests for frozen Local collaboration context at the preparation boundary. */
class TurnPreparationTest {

  private static final UUID ACTOR = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID SPACE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID SESSION = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
  private static final UUID THREAD = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
  private static final UUID ENVIRONMENT = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
  private static final UUID SKILL = UUID.fromString("99999999-9999-4999-8999-999999999999");

  @AfterEach
  void clearTransactionFlag() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void requireBoundEnvironmentAllowsMatchingLocalAndUnboundBuiltinAgents() {
    TurnPreparation.requireBoundEnvironment(
        localAgent(), new Placement(ENVIRONMENT, new UUID(0L, 998L), "/work"));

    AgentRuntime builtin =
        runtime(UUID.randomUUID(), BuiltinExecution.DRIVER, null, null, null, null, List.of());
    TurnPreparation.requireBoundEnvironment(builtin, null);
  }

  @Test
  void requireBoundEnvironmentRejectsMissingAndWrongLocalBinding() {
    AgentRuntime missingBinding =
        runtime(UUID.randomUUID(), LocalAgentDriver.ID, null, "node", null, null, List.of());
    DomainException missing =
        assertThrows(
            DomainException.class,
            () ->
                TurnPreparation.requireBoundEnvironment(
                    missingBinding, new Placement(ENVIRONMENT, new UUID(0L, 998L), "/work")));
    assertEquals("LOCAL_ENVIRONMENT_MISMATCH", missing.reason());

    AgentRuntime wrongBinding =
        runtime(
            UUID.randomUUID(),
            LocalAgentDriver.ID,
            UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"),
            "node",
            null,
            null,
            List.of());
    DomainException wrong =
        assertThrows(
            DomainException.class,
            () ->
                TurnPreparation.requireBoundEnvironment(
                    wrongBinding, new Placement(ENVIRONMENT, new UUID(0L, 998L), "/work")));
    assertEquals("LOCAL_ENVIRONMENT_MISMATCH", wrong.reason());
  }

  @Test
  void freezesLocalSkillsPromptAndReusesItForCompactionWithoutReadingSkillsAgain() {
    var environments = mock(EnvironmentRepository.class);
    var connections = mock(EnvironmentRegistry.class);
    Environment environment = new Environment();
    environment.setId(ENVIRONMENT);
    environment.setName("Work & <env>");
    environment.setNote("Fixture");
    environment.setVersion(7L);
    DaemonConfigDTO config = new DaemonConfigDTO();
    var describedServer = new DaemonMcpServerConfiguration();
    describedServer.setType("stdio");
    describedServer.setCommand("mcp");
    describedServer.setEnabled(true);
    describedServer.setDescription("Alpha <search>, repositories");
    var namesOnlyServer = new DaemonMcpServerConfiguration();
    namesOnlyServer.setType("stdio");
    namesOnlyServer.setCommand("mcp");
    namesOnlyServer.setEnabled(true);
    var disabledServer = new DaemonMcpServerConfiguration();
    disabledServer.setType("stdio");
    disabledServer.setCommand("mcp");
    disabledServer.setEnabled(false);
    disabledServer.setDescription("Do not render");
    config.setMcpServers(
        Map.of("zeta", namesOnlyServer, "alpha", describedServer, "disabled", disabledServer));
    environment.setConfigJson(DaemonConfigCodec.write(config));
    when(environments.getById(ENVIRONMENT)).thenReturn(environment);
    var host =
        new DaemonHostInfo(
            DaemonOperatingSystem.LINUX, "UTC", "developer", "/srv/fixture-home", "/tmp", "x86_64");
    EnvironmentId environmentId = EnvironmentId.of(ENVIRONMENT);
    when(connections.find(environmentId))
        .thenReturn(
            Optional.of(
                new EnvironmentConnection(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    LiveEnvironmentStatus.READY,
                    new DaemonReadyMetadata("1.0.0", host),
                    List.of(),
                    Instant.now(),
                    Instant.now().plusSeconds(60),
                    List.of())));

    var credentials = mock(PluginCredentialStore.class);
    var usableAccess = mock(PluginCredentialAccess.class);
    when(usableAccess.resolve())
        .thenReturn(
            new PluginCredentialSnapshot(
                UUID.randomUUID(),
                "usable.tool",
                PluginCredentialKind.STATIC_KEY,
                null,
                null,
                1,
                "{\"apiKey\":\"do-not-render\"}"));
    when(credentials.scope(eq(ACTOR), any(Plugin.class), any(PluginConfig.class)))
        .thenAnswer(
            invocation -> {
              Plugin plugin = invocation.getArgument(1);
              if (plugin.descriptor().pluginId().equals("usable.tool")) {
                return usableAccess;
              }
              return unavailableAccess();
            });

    var registry =
        new PluginRegistry(
            List.of(
                new TestPlugin("usable.tool", true, true),
                new TestPlugin("no-credential.tool", true, true),
                new TestPlugin("disabled.tool", false, false)));
    var configurations = mock(PluginConfigurationRepository.class);
    for (String id : List.of("usable.tool", "no-credential.tool", "disabled.tool")) {
      when(configurations.find(ACTOR, id))
          .thenReturn(Optional.of(new PluginConfigurationRow(id, 1, "{}")));
    }
    var plugins =
        spy(
            new PluginCatalogRuntime(
                registry,
                configurations,
                (owner, plugin, pluginConfig) -> context(),
                8,
                Duration.ofMinutes(5),
                Clock.systemUTC()));
    var hostQueries = mock(EnvironmentHostQueries.class);
    var stamp =
        new HostStamp(environmentId, UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"));
    when(hostQueries.ready(environmentId)).thenReturn(Optional.of(stamp));
    var local = new LocalTurnPreparation(hostQueries);
    var skills = mock(SkillRelay.class);
    when(hostQueries.runtime(stamp, "node"))
        .thenReturn(new RuntimeProbe.Available("22.1.0", true, true, true, true, "turn"));
    var skill = new HostAgentContext.Skill("review", "Review changes", "/skills/review/SKILL.md");
    when(hostQueries.agentContext(stamp, "/work/&<project>", List.of(SKILL), List.of(), true, true))
        .thenReturn(new HostAgentContext(List.of(skill), List.of()));
    var preparation =
        new TurnPreparation(
            spaces(),
            environments,
            connections,
            hostQueries,
            skills,
            local,
            plugins,
            registry,
            configurations,
            credentials);

    TurnPreparation.Selection selection;
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      selection =
          preparation.select(
              TurnPreparation.Purpose.MESSAGE,
              ACTOR,
              new TurnPreparation.Target(SESSION, THREAD),
              SPACE,
              new Placement(ENVIRONMENT, new UUID(0L, 998L), "/work/&<project>"),
              localAgent());
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    var unsupportedSelection =
        new TurnPreparation.Selection(
            TurnPreparation.Purpose.MESSAGE,
            selection.actorId(),
            selection.target(),
            selection.spaceId(),
            selection.placement(),
            localAgent("codebuddy"),
            selection.spaceTitle(),
            selection.environment());
    DomainException unsupported =
        assertThrows(DomainException.class, () -> preparation.prepare(unsupportedSelection));
    assertEquals("LOCAL_SKILLS_UNSUPPORTED", unsupported.reason());

    TurnPreparation.Prepared prepared = preparation.prepare(selection);
    // Local prompts do not use the Builtin CLI catalog.
    assertEquals(List.of(), prepared.collaboration().mcpServers());
    assertEquals(List.of(), prepared.collaboration().pluginNames());
    assertEquals(stamp, prepared.hostStamp());
    verify(skills).sync(stamp, List.of(SKILL), false);
    verify(hostQueries, times(1))
        .agentContext(stamp, "/work/&<project>", List.of(SKILL), List.of(), true, true);
    String frozen;
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      frozen = preparation.freeze(prepared, selection);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    String parameters = frozen;
    var localNode = HarnessJson.STRICT_DECIMAL.readTree(parameters).required("local");
    assertTrue(parameters.contains("22.1.0"));
    assertTrue(localNode.required("runtimeCapabilities").required("answer").asBoolean());
    assertTrue(localNode.required("runtimeCapabilities").required("approvals").asBoolean());
    String reminder = localNode.required("platformPrompt").asString();
    assertTrue(reminder.contains("<job_result>"), reminder);
    assertEquals(
        PromptRenderer.read("fun/fengwk/kkstudio/platform/harness/task/local-reminder.snapshot.md")
            .formatted(SESSION, THREAD, ENVIRONMENT)
            .stripTrailing(),
        reminder);
    String appendPrompt = SkillsPrompt.local(List.of(skill));
    assertEquals(appendPrompt, localNode.required("skillsPrompt").asString());

    var compactionSelection =
        new TurnPreparation.Selection(
            TurnPreparation.Purpose.COMPACTION,
            selection.actorId(),
            selection.target(),
            selection.spaceId(),
            selection.placement(),
            selection.agent(),
            selection.spaceTitle(),
            selection.environment());
    TurnPreparation.Prepared compactionPrepared = preparation.prepare(compactionSelection);
    assertEquals(appendPrompt, compactionPrepared.localSkillsPrompt());
    verify(hostQueries, times(2))
        .agentContext(stamp, "/work/&<project>", List.of(SKILL), List.of(), true, true);

    var nulSkill =
        new HostAgentContext.Skill("review", "Review\u0000changes", "/skills/review/SKILL.md");
    when(hostQueries.agentContext(stamp, "/work/&<project>", List.of(SKILL), List.of(), true, true))
        .thenReturn(new HostAgentContext(List.of(nulSkill), List.of()));
    TurnPreparation.Prepared replaced = preparation.prepare(selection);
    String replacedFrozen;
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      replacedFrozen = preparation.freeze(replaced, selection);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    var replacedLocal = HarnessJson.STRICT_DECIMAL.readTree(replacedFrozen).required("local");
    assertEquals(
        SkillsPrompt.local(
            List.of(
                new HostAgentContext.Skill(
                    "review", "Review\uFFFDchanges", "/skills/review/SKILL.md"))),
        replacedLocal.required("skillsPrompt").asString());
    verifyNoInteractions(plugins, configurations, credentials);
    plugins.close();
  }

  private static PluginCredentialAccess unavailableAccess() {
    return new PluginCredentialAccess() {
      @Override
      public PluginCredentialSnapshot resolve() {
        throw new PluginCredentialUnavailableException(
            PluginCredentialUnavailableReason.NOT_CONNECTED, "test credential is unavailable");
      }

      @Override
      public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
        return false;
      }
    };
  }

  private static PluginContext context() {
    return new PluginContext(unavailableAccess(), mock(PluginResourceGateway.class));
  }

  private static SpaceRelations spaces() {
    var spaces = mock(SpaceRelations.class);
    when(spaces.title(SPACE)).thenReturn(Optional.of("Shared & <space>"));
    return spaces;
  }

  private static AgentRuntime localAgent() {
    return localAgent("node");
  }

  private static AgentRuntime localAgent(String runtime) {
    return runtime(
        UUID.randomUUID(),
        LocalAgentDriver.ID,
        ENVIRONMENT,
        runtime,
        "fixture-model",
        null,
        List.of(SKILL));
  }

  private static AgentRuntime runtime(
      UUID agentId,
      String driver,
      UUID environmentId,
      String runtime,
      String model,
      String effort,
      List<UUID> skillIds) {
    Agent agent =
        Agent.builder()
            .id(agentId)
            .ownerUserId(ACTOR)
            .name("assistant")
            .config(
                driver.equals(LocalAgentDriver.ID)
                    ? new AgentConfig.Local(environmentId, runtime, model, effort, null, List.of())
                    : new AgentConfig.Builtin(null, null, null, List.of()))
            .skillIds(skillIds)
            .useProjectSkills(true)
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, List.of(), null);
  }

  private static final class TestPlugin implements Plugin {
    private static final InputSchema EMPTY_INPUT = new InputSchema("{}", Map.of(), Set.of(), false);
    private final String id;
    private final boolean hasTool;
    private final boolean requiresCredential;
    private final PluginConfigSchema schema;
    private final PluginTool tool;

    private TestPlugin(String id, boolean hasTool, boolean requiresCredential) {
      this.id = id;
      this.hasTool = hasTool;
      this.requiresCredential = requiresCredential;
      this.schema =
          new PluginConfigSchema(
              EMPTY_INPUT, "{}", requiresCredential ? Map.of("apiKey", "API key") : Map.of());
      this.tool = tool(id + ".run");
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(id, id, "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return schema;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return requiresCredential
          ? new PluginAuthSpec.StaticKey("apiKey", Set.of())
          : new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return new PluginInstance() {
        @Override
        public List<PluginTool> tools() {
          return hasTool ? List.of(tool) : List.of();
        }

        @Override
        public void close() {}
      };
    }
  }

  private static PluginTool tool(String name) {
    return new PluginTool() {
      private final Definition definition =
          new Definition(name, name, new InputSchema("{}", Map.of(), Set.of(), false));

      @Override
      public Definition definition() {
        return definition;
      }

      @Override
      public Result execute(Request request) {
        return new Result(List.of(), false);
      }
    };
  }
}
