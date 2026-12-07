package fun.fengwk.kkstudio.platform.harness.task;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeCapability;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Two short product transactions surround all host I/O. Only the caller admits the turn. */
@Component
public class TurnPreparation {
  private static final String BUILTIN_HOST = "builtinPromptHost";
  private static final String REMINDER =
      "fun/fengwk/kkstudio/harness/prompts/local/system-reminder.md";

  private final JdbcClient jdbc;
  private final EnvironmentRepository environments;
  private final EnvironmentRegistry connections;
  private final BuiltinHostPreparation builtin;
  private final LocalTurnPreparation local;
  private final PluginCatalogRuntime plugins;
  private final PluginRegistry registry;
  private final PluginConfigurationRepository pluginConfigurations;
  private final PluginCredentialStore credentials;

  public TurnPreparation(
      JdbcClient jdbc,
      EnvironmentRepository environments,
      EnvironmentRegistry connections,
      BuiltinHostPreparation builtin,
      LocalTurnPreparation local,
      PluginCatalogRuntime plugins,
      PluginRegistry registry,
      PluginConfigurationRepository pluginConfigurations,
      PluginCredentialStore credentials) {
    this.jdbc = jdbc;
    this.environments = environments;
    this.connections = connections;
    this.builtin = builtin;
    this.local = local;
    this.plugins = plugins;
    this.registry = registry;
    this.pluginConfigurations = pluginConfigurations;
    this.credentials = credentials;
  }

  public enum Purpose {
    MESSAGE,
    COMPACTION
  }

  /** Product-visible Session and the exact Thread that will execute. */
  public record Target(UUID sessionId, UUID threadId) {}

  public record Selection(
      Purpose purpose,
      UUID actorId,
      Target target,
      String authorizationSource,
      @Nullable Placement placement,
      AgentSnapshot agent,
      @Nullable UUID spaceId,
      @Nullable String spaceTitle,
      @Nullable EnvironmentFacts environment) {}

  public record Prepared(
      Selection selection,
      @Nullable CollaborationContext collaboration,
      @Nullable HostAgentContext host,
      @Nullable LocalRuntimeCapability runtime) {}

  private record EnvironmentFacts(
      long version,
      CurrentEnvironmentContext context,
      @Nullable String architecture,
      @Nullable String builtinAgentsMdPath,
      List<String> mcpServerNames) {}

  public record FrozenBuiltin(CollaborationContext collaboration, HostAgentContext hostContext) {}

  /** Called after acquiring the product locks for this exact authorization and placement. */
  public Selection select(
      Purpose purpose,
      UUID actorId,
      Target target,
      String authorizationSource,
      @Nullable Placement placement,
      AgentSnapshot agent) {
    requireTransaction(true);
    if (placement == null) {
      if (LocalAgentDriver.ID.equals(agent.driverId())) {
        throw DomainException.conflict(
            "TURN_PLACEMENT_CHANGED", "A Local turn requires a Session Environment");
      }
      return new Selection(
          purpose, actorId, target, authorizationSource, null, agent, null, null, null);
    }
    UUID space = HarnessTurnAuthorization.authorizedSpace(authorizationSource);
    String title =
        jdbc.sql("select title from chat_space where id = :space")
            .param("space", space)
            .query(String.class)
            .single();
    var environment = environments.getById(placement.environmentId());
    if (environment == null || environment.getArchivedAt() != null) {
      throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Session Environment changed");
    }
    EnvironmentId id = EnvironmentId.of(placement.environmentId());
    var host =
        connections
            .find(id)
            .map(EnvironmentConnection::readyMetadata)
            .map(ready -> ready.hostInfo())
            .orElse(null);
    var config = environment.getDaemonConfig();
    var facts =
        new EnvironmentFacts(
            environment.getVersion(),
            CurrentEnvironmentContext.selected(
                id, environment.getName(), environment.getNote(), host),
            host == null ? null : host.architecture(),
            config == null ? null : config.getBuiltinAgentsMdPath(),
            config == null || config.getMcpServers() == null
                ? List.of()
                : config.getMcpServers().keySet().stream().sorted().toList());
    return new Selection(
        purpose, actorId, target, authorizationSource, placement, agent, space, title, facts);
  }

  /** Performs no writes and does not hold the caller's authorization or Harness locks. */
  public Prepared prepare(Selection selected) {
    requireTransaction(false);
    var agent = selected.agent();
    var placement = selected.placement();
    return switch (agent.driverId()) {
      case BuiltinExecution.DRIVER -> {
        if (placement == null || selected.purpose() == Purpose.COMPACTION) {
          yield new Prepared(selected, null, null, null);
        }
        var config = HarnessJson.STRICT.readTree(agent.effectiveParameters()).required("agent");
        boolean shell =
            config.path("tools").valueStream().anyMatch(tool -> "shell".equals(tool.asText()));
        var context = collaboration(selected, shell);
        var host =
            builtin.read(
                agent,
                placement,
                config.required("skills"),
                selected.environment().builtinAgentsMdPath());
        yield new Prepared(selected, context, host, null);
      }
      case LocalAgentDriver.ID -> {
        String runtime =
            HarnessJson.STRICT_DECIMAL
                .readTree(agent.settings().execution().settingsJson())
                .required("runtime")
                .asString();
        var evidence = local.probe(Objects.requireNonNull(placement).environmentId(), runtime);
        yield new Prepared(selected, collaboration(selected, true), null, evidence);
      }
      default -> throw DomainException.validation("agent", "Unsupported Agent driver");
    };
  }

