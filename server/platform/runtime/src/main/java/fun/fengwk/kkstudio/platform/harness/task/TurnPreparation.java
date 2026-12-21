package fun.fengwk.kkstudio.platform.harness.task;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe.Available;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Two short product transactions surround all host I/O. Only the caller admits the turn. */
@Component
public class TurnPreparation {
  private static final String BUILTIN_HOST = "builtinPromptHost";
  private static final String LOCAL_APPEND_PROMPT = "localAppendSystemPrompt";
  private static final String REMINDER =
      "fun/fengwk/kkstudio/harness/prompts/local/system-reminder.md";

  private static final String LOCAL_DRIVER = "local";

  private final SpaceRelations spaces;
  private final EnvironmentRepository environments;
  private final EnvironmentRegistry connections;
  private final EnvironmentHostQueries hostQueries;
  private final BuiltinHostPreparation builtin;
  private final LocalTurnPreparation local;
  private final PluginCatalogRuntime plugins;
  private final PluginRegistry registry;
  private final PluginConfigurationRepository pluginConfigurations;
  private final PluginCredentialStore credentials;

  public TurnPreparation(
      SpaceRelations spaces,
      EnvironmentRepository environments,
      EnvironmentRegistry connections,
      EnvironmentHostQueries hostQueries,
      BuiltinHostPreparation builtin,
      LocalTurnPreparation local,
      PluginCatalogRuntime plugins,
      PluginRegistry registry,
      PluginConfigurationRepository pluginConfigurations,
      PluginCredentialStore credentials) {
    this.spaces = spaces;
    this.environments = environments;
    this.connections = connections;
    this.hostQueries = hostQueries;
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
      @Nullable Available runtime,
      @Nullable HostStamp hostStamp,
      @Nullable String localAppendSystemPrompt) {}

