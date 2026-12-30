package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static fun.fengwk.kkstudio.platform.harness.tool.gateway.ToolGatewayTestSupport.ROOT_SESSION_ID;
import static fun.fengwk.kkstudio.platform.harness.tool.gateway.ToolGatewayTestSupport.THREAD_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.codec.ToolBindingJsonCodec;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolOutcome;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfigValidator;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolCatalogEntryDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.ToolCatalogQueryService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptComposer;
import fun.fengwk.kkstudio.platform.harness.task.CatalogToolExecutionAuthorization;
import fun.fengwk.kkstudio.platform.harness.thread.command.AgentTurnContextException;
import fun.fengwk.kkstudio.platform.harness.thread.command.DatabaseAgentTurnContextResolver;
import fun.fengwk.kkstudio.platform.harness.tool.permission.BashSurfaceAnalyzer;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionEvaluator;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginCapability;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginMcpServer;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Exercises the actual directory, planner and gateway over actor-scoped plugin leases. */
class DirectPluginToolGatewayTest {

  private static final Long ACTOR = 201L;
  private static final Long OWNER = 202L;
  private static final Long AGENT = 203L;
  private static final String ALPHA = "alpha";
  private static final String BETA = "beta";
  private static final String TOOL = "lookup";
  private static final String ARGS = "{\"query\":\"example\"}";
  private static final Instant NOW = Instant.parse("2025-01-01T00:00:00Z");
  private static final UUID GENERATION = new UUID(0, 1);
  private static final PluginConfigSchema CONFIG =
      new PluginConfigSchema(
          new InputSchema(null, Map.of("enabled", new BooleanSchema(null)), Set.of(), false),
          "{\"enabled\":false}",
          Map.of("apiKey", "Fixture key"));

  @Test
  void catalogAndPlanningUseActorsDirectDefinitionsWithoutAddingUnselectedTools() {
    var direct = new Probe(TOOL);
    var nested = new Probe("mcp_only");
    var reserved = new Probe("read");
    var unused = new Probe("unused");
    try (var fixture =
        new Fixture(
            plugin(ALPHA, () -> List.of(direct, reserved, unused)),
            plugin(BETA, () -> List.of(mcp(nested))))) {
      fixture.enable(ACTOR, ALPHA, 2);
      fixture.enable(ACTOR, BETA, 2);
      fixture.credentials.add(new Key(OWNER, ALPHA)); // Credentials alone do not enable a plugin.

      assertEquals(
          List.of(
              "ask_user",
              "edit",
              "shell",
              "find",
              "grep",
              "read",
              "task",
              "write",
              "fixed-tool",
              "lookup",
              "unused"),
          fixture.names(ACTOR));
      assertFalse(fixture.names(OWNER).contains(TOOL));
      assertEquals(
          fixture.readDescription(),
          fixture.query.listTools(ACTOR).stream()
              .filter(entry -> entry.getName().equals("read"))
              .findFirst()
              .orElseThrow()
              .getDescription());

      var agent = fixture.validated(ACTOR, List.of(TOOL));
      assertEquals(List.of(TOOL), agent.tools());
      assertThrows(DomainException.class, () -> fixture.validated(OWNER, List.of(TOOL)));
      assertThrows(DomainException.class, () -> fixture.validated(ACTOR, List.of("mcp_only")));
      assertThrows(DomainException.class, () -> fixture.validated(ACTOR, List.of("user:beta")));
      var local = new AgentCreateDTO();
      local.setDriver("local");
      local.setTools(List.of(TOOL));
      assertThrows(DomainException.class, () -> fixture.validator.from(ACTOR, local));

      var binding = fixture.freeze(ACTOR, TOOL);
      assertEquals(direct.definition().inputSchema(), binding.descriptor().inputSchema());
      assertNull(binding.environmentId());
      assertThrows(AgentTurnContextException.class, () -> fixture.freeze(OWNER, TOOL));
      assertThrows(AgentTurnContextException.class, () -> fixture.freeze(ACTOR, "mcp_only"));
      assertNull(fixture.freeze(ACTOR, "read").externalSource());
      assertTrue(direct.calls.isEmpty());
    }
  }

