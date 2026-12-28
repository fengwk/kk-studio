package fun.fengwk.kkstudio.platform.harness.task;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe.Available;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** Two short product transactions surround all host I/O. Only the caller admits the turn. */
@Component
public class TurnPreparation {
  private static final Pattern PERMISSION_ARGUMENT =
      Pattern.compile(
          "^--(?:permission-mode|permission-prompts|dangerously-skip-permissions"
              + "|allow-dangerously-skip-permissions|settings)(?:=|$)");
  private static final String REMINDER = "fun/fengwk/kkstudio/platform/prompts/local/platform.md";

  private final SpaceRelations spaces;
  private final EnvironmentRepository environments;
  private final EnvironmentRegistry connections;
  private final EnvironmentHostQueries hostQueries;
  private final EnvironmentSkillSync skills;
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
      EnvironmentSkillSync skills,
      LocalTurnPreparation local,
      PluginCatalogRuntime plugins,
      PluginRegistry registry,
      PluginConfigurationRepository pluginConfigurations,
      PluginCredentialStore credentials) {
    this.spaces = spaces;
    this.environments = environments;
    this.connections = connections;
    this.hostQueries = hostQueries;
    this.skills = skills;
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
      UUID spaceId,
      @Nullable Placement placement,
      AgentRuntime agent,
      @Nullable String spaceTitle,
      @Nullable EnvironmentFacts environment) {}

  public record Prepared(
      Selection selection,
      @Nullable CollaborationContext collaboration,
      @Nullable HostAgentContext host,
      @Nullable Available runtime,
      @Nullable HostStamp hostStamp,
      @Nullable String localSkillsPrompt) {}

  private record EnvironmentFacts(
      long version,
      CurrentEnvironmentContext context,
      @Nullable String architecture,
      List<String> builtinAgentsMdPaths,
      List<String> mcpServers) {}

  /** Called after acquiring the product locks for this exact authorization and placement. */
  public Selection select(
      Purpose purpose,
      UUID actorId,
      Target target,
      UUID spaceId,
      @Nullable Placement placement,
      AgentRuntime agent) {
    requireTransaction(true);
    Objects.requireNonNull(spaceId, "spaceId");
    if (placement == null) {
      requireBoundEnvironment(agent, null);
      return new Selection(purpose, actorId, target, spaceId, null, agent, null, null);
    }
    requireBoundEnvironment(agent, placement);
    String title = spaces.title(spaceId).orElseThrow(() -> DomainException.notFound("chat-space"));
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
    var config =
        environment.getConfigJson() == null
            ? null
            : DaemonConfigCodec.read(environment.getConfigJson());
    var facts =
        new EnvironmentFacts(
            environment.getVersion(),
            CurrentEnvironmentContext.selected(id, environment.getName(), host),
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
    return new Selection(purpose, actorId, target, spaceId, placement, agent, title, facts);
  }

  /** Rejects a Local Agent bound to another Environment before a target is persisted. */
  public static void requireBoundEnvironment(AgentRuntime agent, @Nullable Placement placement) {
    Objects.requireNonNull(agent, "agent");
    if (agent.agent().config() instanceof AgentConfig.Builtin) {
      return;
    }
    AgentConfig.Local local = (AgentConfig.Local) agent.agent().config();
    UUID bound = local.environmentId();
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
    return switch (agent.agent().config()) {
      case AgentConfig.Builtin builtin -> {
        if (placement == null || selected.purpose() == Purpose.COMPACTION) {
          yield new Prepared(selected, null, null, null, cwdStamp, null);
        }
        boolean shell = builtin.tools().contains(BuiltinTools.SHELL);
        var context = collaboration(selected, shell);
        var stamp = hostStamp(placement, cwdStamp, "AGENT_CONTEXT_UNAVAILABLE");
        skills.sync(stamp, agent.agent().skillIds(), false);
        var host =
            hostQueries.agentContext(
                stamp,
                placement.cwd(),
                agent.agent().skillIds(),
                selected.environment().builtinAgentsMdPaths(),
                false,
                agent.agent().useProjectSkills());
        yield new Prepared(selected, context, host, null, stamp, null);
      }
      case AgentConfig.Local localConfig -> {
        String runtime = localConfig.runtime();
        if (runtime == null || runtime.isBlank()) {
          throw DomainException.conflict(
              "LOCAL_RUNTIME_UNSUPPORTED", "Local Agent runtime is not configured");
        }
        var skillIds = agent.agent().skillIds();
        boolean useProjectSkills = agent.agent().useProjectSkills();
        boolean compact = selected.purpose() == Purpose.COMPACTION;
        if ((!skillIds.isEmpty() || useProjectSkills)
            && LocalRuntimeIds.NO_SKILLS.contains(runtime)) {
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
        if (compact && !evidence.compact()) {
          throw DomainException.conflict(
              "MANUAL_COMPACTION_UNAVAILABLE", "The selected runtime does not support compaction");
        }
        skills.sync(stamp, skillIds, false);
        String skillsPrompt =
            SkillsPrompt.local(local.skills(stamp, placement.cwd(), skillIds, useProjectSkills));
        yield new Prepared(
            selected, collaboration(selected, false), null, evidence, stamp, skillsPrompt);
      }
    };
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

  /** Compare the requalified selection and build canonical driver preparation JSON. */
  public String freeze(Prepared prepared, Selection current) {
    requireTransaction(true);
    var initial = prepared.selection();
    if (!initial.spaceId().equals(current.spaceId())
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
    return preparationJson(prepared, current);
  }

  private static String preparationJson(Prepared prepared, Selection current) {
    var agent = current.agent();
    ObjectNode root = HarnessJson.STRICT_DECIMAL.createObjectNode();
    if (prepared.collaboration() != null && prepared.host() != null) {
      ObjectNode builtin = root.putObject("builtin");
      builtin.set(
          "collaboration", HarnessJson.STRICT_DECIMAL.valueToTree(prepared.collaboration()));
      builtin.set("host", HarnessJson.STRICT_DECIMAL.valueToTree(prepared.host()));
    }
    if (prepared.runtime() != null
        && prepared.collaboration() != null
        && agent.agent().config() instanceof AgentConfig.Local localConfig) {
      var evidence = prepared.runtime();
      ObjectNode local = root.putObject("local");
      local.put(
          "environmentId", Objects.requireNonNull(current.placement()).environmentId().toString());
      ObjectNode settings = local.putObject("settings");
      settings.put("runtime", localConfig.runtime());
      settings.put("model", localConfig.model());
      settings.put("effort", localConfig.effort());
      settings.put("nativeAgent", localConfig.nativeAgent());
      settings.set("launchArgs", HarnessJson.STRICT_DECIMAL.valueToTree(localConfig.launchArgs()));
      local.put("runtimeVersion", evidence.version());
      ObjectNode capabilities = local.putObject("runtimeCapabilities");
      capabilities.put("answer", evidence.answer());
      // Explicit native permission arguments choose their own policy; the runtime refuses both.
      capabilities.put(
          "approvals",
          evidence.approvals()
              && localConfig.launchArgs().stream().noneMatch(PERMISSION_ARGUMENT.asPredicate()));
      capabilities.put("compact", evidence.compact());
      capabilities.put("nativeAgent", evidence.nativeAgent());
      capabilities.put("steer", evidence.steer());
      local.put(
          "platformPrompt",
          PromptRenderer.render(REMINDER, prepared.collaboration().localValues()).stripTrailing());
      local.put("skillsPrompt", Objects.requireNonNullElse(prepared.localSkillsPrompt(), ""));
    }
    try {
      return HarnessJson.STRICT_DECIMAL.writeValueAsString(NullCharacters.replace(root));
    } catch (RuntimeException failure) {
      throw new IllegalStateException("cannot encode turn preparation", failure);
    }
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