  /** Compare the requalified selection and attach the prepared inputs for atomic admission. */
  public AgentSnapshot freeze(Prepared prepared, Selection current) {
    requireTransaction(true);
    var initial = prepared.selection();
    if (!initial.authorizationSource().equals(current.authorizationSource())
        || !Objects.equals(initial.placement(), current.placement())
        || !initial.target().equals(current.target())
        || !initial.actorId().equals(current.actorId())) {
      throw DomainException.conflict(
          "TURN_AUTHORIZATION_CHANGED", "Turn authorization or placement changed");
    }
    if (!initial.equals(current)) {
      throw DomainException.conflict(
          "TURN_SELECTION_CHANGED", "Turn selection or Environment configuration changed");
    }
    var agent = current.agent();
    if (prepared.collaboration() == null) {
      return agent;
    }
    var parameters = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(agent.effectiveParameters());
    if (prepared.host() != null) {
      parameters.set(
          BUILTIN_HOST,
          HarnessJson.STRICT.valueToTree(
              new FrozenBuiltin(prepared.collaboration(), prepared.host())));
    } else {
      var values = new HashMap<>(prepared.collaboration().values());
      values.putAll(prepared.collaboration().cliValues());
      parameters.put(
          "localSystemReminder", PromptRenderer.render(REMINDER, values).stripTrailing());
      var evidence = prepared.runtime();
      parameters.remove("localRuntimeVersion");
      parameters.remove("localRuntimeCapabilities");
      if (evidence != null) {
        parameters.put("localRuntimeVersion", evidence.getVersion());
        parameters
            .putObject("localRuntimeCapabilities")
            .put("answer", evidence.getAnswer())
            .put("compact", evidence.getCompact())
            .put("nativeAgent", evidence.getNativeAgent())
            .put("steer", evidence.getSteer());
      }
    }
    return new AgentSnapshot(
        agent.agentId(),
        agent.ownerId(),
        agent.version(),
        agent.driverId(),
        agent.settings(),
        parameters.toString());
  }

  public static @Nullable FrozenBuiltin builtinContext(JsonNode parameters) {
    var context = parameters.get(BUILTIN_HOST);
    return context == null ? null : HarnessJson.STRICT.treeToValue(context, FrozenBuiltin.class);
  }

  private CollaborationContext collaboration(Selection selection, boolean cli) {
    var env = Objects.requireNonNull(selection.environment());
    var target = selection.target();
    return new CollaborationContext(
        selection.spaceId(),
        selection.spaceTitle(),
        target.sessionId(),
        target.threadId(),
        env.context(),
        env.architecture(),
        Objects.requireNonNull(selection.placement()).cwd(),
        cli ? env.mcpServerNames() : List.of(),
        cli ? availablePluginNames(selection.actorId()) : List.of());
  }

  private List<String> availablePluginNames(UUID actor) {
    List<String> names = new ArrayList<>();
    try (var lease = plugins.acquire(actor)) {
      var catalog = lease.snapshot();
      for (var entry : catalog.configuredPlugins()) {
        String id = entry.descriptor().pluginId();
        if (catalog.pluginTools(id).isEmpty()
            || pluginConfigurations
                .find(actor, id)
                .filter(row -> row.version() == entry.config().revision())
                .isEmpty()) {
          continue;
        }
        var plugin = registry.find(id).orElseThrow();
        var auth = plugin.authenticationSpec();
        if (!(auth instanceof PluginAuthSpec.None)) {
          try {
            var credential = credentials.scope(actor, plugin, entry.config()).resolve();
            if (auth instanceof PluginAuthSpec.StaticKey key
                && HarnessJson.STRICT
                    .readTree(credential.payloadJson())
                    .path(key.secretField())
                    .asString("")
                    .isBlank()) {
              continue;
            }
          } catch (PluginCredentialUnavailableException unavailable) {
            continue;
          }
        }
        names.add(id);
      }
    }
    return names.stream().sorted().toList();
  }

  private static void requireTransaction(boolean active) {
    if (TransactionSynchronizationManager.isActualTransactionActive() != active) {
      throw new IllegalStateException(
          active
              ? "Turn selection and freeze require a transaction"
              : "Host preparation must run outside a transaction");
    }
  }
}