  @Test
  void usesExistingApprovalAndExecutionContextWithoutCallingSameNamedMcpTool() {
    var direct = new Probe(TOOL);
    var nested = new Probe(TOOL);
    try (var fixture =
        new Fixture(
            plugin(ALPHA, () -> List.of(direct)), plugin(BETA, () -> List.of(mcp(nested))))) {
      fixture.enable(ACTOR, ALPHA, 2);
      fixture.enable(ACTOR, BETA, 2);
      var call = fixture.call(fixture.freeze(ACTOR, TOOL), ACTOR, "builtin");
      var ask =
          assertInstanceOf(
              ToolGateway.Ask.class,
              fixture.gateway(PermissionAction.ASK).preflight(call.request(), call.scope()));
      assertEquals("Permission rules require approval", ask.reason());
      assertEquals(
          "PERMISSION_DENIED",
          assertInstanceOf(
                  ToolGateway.Deny.class,
                  fixture.gateway(PermissionAction.DENY).preflight(call.request(), call.scope()))
              .error()
              .kind());
      assertTrue(direct.calls.isEmpty());
      assertInstanceOf(
          ToolGateway.Rejected.class,
          fixture
              .gateway(PermissionAction.ALLOW)
              .admit(fixture.call(call.request().binding(), ACTOR, "local")));

      var success =
          assertInstanceOf(
              ToolGateway.Succeeded.class, execute(fixture.gateway(PermissionAction.ASK), call));
      assertEquals(
          List.of(new TextResultContent("lookup result")), success.success().result().contents());
      assertEquals(List.of(new PluginTool.Request("601", ARGS, ROOT_SESSION_ID)), direct.calls);
      assertTrue(nested.calls.isEmpty());
      verifyNoInteractions(fixture.transport, fixture.storage);
    }
  }

  @Test
  void refusesAmbiguousNamesAndNeverFallsBackToAnotherPlugin() {
    var direct = new Probe(TOOL);
    var other = new Probe(TOOL);
    try (var fixture =
        new Fixture(plugin(ALPHA, () -> List.of(direct)), plugin(BETA, () -> List.of(other)))) {
      fixture.enable(ACTOR, ALPHA, 2);
      var call = fixture.call(fixture.freeze(ACTOR, TOOL), ACTOR, "builtin");
      fixture.enable(ACTOR, BETA, 2);
      assertFalse(fixture.names(ACTOR).contains(TOOL));
      assertTrue(
          assertThrows(DomainException.class, () -> fixture.validated(ACTOR, List.of(TOOL)))
              .getMessage()
              .contains("ambiguous"));
      assertFalse(fixture.names(ACTOR).isEmpty());
      assertFailed(
          "TOOL_DEFINITION_MISMATCH", execute(fixture.gateway(PermissionAction.ALLOW), call));

      fixture.configure(ACTOR, ALPHA, 3, false);
      assertTrue(fixture.names(ACTOR).contains(TOOL));
      assertFailed(
          "TOOL_DEFINITION_MISMATCH", execute(fixture.gateway(PermissionAction.ALLOW), call));
      assertTrue(other.calls.isEmpty());
      assertTrue(direct.calls.isEmpty());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"revision", "schema", "fileParameters"})
  void refusesActualChangesAfterApprovalAndLocalAdmission(String change) {
    var original = new Probe(TOOL);
    List<PluginCapability> configured = new ArrayList<>(List.of(original));
    try (var fixture = new Fixture(plugin(ALPHA, () -> List.copyOf(configured)))) {
      fixture.enable(ACTOR, ALPHA, 2);
      var request = fixture.call(fixture.freeze(ACTOR, TOOL), ACTOR, "builtin");
      var gateway = fixture.gateway(PermissionAction.ALLOW);
      try (var run = assertInstanceOf(ToolGateway.Admitted.class, gateway.admit(request)).run()) {
        switch (change) {
          case "revision" -> fixture.configure(ACTOR, ALPHA, 3, true);
          case "schema" -> configured.set(
              0, new Probe(new PluginTool.Definition(TOOL, TOOL, schema(2), Set.of("query"))));
          case "fileParameters" -> configured.set(
              0, new Probe(new PluginTool.Definition(TOOL, TOOL, schema(1), Set.of())));
          default -> throw new AssertionError(change);
        }
        fixture.runtime
            .clear(); // Rebuilds from the current definition like a different worker node.
        assertFailed("TOOL_DEFINITION_MISMATCH", run.execute(ignored -> {}));
      }
      assertTrue(original.calls.isEmpty());
      assertTrue(((Probe) configured.getFirst()).calls.isEmpty());
    }
  }

