package fun.fengwk.kkstudio.platform.harness.response;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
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
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.DisplayRow;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser.ParsedAgentModelConfig;
import fun.fengwk.kkstudio.platform.harness.builtin.BuiltinModelBudget;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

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
  private final ModelGroupConfigCodec groupConfigCodec;

  public HarnessResponseCatalog(
      AgentAccessQuery agentAccess,
      ModelRepository modelRepository,
      HarnessThreadTreeActorQuery treeActors,
      ModelRuntimeConfigParser modelConfigParser,
      ModelGroupConfigCodec groupConfigCodec) {
    this.agentAccess = Objects.requireNonNull(agentAccess, "agentAccess");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.treeActors = Objects.requireNonNull(treeActors, "treeActors");
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
    this.groupConfigCodec = Objects.requireNonNull(groupConfigCodec, "groupConfigCodec");
  }

  /** Model in effect and execution-override display data for one branch settings value. */
  public record BranchView(
      @Nullable String driver,
      @Nullable String modelName,
      @Nullable String variant,
      @Nullable String executionModelName,
      @Nullable Integer contextWindow) {}

  public record Lookup(
      Map<UUID, String> agentNames,
      Map<String, String> modelNames,
      Map<UUID, String> childAgentNames,
      Map<BranchSettings, BranchView> branches) {
    public Lookup {
      agentNames = Collections.unmodifiableMap(new HashMap<>(agentNames));
      modelNames = Collections.unmodifiableMap(new HashMap<>(modelNames));
      childAgentNames = Collections.unmodifiableMap(new HashMap<>(childAgentNames));
      branches = Collections.unmodifiableMap(new HashMap<>(branches));
    }

    public static Lookup empty() {
      return new Lookup(Map.of(), Map.of(), Map.of(), Map.of());
    }

    public @Nullable String agentName(UUID agentId) {
      return agentNames.get(agentId);
    }

    public @Nullable String modelName(String frozenModelName) {
      return modelNames.get(frozenModelName);
    }

    public @Nullable String childAgentName(UUID childThreadId) {
      return childAgentNames.get(childThreadId);
    }

    public @Nullable String branchDriver(BranchSettings settings) {
      BranchView view = branches.get(settings);
      return view == null ? null : view.driver();
    }

    public @Nullable String branchModelName(BranchSettings settings) {
      BranchView view = branches.get(settings);
      return view == null ? null : view.modelName();
    }

    public @Nullable String branchVariant(BranchSettings settings) {
      BranchView view = branches.get(settings);
      return view == null ? null : view.variant();
    }

    public @Nullable String executionModelName(BranchSettings settings) {
      BranchView view = branches.get(settings);
      return view == null ? null : view.executionModelName();
    }

    public @Nullable Integer contextWindow(BranchSettings settings) {
      BranchView view = branches.get(settings);
      return view == null ? null : view.contextWindow();
    }
  }

  public Lookup lookup(
      Collection<BranchSettings> branches,
      Collection<Entry> entries,
      Collection<UUID> childThreadIds,
      Collection<JobView> jobs) {
    Set<BranchSettings> allBranches = new LinkedHashSet<>(branches);
    Set<UUID> children = new LinkedHashSet<>(childThreadIds);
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
    }
    Map<UUID, UUID> threadAgentIds =
        children.isEmpty() ? Map.of() : treeActors.currentAgentIds(children);
    Set<UUID> agentIds = new LinkedHashSet<>();
    for (BranchSettings branch : allBranches) {
      agentIds.add(branch.agentId());
    }
    agentIds.addAll(threadAgentIds.values());
    Map<UUID, DisplayRow> agents = loadAgents(agentIds);
    Map<UUID, String> agentNames = new LinkedHashMap<>();
    agents.values().stream()
        .filter(agent -> !agent.deleted())
        .forEach(agent -> agentNames.put(agent.id(), agent.name()));
    Map<UUID, String> childAgentNames = new LinkedHashMap<>();
    for (Map.Entry<UUID, UUID> entry : threadAgentIds.entrySet()) {
      String name = agentNames.get(entry.getValue());
      if (name != null) {
        childAgentNames.put(entry.getKey(), name);
      }
    }

    Set<FrozenModelIdentity> modelIdentities = new LinkedHashSet<>();
    for (JobView job : jobs) {
      if (job.modelIdentity() == null) {
        continue;
      }
      try {
        modelIdentities.add(FrozenModelIdentity.decode(job.modelIdentity()));
      } catch (IllegalArgumentException ignored) {
        // Malformed job metadata has no current model display name.
      }
    }
    for (Entry entry : entries) {
      ModelSelection selection = modelSelection(entry);
      if (selection == null) {
        continue;
      }
      try {
        modelIdentities.add(FrozenModelIdentity.decode(selection.modelName()));
      } catch (IllegalArgumentException ignored) {
        // Malformed historical metadata has no current model display name.
      }
    }
    Set<UUID> modelIds = new LinkedHashSet<>();
    for (FrozenModelIdentity identity : modelIdentities) {
      modelIds.add(identity.assetId());
    }
    for (BranchSettings branch : allBranches) {
      DisplayRow agent = agents.get(branch.agentId());
      UUID modelId = branchBuiltinModelId(branch, agent);
      if (modelId != null) {
        modelIds.add(modelId);
        if (agent != null) {
          FrozenModelIdentity identity = new FrozenModelIdentity(agent.ownerUserId(), modelId);
          modelIdentities.add(identity);
        }
      }
    }
    Map<UUID, Model> models = loadModels(modelIds);
    Map<String, String> modelNames = new LinkedHashMap<>();
    for (FrozenModelIdentity identity : modelIdentities) {
      Model row = models.get(identity.assetId());
      if (row != null && identity.ownerUserId().equals(row.ownerUserId())) {
        modelNames.put(identity.encode(), row.name());
      }
    }
    Map<UUID, List<ModelRepository.GroupMemberRow>> groupMembers =
        loadGroupMembers(models.values());
    Map<BranchSettings, BranchView> branchViews = new LinkedHashMap<>();
    for (BranchSettings branch : allBranches) {
      branchViews.put(
          branch, branchView(branch, agents.get(branch.agentId()), models, groupMembers));
    }
    return new Lookup(agentNames, modelNames, childAgentNames, branchViews);
  }

  static @Nullable BranchSettings branchSettings(EntryPayload payload) {
    if (payload instanceof RootPayload root) {
      return root.settings();
    }
    if (payload instanceof TurnStartPayload start) {
      return start.settings();
    }
    if (payload instanceof SettingsPayload settings) {
      return settings.settings();
    }
    return null;
  }

  private static ModelSelection modelSelection(Entry entry) {
    if (entry.payload() instanceof MessagePayload message) {
      return message.assistantMetadata() == null ? null : message.assistantMetadata().model();
    }
    if (entry.payload() instanceof CompactionPayload compaction) {
      return compaction.assistantMetadata() == null ? null : compaction.assistantMetadata().model();
    }
    if (entry.payload() instanceof ModelAttemptFailurePayload failure) {
      return failure.model();
    }
    return null;
  }

  private static @Nullable UUID branchBuiltinModelId(
      BranchSettings branch, @Nullable DisplayRow agent) {
    if (branch.execution() != null) {
      if (!BUILTIN.equals(branch.execution().driver())) {
        return null;
      }
      try {
        return BuiltinExecution.parse(branch.execution()).modelId();
      } catch (IllegalArgumentException invalid) {
        return null;
      }
    }
    if (agent == null || agent.deleted() || !BUILTIN.equals(agent.driver())) {
      return null;
    }
    return agent.defaultModelId();
  }

  private BranchView branchView(
      BranchSettings branch,
      @Nullable DisplayRow agent,
      Map<UUID, Model> models,
      Map<UUID, List<ModelRepository.GroupMemberRow>> groupMembers) {
    if (branch.execution() != null) {
      String driver = branch.execution().driver();
      if (BUILTIN.equals(driver)) {
        BuiltinExecution.Selection selection;
        try {
          selection = BuiltinExecution.parse(branch.execution());
        } catch (IllegalArgumentException invalid) {
          return new BranchView(driver, null, null, null, null);
        }
        UUID owner = agent == null ? null : agent.ownerUserId();
        Model row = model(models, selection.modelId(), owner);
        String modelName = row == null ? null : row.name();
        String variant = builtinVariant(selection.variant(), row);
        Integer window = row == null ? null : contextWindow(row, groupMembers);
        return new BranchView(driver, modelName, variant, modelName, window);
      }
      if (LOCAL.equals(driver)) {
        LocalSelection selection = localSelection(branch.execution());
        String ownModel = agent == null || agent.deleted() ? null : agent.model();
        String ownEffort = agent == null || agent.deleted() ? null : agent.effort();
        String modelName = selection.model() != null ? selection.model() : ownModel;
        String variant = selection.effort() != null ? selection.effort() : ownEffort;
        return new BranchView(driver, modelName, variant, selection.model(), null);
      }
      return new BranchView(driver, null, null, null, null);
    }
    if (agent == null || agent.deleted()) {
      return new BranchView(null, null, null, null, null);
    }
    if (LOCAL.equals(agent.driver())) {
      return new BranchView(LOCAL, agent.model(), agent.effort(), null, null);
    }
    if (!BUILTIN.equals(agent.driver())) {
      return new BranchView(agent.driver(), null, null, null, null);
    }
    Model row =
        agent.defaultModelId() == null
            ? null
            : model(models, agent.defaultModelId(), agent.ownerUserId());
    String modelName = row == null ? null : row.name();
    String variant = builtinVariant(agent.variant(), row);
    Integer window = row == null ? null : contextWindow(row, groupMembers);
    return new BranchView(BUILTIN, modelName, variant, null, window);
  }

  private static Model model(Map<UUID, Model> models, UUID modelId, @Nullable UUID ownerUserId) {
    Model row = models.get(modelId);
    if (row == null) {
      return null;
    }
    if (ownerUserId != null && !ownerUserId.equals(row.ownerUserId())) {
      return null;
    }
    return row;
  }

  private @Nullable String builtinVariant(@Nullable String configured, @Nullable Model row) {
    String variant = configured == null ? null : configured.trim();
    if (variant != null && !variant.isEmpty()) {
      return variant;
    }
    if (row == null || row.kind() != ModelKind.MODEL) {
      return null;
    }
    ParsedAgentModelConfig parsed = parseModel(row.configJson());
    return parsed == null ? null : parsed.defaultVariant();
  }

  private static LocalSelection localSelection(ExecutionSelection selection) {
    try {
      JsonNode node =
          JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, selection.settingsJson());
      return new LocalSelection(textField(node, "model"), textField(node, "effort"));
    } catch (JacksonException invalid) {
      return new LocalSelection(null, null);
    }
  }

  private static @Nullable String textField(JsonNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isString() || value.stringValue().isBlank()) {
      return null;
    }
    return value.stringValue();
  }

  private record LocalSelection(@Nullable String model, @Nullable String effort) {}

  private @Nullable Integer contextWindow(
      Model row, Map<UUID, List<ModelRepository.GroupMemberRow>> groupMembers) {
    if (row.kind() == ModelKind.MODEL) {
      return parsedContextWindow(row.configJson());
    }
    if (row.kind() != ModelKind.GROUP) {
      return null;
    }
    List<ModelRepository.GroupMemberRow> members = groupMembers.getOrDefault(row.id(), List.of());
    List<ModelGroupMemberDTO> memberDtos = new ArrayList<>(members.size());
    for (ModelRepository.GroupMemberRow member : members) {
      ModelGroupMemberDTO dto = new ModelGroupMemberDTO();
      dto.setModelName(member.name());
      dto.setVariant(member.variant());
      memberDtos.add(dto);
    }
    ModelGroupConfigDTO group = groupConfigCodec.decode(row.groupConfigJson(), memberDtos);
    if (group.getMembers().isEmpty()) {
      return null;
    }
    List<ParsedAgentModelConfig> parsedMembers = new ArrayList<>(members.size());
    for (ModelRepository.GroupMemberRow member : members) {
      if (member.kind() != ModelKind.MODEL) {
        return null;
      }
      ParsedAgentModelConfig parsed = parseModel(member.config());
      if (parsed == null) {
        return null;
      }
      parsedMembers.add(parsed);
    }
    return BuiltinModelBudget.contextWindow(parsedMembers);
  }

  private @Nullable Integer parsedContextWindow(String configJson) {
    ParsedAgentModelConfig parsed = parseModel(configJson);
    return parsed == null ? null : BuiltinModelBudget.contextWindow(parsed);
  }

  private @Nullable ParsedAgentModelConfig parseModel(String configJson) {
    try {
      return modelConfigParser.parse(configJson);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private Map<UUID, DisplayRow> loadAgents(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    Map<UUID, DisplayRow> agents = new LinkedHashMap<>();
    agentAccess.findDisplayRows(ids).forEach(row -> agents.put(row.id(), row));
    return Map.copyOf(agents);
  }

  private Map<UUID, Model> loadModels(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    Map<UUID, Model> models = new LinkedHashMap<>();
    modelRepository.listByIds(ids).forEach(row -> models.put(row.id(), row));
    return Map.copyOf(models);
  }

  private Map<UUID, List<ModelRepository.GroupMemberRow>> loadGroupMembers(
      Collection<Model> models) {
    List<UUID> groupIds =
        models.stream()
            .filter(model -> model.kind() == ModelKind.GROUP)
            .map(Model::id)
            .distinct()
            .toList();
    if (groupIds.isEmpty()) {
      return Map.of();
    }
    Map<UUID, List<ModelRepository.GroupMemberRow>> result = new LinkedHashMap<>();
    modelRepository
        .listGroupMemberRows(groupIds)
        .forEach(
            row // lists are ordered by group and position
            -> result.computeIfAbsent(row.groupId(), ignored -> new ArrayList<>()).add(row));
    result.replaceAll((ignored, members) -> List.copyOf(members));
    return Map.copyOf(result);
  }
}
