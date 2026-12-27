package fun.fengwk.kkstudio.platform.harness.response;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.DisplayRow;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.builtin.BuiltinModelBudget;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Batched catalog projection for response-only Agent names, model display data and context limits.
 */
@Component
public final class HarnessResponseCatalog {

  private static final String BUILTIN = BuiltinExecution.DRIVER;
  private static final String LOCAL = "local";

  private final AgentAccessQuery agentAccess;
  private final ModelRepository modelRepository;
  private final HarnessThreadTreeActorQuery treeActors;
  private final ModelRuntimeConfigParser modelConfigParser;
  private final DriverRegistry driverRegistry;

  public HarnessResponseCatalog(
      AgentAccessQuery agentAccess,
      ModelRepository modelRepository,
      HarnessThreadTreeActorQuery treeActors,
      ModelRuntimeConfigParser modelConfigParser,
      DriverRegistry driverRegistry) {
    this.agentAccess = Objects.requireNonNull(agentAccess, "agentAccess");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.treeActors = Objects.requireNonNull(treeActors, "treeActors");
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
  }

  /** Model in effect and execution-override display data for one branch settings value. */
  public record BranchView(
      @Nullable String driver,
      @Nullable String modelName,
      @Nullable String variant,
      @Nullable String executionModelName,
      @Nullable Integer contextWindow) {

    /** The Agent is deleted and the branch carries no override of its own. */
    private static final BranchView UNAVAILABLE = new BranchView(null, null, null, null, null);
  }

  public record Lookup(
      Map<UUID, String> agentNames,
      Map<String, String> modelNames,
      Map<UUID, UUID> childAgentIds,
      Map<BranchSettings, BranchView> branches,
      Function<String, Set<String>> settingFieldWhitelists) {
    public Lookup {
      agentNames = Map.copyOf(agentNames);
      modelNames = Map.copyOf(modelNames);
      childAgentIds = Map.copyOf(childAgentIds);
      branches = Map.copyOf(branches);
      settingFieldWhitelists =
          Objects.requireNonNull(settingFieldWhitelists, "settingFieldWhitelists");
    }

    public static Lookup empty() {
      return new Lookup(Map.of(), Map.of(), Map.of(), Map.of(), driver -> Set.of());
    }

    /** Driver 提供的公开设置字段白名单；未提供时返回空集。 */
    public Set<String> publicSettingFields(String driverId) {
      return Set.copyOf(settingFieldWhitelists.apply(driverId));
    }

    public @Nullable String agentName(UUID agentId) {
      return agentNames.get(agentId);
    }

    public @Nullable String modelName(String frozenModelName) {
      return modelNames.get(frozenModelName);
    }

    public BranchView branch(BranchSettings settings) {
      return branches.getOrDefault(settings, BranchView.UNAVAILABLE);
    }

    public @Nullable String childAgentName(UUID childThreadId) {
      UUID agentId = childAgentIds.get(childThreadId);
      return agentId == null ? null : agentNames.get(agentId);
    }

    /** A delegated task never overrides the model, so it runs on its Agent's current default. */
    public @Nullable String childModelName(UUID childThreadId) {
      UUID agentId = childAgentIds.get(childThreadId);
      return agentId == null ? null : branch(new BranchSettings(agentId, null)).modelName();
    }
  }

  public Lookup lookup(
      Collection<BranchSettings> branches,
      Collection<Entry> entries,
      Collection<UUID> childThreadIds) {
    Set<BranchSettings> allBranches = new HashSet<>(branches);
    Set<UUID> children = new HashSet<>(childThreadIds);
    Set<FrozenModelIdentity> modelIdentities = new HashSet<>();
    for (Entry entry : entries) {
      if (entry.payload() instanceof NotificationPayload notification
          && notification.job() != null
          && notification.job().childThreadId() != null) {
        children.add(notification.job().childThreadId());
      }
      BranchSettings settings = branchSettings(entry.payload());
      if (settings != null) {
        allBranches.add(settings);
      }
      ModelSelection selection = modelSelection(entry.payload());
      if (selection != null) {
        modelIdentities.add(FrozenModelIdentity.decode(selection.modelName()));
      }
    }
    Map<UUID, UUID> childAgentIds = treeActors.currentAgentIds(children);
    for (UUID agentId : childAgentIds.values()) {
      allBranches.add(new BranchSettings(agentId, null));
    }
    Map<UUID, DisplayRow> agents =
        agentAccess
            .findDisplayRows(
                allBranches.stream().map(BranchSettings::agentId).collect(Collectors.toSet()))
            .stream()
            .collect(Collectors.toMap(DisplayRow::id, Function.identity()));

    Set<UUID> modelIds = new HashSet<>();
    for (FrozenModelIdentity identity : modelIdentities) {
      modelIds.add(identity.assetId());
    }
    for (BranchSettings branch : allBranches) {
      BuiltinExecution.Selection selection = builtinSelection(branch, agents.get(branch.agentId()));
      if (selection != null) {
        modelIds.add(selection.modelId());
      }
    }
    Map<UUID, Model> models =
        modelRepository.listByIds(modelIds).stream()
            .collect(Collectors.toMap(Model::id, Function.identity()));
    Map<UUID, List<String>> groupMembers =
        modelRepository.groupMemberConfigs(
            models.values().stream()
                .filter(model -> model.kind() == ModelKind.GROUP)
                .map(Model::id)
                .toList());

    Map<UUID, String> agentNames = new HashMap<>();
    for (DisplayRow agent : agents.values()) {
      if (!agent.deleted()) {
        agentNames.put(agent.id(), agent.name());
      }
    }
    Map<String, String> modelNames = new HashMap<>();
    for (FrozenModelIdentity identity : modelIdentities) {
      Model model = ownedModel(models, identity.assetId(), identity.ownerUserId());
      if (model != null) {
        modelNames.put(identity.encode(), model.name());
      }
    }
    Map<BranchSettings, BranchView> branchViews = new HashMap<>();
    for (BranchSettings branch : allBranches) {
      branchViews.put(
          branch, branchView(branch, agents.get(branch.agentId()), models, groupMembers));
    }
    return new Lookup(
        agentNames, modelNames, childAgentIds, branchViews, driverRegistry::publicSettingFields);
  }