  @Test
  void rechecksCredentialAndAgentAuthorizationAndDoesNotExposeADifferentActorsBinding() {
    var direct = new Probe(TOOL);
    try (var fixture = new Fixture(plugin(ALPHA, () -> List.of(direct)))) {
      fixture.enable(ACTOR, ALPHA, 2);
      fixture.enable(OWNER, ALPHA, 2);
      var binding = fixture.freeze(ACTOR, TOOL);
      var call = fixture.call(binding, ACTOR, "builtin");
      var gateway = fixture.gateway(PermissionAction.ALLOW);
      assertFailed(
          "TOOL_DEFINITION_MISMATCH", execute(gateway, fixture.call(binding, OWNER, "builtin")));

      try (var run = assertInstanceOf(ToolGateway.Admitted.class, gateway.admit(call)).run()) {
        fixture.credentials.remove(new Key(ACTOR, ALPHA));
        assertFailed("TOOL_NOT_FOUND", run.execute(ignored -> {}));
      }
      assertInstanceOf(ToolGateway.Deny.class, gateway.preflight(call.request(), call.scope()));
      fixture.credentials.add(new Key(ACTOR, ALPHA));
      try (var run = assertInstanceOf(ToolGateway.Admitted.class, gateway.admit(call)).run()) {
        when(fixture.agents.readCurrentAgent(AGENT, OWNER)).thenReturn(agent(List.of()));
        assertFailed("TOOL_NOT_ALLOWED", run.execute(ignored -> {}));
      }
      assertTrue(direct.calls.isEmpty());
      var builtin = ToolGatewayTestSupport.hostRequest("fixed", fixture.fixed.descriptor());
      var result = execute(gateway, ToolGatewayTestSupport.execution(builtin));
      assertInstanceOf(ToolGateway.Succeeded.class, result);
      assertEquals(1, fixture.fixed.requests.size());
    }
  }

  @Test
  void discardsResultsOnInFlightRevocationAndRejectsUnstagedOutputUploads() {
    var direct = new Probe(TOOL);
    try (var fixture = new Fixture(plugin(ALPHA, () -> List.of(direct)))) {
      fixture.enable(ACTOR, ALPHA, 2);
      var call = fixture.call(fixture.freeze(ACTOR, TOOL), ACTOR, "builtin");
      var gateway = fixture.gateway(PermissionAction.ALLOW);
      direct.beforeResult = () -> fixture.credentials.remove(new Key(ACTOR, ALPHA));
      assertFailed("INVALID_RESULT", execute(gateway, call));
      assertEquals(1, direct.calls.size());
      fixture.credentials.add(new Key(ACTOR, ALPHA));
      direct.beforeResult = () -> {};
      direct.result =
          new PluginTool.Result(
              List.of(
                  new ResourceResultContent(
                      new ResourceRef(
                          ResourceRef.blobUploadUri(702L),
                          "image/png",
                          "foreign.png",
                          1L,
                          "0".repeat(64)))),
              false);
      assertFailed("INVALID_RESULT", execute(gateway, call));
      assertEquals(2, direct.calls.size());
      verifyNoInteractions(fixture.storage);
    }
  }

  private static ToolGateway.Completion execute(
      ToolExecutionGateway gateway, ToolGateway.Execution call) {
    try (var run = assertInstanceOf(ToolGateway.Admitted.class, gateway.admit(call)).run()) {
      return run.execute(ignored -> {});
    }
  }

  private static void assertFailed(String kind, ToolGateway.Completion completion) {
    var failure = assertInstanceOf(ToolGateway.Failed.class, completion);
    assertEquals(kind, failure.error().kind());
    assertFalse(failure.retryable());
  }