  private record EnvironmentFacts(
      long version,
      CurrentEnvironmentContext context,
      @Nullable String architecture,
      List<String> builtinAgentsMdPaths,
      List<String> mcpServers) {}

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
      if (LOCAL_DRIVER.equals(agent.driverId())) {
        throw DomainException.conflict(
            "TURN_PLACEMENT_CHANGED", "A Local turn requires a Session Environment");
      }
      requireBoundEnvironment(agent, null);
      return new Selection(
          purpose, actorId, target, authorizationSource, null, agent, null, null, null);
    }
    requireBoundEnvironment(agent, placement);
    UUID space = HarnessTurnAuthorization.authorizedSpace(authorizationSource);
    String title = spaces.title(space).orElseThrow(() -> DomainException.notFound("chat-space"));
    var environment = environments.getById(placement.environmentId());
    if (environment == null || environment.getDeletedAt() != null) {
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
            config == null
                ? DaemonConfigDTO.DEFAULT_BUILTIN_AGENTS_MD_PATHS
                : config.getBuiltinAgentsMdPaths(),
            config == null || config.getMcpServers() == null
                ? List.of()
                : config.getMcpServers().entrySet().stream()
                    .filter(entry -> entry.getValue().isEnabled())
                    .sorted(Map.Entry.comparingByKey())
                    .map(
                        entry ->
                            CollaborationContext.mcpServer(
                                entry.getKey(), entry.getValue().getDescription()))
                    .toList());
    return new Selection(
        purpose, actorId, target, authorizationSource, placement, agent, space, title, facts);
  }

  /** Rejects a Local Agent bound to another Environment before a target is persisted. */
  public static void requireBoundEnvironment(AgentSnapshot agent, @Nullable Placement placement) {
    Objects.requireNonNull(agent, "agent");
    UUID bound = boundEnvironmentId(agent);
    if (!LOCAL_DRIVER.equals(agent.driverId())) {
      if (bound != null) {
        throw DomainException.conflict(
            "LOCAL_ENVIRONMENT_MISMATCH", "Builtin Agent cannot bind an Environment");
      }
      return;
    }
    if (bound == null) {
      throw DomainException.conflict(
          "LOCAL_ENVIRONMENT_MISMATCH", "Local Agent requires an Environment binding");
    }
    if (placement == null) {
      throw DomainException.conflict(
          "LOCAL_ENVIRONMENT_MISMATCH", "Local Agent requires a Session Environment");
    }
    if (!bound.equals(placement.environmentId())) {
      throw DomainException.conflict(
          "LOCAL_ENVIRONMENT_MISMATCH", "Local Agent is bound to another Environment");
    }
  }

  private static @Nullable UUID boundEnvironmentId(AgentSnapshot agent) {
    JsonNode value =
        HarnessJson.STRICT_DECIMAL
            .readTree(agent.effectiveParameters())
            .path("agent")
            .path("environmentId");
    if (value.isMissingNode() || value.isNull()) {
      return null;
    }
    if (!value.isString() || value.asString().isBlank()) {
      throw DomainException.conflict(
          "LOCAL_ENVIRONMENT_MISMATCH", "Local Agent environment binding is invalid");
    }
    try {
      return UUID.fromString(value.asString());
    } catch (IllegalArgumentException invalid) {
      throw DomainException.conflict(
          "LOCAL_ENVIRONMENT_MISMATCH", "Local Agent environment binding is invalid");
    }
  }

  /** Performs no writes and does not hold the caller's authorization or Harness locks. */
  public Prepared prepare(Selection selected) {
    return prepare(selected, null);
  }

  /** Opening turns reuse the instance that verified their new Session's cwd. */
  public Prepared prepare(Selection selected, @Nullable HostStamp cwdStamp) {
    requireTransaction(false);
    var agent = selected.agent();
    var placement = selected.placement();
    requireBoundEnvironment(agent, placement);
    return switch (agent.driverId()) {
      case BuiltinExecution.DRIVER -> {
        if (placement == null || selected.purpose() == Purpose.COMPACTION) {
          yield new Prepared(selected, null, null, null, cwdStamp, null);
        }
        var config = HarnessJson.STRICT.readTree(agent.effectiveParameters()).required("agent");
        boolean shell =
            config.path("tools").valueStream().anyMatch(tool -> "shell".equals(tool.asText()));
        var context = collaboration(selected, shell);
        var stamp = hostStamp(placement, cwdStamp, "AGENT_CONTEXT_UNAVAILABLE");
        var host =
            builtin.read(
                stamp,
                agent,
                placement.cwd(),
                config.required("skills"),
                selected.environment().builtinAgentsMdPaths());
        yield new Prepared(selected, context, host, null, stamp, null);
      }
      case LOCAL_DRIVER -> {
        var parameters = HarnessJson.STRICT_DECIMAL.readTree(agent.effectiveParameters());
        var config = parameters.required("agent");
        String runtime =
            HarnessJson.STRICT_DECIMAL
                .readTree(agent.settings().execution().settingsJson())
                .required("runtime")
                .asString();
        List<String> skillNames = skillNames(config);
        String append;
        if (selected.purpose() == Purpose.COMPACTION) {
          append = frozenAppendPrompt(parameters, skillNames);
        } else {
          if (!skillNames.isEmpty() && !LocalTurnPreparation.supportsPlatformSkills(runtime)) {
            throw DomainException.conflict(
                "LOCAL_SKILLS_UNSUPPORTED",
                "The selected Local runtime does not support platform skills");
          }
          append = null;
        }
        if (append != null
            && !append.isEmpty()
            && !LocalTurnPreparation.supportsPlatformSkills(runtime)) {
          throw DomainException.conflict(
              "LOCAL_SKILLS_UNSUPPORTED",
              "The selected Local runtime does not support platform skills");
        }
        var stamp =
            hostStamp(
                Objects.requireNonNull(placement),
                cwdStamp,
                EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE);
        var evidence = local.probe(stamp, runtime);
        if (selected.purpose() == Purpose.COMPACTION && !evidence.compact()) {
          throw DomainException.conflict(
              "MANUAL_COMPACTION_UNAVAILABLE", "The selected runtime does not support compaction");
        }
        if (selected.purpose() == Purpose.MESSAGE) {
          var skills =
              skillNames.isEmpty()
                  ? HostAgentContext.EMPTY
                  : local.skills(stamp, placement.cwd(), skillNames);
          append = SkillsPrompt.local(skills.skills());
        }
        yield new Prepared(selected, collaboration(selected, true), null, evidence, stamp, append);
      }
      default -> throw DomainException.validation("agent", "Unsupported Agent driver");
    };
  }

  private static List<String> skillNames(JsonNode config) {
    JsonNode skills = config.path("skills");
    if (skills.isMissingNode() || skills.isNull()) {
      return List.of();
    }
    if (!skills.isArray()) {
      throw DomainException.validation("agent", "Agent skills must be an array");
    }
    List<String> names = new ArrayList<>();
    for (JsonNode skill : skills) {
      if (!skill.isString()) {
        throw DomainException.validation("agent", "Agent skills must contain strings");
      }
      names.add(skill.asString());
    }
    return List.copyOf(names);
  }

  private static String frozenAppendPrompt(JsonNode parameters, List<String> skillNames) {
    JsonNode value = parameters.get(LOCAL_APPEND_PROMPT);
    if (value != null && value.isString()) {
      return value.asString();
    }
    if (value != null && !value.isNull()) {
      throw DomainException.validation("agent", "Frozen Local skills prompt must be a string");
    }
    if (!skillNames.isEmpty()) {
      throw DomainException.conflict(
          "MANUAL_COMPACTION_UNAVAILABLE",
          "Local compaction requires the frozen platform skills prompt");
    }
    return "";
  }

  private HostStamp hostStamp(
      Placement placement, @Nullable HostStamp cwdStamp, String offlineReason) {
    var environment = EnvironmentId.of(placement.environmentId());
    if (cwdStamp != null) {
      if (!environment.equals(cwdStamp.environmentId())) {
        throw EnvironmentHostQueries.stale("Prepared Environment changed");
      }
      return cwdStamp;
    }
    return hostQueries
        .ready(environment)
        .orElseThrow(
            () ->
                DomainException.unavailable(
                    offlineReason, "The selected Environment is not READY"));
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
    if (prepared.hostStamp() != null) {
      hostQueries.requireCurrent(prepared.hostStamp());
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
      parameters.put(
          LOCAL_APPEND_PROMPT, Objects.requireNonNull(prepared.localAppendSystemPrompt()));
      var evidence = Objects.requireNonNull(prepared.runtime());
      parameters.put("localRuntimeVersion", evidence.version());
      parameters
          .putObject("localRuntimeCapabilities")
          .put("answer", evidence.answer())
          .put("compact", evidence.compact())
          .put("nativeAgent", evidence.nativeAgent())
          .put("steer", evidence.steer());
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
        cli ? env.mcpServers() : List.of(),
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