  static @Nullable BranchSettings branchSettings(EntryPayload payload) {
    return switch (payload) {
      case RootPayload root -> root.settings();
      case TurnStartPayload start -> start.settings();
      case SettingsPayload settings -> settings.settings();
      default -> null;
    };
  }

  private static @Nullable ModelSelection modelSelection(EntryPayload payload) {
    if (payload instanceof ModelAttemptFailurePayload failure) {
      return failure.model();
    }
    AssistantMessageMetadata metadata =
        switch (payload) {
          case MessagePayload message -> message.assistantMetadata();
          case CompactionPayload compaction -> compaction.assistantMetadata();
          default -> null;
        };
    return metadata == null ? null : metadata.model();
  }

  /** The Builtin model in effect; null for a Local branch or a deleted Agent without override. */
  private static BuiltinExecution.@Nullable Selection builtinSelection(
      BranchSettings branch, @Nullable DisplayRow agent) {
    if (branch.execution() != null) {
      return BUILTIN.equals(branch.execution().driver())
          ? BuiltinExecution.parse(branch.execution())
          : null;
    }
    return agent == null || agent.deleted() || !BUILTIN.equals(agent.driver())
        ? null
        : new BuiltinExecution.Selection(agent.defaultModelId(), agent.variant());
  }

  private BranchView branchView(
      BranchSettings branch,
      @Nullable DisplayRow agent,
      Map<UUID, Model> models,
      Map<UUID, List<String>> groupMembers) {
    boolean overridden = branch.execution() != null;
    BuiltinExecution.Selection builtin = builtinSelection(branch, agent);
    if (builtin != null) {
      Model model =
          ownedModel(models, builtin.modelId(), agent == null ? null : agent.ownerUserId());
      if (model == null) {
        return new BranchView(BUILTIN, null, builtin.variant(), null, null);
      }
      return new BranchView(
          BUILTIN,
          model.name(),
          builtin.variant() == null ? defaultVariant(model) : builtin.variant(),
          overridden ? model.name() : null,
          contextWindow(model, groupMembers));
    }
    boolean available = agent != null && !agent.deleted();
    if (!overridden && !available) {
      return BranchView.UNAVAILABLE;
    }
    JsonNode override =
        overridden
            ? JsonCodecSupport.readTree(
                HarnessJson.STRICT_DECIMAL, branch.execution().settingsJson())
            : MissingNode.getInstance();
    return new BranchView(
        LOCAL,
        override.path("model").asString(available ? agent.model() : null),
        override.path("effort").asString(available ? agent.effort() : null),
        override.path("model").asString(null),
        null);
  }

  private static @Nullable Model ownedModel(
      Map<UUID, Model> models, UUID modelId, @Nullable UUID ownerUserId) {
    Model model = models.get(modelId);
    return model == null || ownerUserId != null && !ownerUserId.equals(model.ownerUserId())
        ? null
        : model;
  }

  private @Nullable String defaultVariant(Model model) {
    return model.kind() == ModelKind.MODEL
        ? modelConfigParser.parse(model.configJson()).defaultVariant()
        : null;
  }

  private @Nullable Integer contextWindow(Model model, Map<UUID, List<String>> groupMembers) {
    List<String> configs =
        model.kind() == ModelKind.MODEL
            ? List.of(model.configJson())
            : groupMembers.getOrDefault(model.id(), List.of());
    // A group deleted between the two reads has no members left and therefore no limit.
    return configs.isEmpty()
        ? null
        : BuiltinModelBudget.contextWindow(configs.stream().map(modelConfigParser::parse).toList());
  }
}