  private static InputSchema schema(int maxItems) {
    return new InputSchema(
        null,
        Map.of(
            "query",
            new StringSchema(null),
            "examples",
            new ArraySchema(null, new StringSchema("example"), maxItems)),
        Set.of("query"),
        false);
  }

  private static TurnIdentity identity(Long actor, String driver) {
    return new TurnIdentity(
        204L, actor, 205L, new TurnIdentity.AgentRef(AGENT, OWNER, driver), null, List.of());
  }

  private static AgentRuntime agent(List<String> tools) {
    var agent =
        Agent.builder()
            .id(AGENT)
            .ownerUserId(OWNER)
            .name("Team agent")
            .config(new AgentConfig.Builtin(206L, null, null, tools))
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, List.of(), null);
  }

  private static Plugin plugin(String id, Supplier<List<PluginCapability>> enabled) {
    return new Plugin() {
      @Override
      public PluginDescriptor descriptor() {
        return new PluginDescriptor(id, id, "1.0.0");
      }

      @Override
      public PluginConfigSchema configurationSchema() {
        return CONFIG;
      }

      @Override
      public PluginAuthSpec authenticationSpec() {
        return new PluginAuthSpec.StaticKey("apiKey", Set.of());
      }

      @Override
      public PluginInstance configure(PluginConfig config, PluginContext context) {
        var capabilities =
            JsonValues.readTree(config.valuesJson()).path("enabled").asBoolean()
                ? enabled.get()
                : List.<PluginCapability>of();
        return new PluginInstance() {
          @Override
          public List<PluginCapability> capabilities() {
            return capabilities;
          }

          @Override
          public void close() {}
        };
      }
    };
  }

  private static PluginMcpServer mcp(PluginTool tool) {
    return new PluginMcpServer() {
      @Override
      public String description() {
        return "MCP only";
      }

      @Override
      public List<PluginTool> tools() {
        return List.of(tool);
      }
    };
  }

  private static final class Probe implements PluginTool {
    private final Definition definition;
    private final List<Request> calls = new ArrayList<>();
    private Runnable beforeResult = () -> {};
    private Result result = new Result(List.of(new TextResultContent("lookup result")), false);

    Probe(String name) {
      this(new Definition(name, name, schema(1), Set.of("query")));
    }

    Probe(Definition definition) {
      this.definition = definition;
    }

    @Override
    public Definition definition() {
      return definition;
    }

    @Override
    public Result execute(Request request) {
      calls.add(request);
      beforeResult.run();
      return result;
    }
  }

  private record Key(Long actor, String plugin) {}

  private static final class Fixture implements AutoCloseable {
    private final Map<Key, PluginConfigurationRow> configs = new HashMap<>();
    private final Set<Key> credentials = new HashSet<>();
    private final ToolGatewayTestSupport.FakeTool fixed =
        new ToolGatewayTestSupport.FakeTool(ToolGatewayTestSupport.hostDescriptor("fixed-tool"));
    private final HarnessCatalog builtins = ToolGatewayTestSupport.defaultCatalog(fixed);
    private final AgentRuntimeReader agents = mock(AgentRuntimeReader.class);
    private final SpaceAccess access = mock(SpaceAccess.class);
    private final PluginExecutionStorage storage = mock(PluginExecutionStorage.class);
    private final EnvironmentCapabilityTransport transport =
        mock(EnvironmentCapabilityTransport.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final PluginCatalogRuntime runtime;
    private final DirectPluginToolCatalog catalog;
    private final ToolCatalogQueryService query;
    private final AgentConfigValidator validator;
    private final DatabaseAgentTurnContextResolver planner;

    Fixture(Plugin... plugins) {
      var registry = new PluginRegistry(List.of(plugins));
      var repository = mock(PluginConfigurationRepository.class);
      when(repository.find(any(), any()))
          .thenAnswer(
              call ->
                  Optional.ofNullable(
                      configs.get(new Key(call.getArgument(0), call.getArgument(1)))));
      runtime =
          new PluginCatalogRuntime(
              registry, repository, this::context, 16, Duration.ofMinutes(2), clock);
      catalog = new DirectPluginToolCatalog(builtins, registry, runtime);
      query = new ToolCatalogQueryService(builtins, catalog);
      validator = new AgentConfigValidator(builtins, catalog);
      planner =
          new DatabaseAgentTurnContextResolver(
              builtins,
              new AgentPromptComposer(),
              mock(EnvironmentRepository.class),
              catalog,
              mock(AgentShareService.class));
      when(agents.readCurrentAgent(AGENT, OWNER)).thenReturn(agent(List.of(TOOL)));
      fixed.body =
          (request, progress) ->
              new ToolOutcome(ToolGatewayTestSupport.result(request.call().id(), "still fixed"));
    }

    private PluginContext context(Long actor, Plugin plugin, PluginConfig config) {
      String id = plugin.descriptor().pluginId();
      var access = mock(PluginCredentialAccess.class);
      when(access.resolve())
          .thenAnswer(
              call -> {
                if (!credentials.contains(new Key(actor, id))) {
                  throw new PluginCredentialUnavailableException(
                      PluginCredentialUnavailableReason.NOT_CONNECTED, "not connected");
                }
                return new PluginCredentialSnapshot(
                    GENERATION,
                    id,
                    PluginCredentialKind.STATIC_KEY,
                    null,
                    null,
                    1L,
                    "{\"apiKey\":\"fixture\"}");
              });
      return new PluginContext(access, mock(PluginResourceGateway.class));
    }

    void enable(Long actor, String plugin, long version) {
      configure(actor, plugin, version, true);
      credentials.add(new Key(actor, plugin));
    }

    void configure(Long actor, String plugin, long version, boolean enabled) {
      configs.put(
          new Key(actor, plugin),
          new PluginConfigurationRow(plugin, version, "{\"enabled\":" + enabled + "}"));
    }

    List<String> names(Long actor) {
      return query.listTools(actor).stream().map(ToolCatalogEntryDTO::getName).toList();
    }

    String readDescription() {
      return builtins.findTool("read").orElseThrow().definition().descriptor().description();
    }

    AgentConfig.Builtin validated(Long actor, List<String> tools) {
      var dto = new AgentCreateDTO();
      dto.setDriver("builtin");
      dto.setDefaultModelId(206L);
      dto.setTools(tools);
      return (AgentConfig.Builtin) validator.from(actor, dto);
    }

    ToolBinding freeze(Long actor, String tool) {
      var plan =
          planner.resolve(
              THREAD_ID,
              ROOT_SESSION_ID,
              mock(EntryPath.class),
              identity(actor, "builtin"),
              agent(List.of(tool)),
              null);
      assertEquals(
          List.of(tool), plan.toolBindings().stream().map(b -> b.descriptor().name()).toList());
      var codec = new ToolBindingJsonCodec();
      return codec.decode(codec.encode(plan.toolBindings().getFirst()));
    }

    ToolGateway.Execution call(ToolBinding binding, Long actor, String driver) {
      var scope =
          new ToolGateway.ExecutionScope(
              THREAD_ID,
              ROOT_SESSION_ID,
              TurnMediaCapabilities.NONE,
              identity(actor, driver),
              602L,
              ImageInputTier.P1080);
      var approval =
          ToolApproval.request(NOW, "Review call", null)
              .decide(ToolApprovalDecision.ALLOWED, new UUID(0, 2), OWNER, null, NOW);
      return new ToolGateway.Execution(
          601L,
          scope,
          new ToolInvocationRequest(
              new ToolCall("plugin-call", binding.descriptor().name(), ARGS), binding),
          approval,
          new ToolGatewayTestSupport.RecordingRemoteExecutions(),
          null);
    }

    ToolExecutionGateway gateway(PermissionAction permission) {
      return new ToolExecutionGateway(
          builtins,
          transport,
          new PermissionEvaluator(new BashSurfaceAnalyzer()),
          () -> ToolGatewayTestSupport.settings(permission),
          new ToolGatewayTestSupport.FakeResourceStager(),
          () -> ToolGatewayTestSupport.RESOURCE_MAX_BYTES,
          ToolGatewayTestSupport.OVERLOAD_RETRY_DELAY,
          clock,
          new ConcurrencyAdmission(1),
          () -> 701L,
          catalog,
          storage,
          new CatalogToolExecutionAuthorization(access, agents));
    }

    @Override
    public void close() {
      runtime.close();
    }
  }
}
