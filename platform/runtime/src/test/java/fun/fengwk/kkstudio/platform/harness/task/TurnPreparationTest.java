package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeCapability;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialStore;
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
  private static final String AUTHORIZATION = "{\"spaceId\":\"" + SPACE + "\"}";

  @AfterEach
  void clearTransactionFlag() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void freezesLocalReminderWithSelectedEnvironmentMcpAndActorAuthenticatedToolPlugins() {
    var environments = mock(EnvironmentRepository.class);
    var connections = mock(EnvironmentRegistry.class);
    Environment environment = new Environment();
    environment.setId(ENVIRONMENT);
    environment.setName("Work & <env>");
    environment.setNote("Fixture");
    environment.setVersion(7L);
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setMcpServers(
        Map.of(
            "zeta",
            new DaemonMcpServerConfiguration(),
            "alpha",
            new DaemonMcpServerConfiguration()));
    environment.setDaemonConfig(config);
    when(environments.getById(ENVIRONMENT)).thenReturn(environment);
    var host =
        new DaemonHostInfo(
            DaemonOperatingSystem.LINUX, "UTC", "developer", "/home/developer", "/tmp", "x86_64");
    EnvironmentId environmentId = EnvironmentId.of(ENVIRONMENT);
    when(connections.find(environmentId))
        .thenReturn(
            Optional.of(
                new EnvironmentConnection(
                    environmentId,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    LiveEnvironmentStatus.READY,
                    new DaemonReadyMetadata("1.0.0", host),
                    List.of(),
                    Instant.now(),
                    Instant.now().plusSeconds(60))));

    var credentials = mock(PluginCredentialStore.class);
    var usableAccess = mock(PluginCredentialAccess.class);
    when(usableAccess.resolve())
        .thenReturn(
            new PluginCredentialSnapshot(
                UUID.randomUUID(), "usable.tool", null, null, 1, "{\"apiKey\":\"do-not-render\"}"));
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
                new TestPlugin("canvas.only", false, false)));
    var configurations = mock(PluginConfigurationRepository.class);
    for (String id : List.of("usable.tool", "no-credential.tool", "canvas.only")) {
      when(configurations.find(ACTOR, id))
          .thenReturn(Optional.of(new PluginConfigurationRow(ACTOR, id, 1, "{}")));
    }
    var plugins =
        new PluginCatalogRuntime(
            registry,
            configurations,
            (owner, plugin, pluginConfig) -> context(),
            List.of(),
            snapshot -> snapshot,
            8,
            Duration.ofMinutes(5),
            Clock.systemUTC());
    var local = mock(LocalTurnPreparation.class);
    when(local.probe(ENVIRONMENT, "node"))
        .thenReturn(
            LocalRuntimeCapability.newBuilder()
                .setRuntime("node")
                .setVersion("22.1.0")
                .setInstalled(true)
                .setSupported(true)
                .setNativeAgent(true)
                .setAnswer(true)
                .setCompact(true)
                .setSteer("turn")
                .build());
    var preparation =
        new TurnPreparation(
            jdbc(),
            environments,
            connections,
            mock(BuiltinHostPreparation.class),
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
              TurnPreparation.Purpose.COMPACTION,
              ACTOR,
              new TurnPreparation.Target(SESSION, THREAD),
              AUTHORIZATION,
              new Placement(ENVIRONMENT, "/work/&<project>"),
              localAgent());
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    TurnPreparation.Prepared prepared = preparation.prepare(selection);
    AgentSnapshot frozen;
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      frozen = preparation.freeze(prepared, selection);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
      plugins.close();
    }

    String parameters = frozen.effectiveParameters();
    assertTrue(parameters.contains("22.1.0"));
    assertTrue(parameters.contains("\"answer\":true"));
    String reminder =
        HarnessJson.STRICT_DECIMAL.readTree(parameters).required("localSystemReminder").asString();
    assertTrue(reminder.contains("chat_space: Shared &amp; &lt;space&gt;"));
    assertTrue(reminder.contains("session_id: " + SESSION));
    assertTrue(reminder.contains("thread_id: " + THREAD));
    assertTrue(reminder.contains("environment: Work &amp; &lt;env&gt; (" + ENVIRONMENT));
    assertTrue(reminder.contains("linux/x86_64"));
    assertTrue(reminder.contains("cwd: /work/&amp;&lt;project&gt;"));
    assertTrue(reminder.contains("servers: alpha, zeta"));
    assertTrue(reminder.contains("plugins: usable.tool"));
    assertFalse(reminder.contains("no-credential.tool"));
    assertFalse(reminder.contains("canvas.only"));
    assertFalse(reminder.contains("do-not-render"));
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
    return new PluginContext(
        unavailableAccess(), Optional.empty(), Optional.empty(), Optional.empty());
  }

  private static JdbcClient jdbc() {
    JdbcClient jdbc = mock(JdbcClient.class);
    JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
    @SuppressWarnings("unchecked")
    JdbcClient.MappedQuerySpec<String> query = mock(JdbcClient.MappedQuerySpec.class);
    when(jdbc.sql(anyString())).thenReturn(statement);
    when(statement.param(anyString(), any())).thenReturn(statement);
    when(statement.query(String.class)).thenReturn(query);
    when(query.single()).thenReturn("Shared & <space>");
    return jdbc;
  }

  private static AgentSnapshot localAgent() {
    return new AgentSnapshot(
        UUID.randomUUID(),
        ACTOR,
        "local-v1",
        "local",
        new BranchSettings(
            "assistant", new ExecutionSelection(LocalAgentDriver.ID, "{\"runtime\":\"node\"}")),
        "{\"agent\":{\"runtime\":\"node\",\"model\":\"fixture-model\"}}");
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
        public <T> List<T> contributions(Class<T> type) {
          return PluginInstance.contributionsOf(type, hasTool ? List.of(tool) : List.of());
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
        return new Result(List.of(), false, "{}");
      }
    };
  }
}
