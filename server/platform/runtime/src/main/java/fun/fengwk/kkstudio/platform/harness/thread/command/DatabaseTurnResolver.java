package fun.fengwk.kkstudio.platform.harness.thread.command;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.SystemContext;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.compaction.RequestTokenEstimator;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.builtin.BuiltinModelBudget;
import fun.fengwk.kkstudio.platform.harness.thread.command.TurnModelSelectionResolver.MemberRuntime;
import fun.fengwk.kkstudio.platform.harness.thread.command.TurnModelSelectionResolver.SelectionSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;

/** Builds a Builtin request from the current Agent and the accepted turn identity. */
@Component
public final class DatabaseTurnResolver implements TurnResolver {

  /** 所有确定性拒绝共用的稳定 AssistantError code。 */
  public static final String REJECTION_CODE = "PLANNING_FAILED";

  private final TurnModelSelectionResolver selectionResolver;
  private final CompactionConfigProvider compactionConfigProvider;
  private final DatabaseAgentTurnContextResolver contextResolver;
  private final RequestTokenEstimator requestTokenEstimator;
  private final SystemSettingsSnapshot systemSettings;
  private final AgentRuntimeReader agentRuntimeReader;
  private final ModelRepository modelRepository;

  private final SpaceAccess spaceAccess;

  public DatabaseTurnResolver(
      SpaceAccess spaceAccess,
      AgentRuntimeReader agentRuntimeReader,
      AgentAccessQuery access,
      ModelRepository modelRepository,
      ModelRuntimeConfigParser modelConfigParser,
      ModelGroupConfigCodec groupConfigCodec,
      CompactionConfigProvider compactionConfigProvider,
      DatabaseAgentTurnContextResolver contextResolver,
      RequestTokenEstimator requestTokenEstimator,
      SystemSettingsSnapshot systemSettings) {
    this.spaceAccess = spaceAccess;
    this.agentRuntimeReader = Objects.requireNonNull(agentRuntimeReader, "agentRuntimeReader");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.selectionResolver =
        new TurnModelSelectionResolver(modelConfigParser, groupConfigCodec, access);
    this.compactionConfigProvider =
        Objects.requireNonNull(compactionConfigProvider, "compactionConfigProvider");
    this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver");
    this.requestTokenEstimator =
        Objects.requireNonNull(requestTokenEstimator, "requestTokenEstimator");
    this.systemSettings = Objects.requireNonNull(systemSettings, "systemSettings");
  }

  @Override
  public Result resolve(UUID threadId, UUID rootSessionId, EntryPath path, String preparationJson) {
    Objects.requireNonNull(path, "path");
    try {
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(rootSessionId, "rootSessionId");
      RequestPlan request = planRequest(threadId, rootSessionId, path, preparationJson);
      long reserve =
          compactionConfigProvider
              .compactionConfig()
              .effectiveReserve(request.conversationMaxOutputTokens());
      int contextWindow = request.conversationContextWindow();
      if (request.estimatedInputTokens() + reserve > contextWindow) {
        return new CompactionRequired(contextWindow);
      }
      int outputTokens =
          request.resolved().members().stream()
              .mapToInt(
                  member ->
                      TurnModelBudget.outputTokens(
                          member.parsed(),
                          TurnModelBudget.contextWindow(member.parsed()),
                          request.estimatedInputTokens()))
              .min()
              .orElseThrow();
      return new TurnResolver.Resolved(requestSpec(request, outputTokens));
    } catch (DomainException | TurnRejection | AgentTurnContextException rejection) {
      return rejected(rejection.getMessage());
    } catch (DataAccessException failure) {
      throw new TurnResolveTransientException(
          "turn resolution infrastructure unavailable", failure);
    }
  }

  @Override
  public Result resolveCompactionBranch(UUID threadId, UUID rootSessionId, EntryPath path) {
    Objects.requireNonNull(path, "path");
    try {
      return resolveCompactionBranch(path);
    } catch (DomainException | TurnRejection | AgentTurnContextException rejection) {
      return rejected(rejection.getMessage());
    } catch (DataAccessException failure) {
      throw new TurnResolveTransientException(
          "turn resolution infrastructure unavailable", failure);
    }
  }

  @Override
  public OptionalInt contextWindow(
      TurnIdentity.AgentRef agent, ExecutionSelection executionOverride) {
    try {
      AgentRuntime runtime =
          agentRuntimeReader.readCurrent(agent.agentId(), agent.ownerId(), executionOverride);
      if (!BuiltinExecution.DRIVER.equals(runtime.driverId())) {
        return OptionalInt.empty();
      }
      if (runtime.model() == null) {
        return OptionalInt.empty();
      }
      SelectionSnapshot resolved =
          selectionResolver.resolve(runtime.ownerId(), runtime.model(), runtime.effectiveVariant());
      return OptionalInt.of(resolved.contextWindow());
    } catch (DomainException | TurnRejection failure) {
      return OptionalInt.empty();
    }
  }

  private record RequestPlan(
      SelectionSnapshot resolved,
      AgentTurnContext context,
      long estimatedInputTokens,
      long conversationMaxOutputTokens,
      int conversationContextWindow) {}

  private ModelRequestSpec requestSpec(RequestPlan request, int outputTokens) {
    MemberRuntime first = request.resolved().members().getFirst();
    return new ModelRequestSpec(
        first.providerType(),
        request.resolved().descriptor(),
        first.variant(),
        outputTokens,
        request.context().toolBindings(),
        request.context().subagentBindings(),
        request.resolved().group(),
        request.context().systemSections(),
        systemSettings.get().storageMedia().imageTier());
  }

  private AgentRuntime currentAgent(EntryPath path, TurnIdentity identity) {
    return currentAgent(identity, openStart(path).settings());
  }

  private AgentRuntime currentAgent(TurnIdentity identity, BranchSettings settings) {
    if (spaceAccess.revoked(identity)) {
      throw TurnRejection.of("Turn authorization revoked");
    }
    AgentRuntime runtime =
        agentRuntimeReader.readCurrent(
            identity.agent().agentId(), identity.agent().ownerId(), settings.execution());
    if (!runtime.agentId().equals(identity.agent().agentId())
        || !runtime.ownerId().equals(identity.agent().ownerId())) {
      throw TurnRejection.of("current Agent does not match the turn identity");
    }
    if (!runtime.driverId().equals(identity.agent().driverId())) {
      throw TurnRejection.of(
          "Agent driver changed from " + identity.agent().driverId() + " to " + runtime.driverId());
    }
    return runtime;
  }

  private RequestPlan planRequest(
      UUID threadId, UUID rootSessionId, EntryPath path, String preparationJson) {
    TurnIdentity identity = requiredIdentity(path);
    AgentRuntime runtime = currentAgent(path, identity);
    Model model = runtime.model();
    if (model == null) {
      throw TurnRejection.of("current Agent has no Builtin model");
    }
    SelectionSnapshot resolved =
        selectionResolver.resolve(runtime.ownerId(), model, runtime.effectiveVariant());
    MemberRuntime first = resolved.members().getFirst();
    EntryPath sectionPath = VisibleHistory.forExecution(path, true);
    EntryPath requestPath =
        resolved.group() != null ? VisibleHistory.forExecution(path, false) : sectionPath;
    AgentTurnContext context =
        TurnSystemMessageProjector.alignToolGuidance(
            requestPath,
            contextResolver.resolve(
                threadId, rootSessionId, sectionPath, identity, runtime, preparationJson));
    for (MemberRuntime member : resolved.members()) {
      if (!context.toolBindings().isEmpty() && !member.parsed().tools()) {
        throw TurnRejection.of("model does not support tools: " + member.modelDisplayName());
      }
      requireReasoningSupport(member);
      TurnModelBudget.outputTokens(member.parsed());
    }
    int contextWindow = resolved.contextWindow();
    List<String> requestSystemMessages =
        TurnSystemMessageProjector.project(
            requestPath, context, first.providerType(), resolved.descriptor());
    long estimatedInputTokens =
        requestTokenEstimator.estimateRequestTokens(requestPath, requestSystemMessages);
    long conversationMaxOutputTokens =
        resolved.members().stream()
            .mapToLong(member -> member.parsed().maxOutputTokens())
            .min()
            .orElseThrow();
    return new RequestPlan(
        resolved, context, estimatedInputTokens, conversationMaxOutputTokens, contextWindow);
  }

  private static void requireReasoningSupport(MemberRuntime member) {
    if (member.variant().reasoningEffort() != null && !member.parsed().reasoning()) {
      throw TurnRejection.of("model does not support reasoning: " + member.modelDisplayName());
    }
  }

  @Override
  public Result resolveCompaction(EntryPath path) {
    Objects.requireNonNull(path, "path");
    try {
      CompactionStartPayload compaction = compactionStart(path);
      return resolveCompactionBudget(compaction.identity(), compaction.settings());
    } catch (DomainException | TurnRejection | AgentTurnContextException rejection) {
      return rejected(rejection.getMessage());
    } catch (DataAccessException failure) {
      throw new TurnResolveTransientException(
          "turn resolution infrastructure unavailable", failure);
    }
  }

  private Result resolveCompactionBudget(TurnIdentity identity, BranchSettings settings) {
    if (identity == null || !BuiltinExecution.DRIVER.equals(identity.agent().driverId())) {
      throw TurnRejection.of("Builtin Agent identity is unavailable for compaction");
    }
    AgentRuntime runtime = currentAgent(identity, settings);
    Model model = runtime.model();
    if (model == null) {
      throw TurnRejection.of("current Agent has no Builtin model");
    }
    SelectionSnapshot resolved =
        selectionResolver.resolve(runtime.ownerId(), model, runtime.effectiveVariant());
    for (MemberRuntime member : resolved.members()) {
      requireReasoningSupport(member);
    }
    int maxOutputTokens =
        resolved.members().stream()
            .mapToInt(member -> TurnModelBudget.outputTokens(member.parsed()))
            .min()
            .orElseThrow();
    int outputBudget;
    try {
      outputBudget =
          BuiltinModelBudget.compactionOutputBudget(
              compactionConfigProvider.compactionConfig(), maxOutputTokens);
    } catch (IllegalArgumentException error) {
      throw TurnRejection.of(error.getMessage());
    }
    return new TurnResolver.CompactionResolved(outputBudget);
  }

  private Result resolveCompactionBranch(EntryPath path) {
    TurnIdentity identity = requiredIdentity(path);
    AgentRuntime runtime = currentAgent(path, identity);
    Model model = runtime.model();
    if (model == null) {
      throw TurnRejection.of("current Agent has no Builtin model");
    }
    SelectionSnapshot resolved =
        selectionResolver.resolve(runtime.ownerId(), model, runtime.effectiveVariant());
    CompactionBranchPlan current = compactionBranchPlan(path, resolved);
    if (current != null) {
      return new TurnResolver.Resolved(compactionSpec(resolved, current));
    }
    ModelSelection previous = lastAssistantModelSelection(path);
    if (previous != null) {
      try {
        UUID previousModelId = Uuids.parseCanonical(previous.modelRef(), "modelRef");
        Model previousModel = modelRepository.getById(runtime.ownerId(), previousModelId);
        if (previousModel != null) {
          SelectionSnapshot previousResolved =
              selectionResolver.resolve(runtime.ownerId(), previousModel, previous.variant());
          CompactionBranchPlan fallback = compactionBranchPlan(path, previousResolved);
          if (fallback != null) {
            return new TurnResolver.Resolved(compactionSpec(previousResolved, fallback));
          }
        }
      } catch (IllegalArgumentException | TurnRejection unusable) {
        // The previous reply's model is not a usable compaction fallback.
      }
    }
    throw TurnRejection.of(
        "current model context is too small for compaction and no model is available for compaction");
  }

  private record CompactionBranchPlan(SystemContext inherited, int outputTokens) {}

  private CompactionBranchPlan compactionBranchPlan(EntryPath path, SelectionSnapshot resolved) {
    for (MemberRuntime member : resolved.members()) {
      requireReasoningSupport(member);
      TurnModelBudget.outputTokens(member.parsed());
    }
    EntryPath requestPath = VisibleHistory.forExecution(path, resolved.group() == null);
    SystemContext inherited =
        requestPath
            .systemContext()
            .orElseGet(
                () ->
                    new SystemContext(
                        Map.of(
                            "summary",
                            "Summarize the conversation according to the supplied summary instructions."),
                        List.of(),
                        List.of()));
    String systemInstruction = inherited.systemInstruction();
    long estimatedInputTokens =
        requestTokenEstimator.estimateRequestTokens(requestPath, List.of(systemInstruction));
    if (estimatedInputTokens >= resolved.contextWindow()) {
      return null;
    }
    int outputTokens =
        resolved.members().stream()
            .mapToInt(
                member ->
                    TurnModelBudget.outputTokens(
                        member.parsed(),
                        TurnModelBudget.contextWindow(member.parsed()),
                        estimatedInputTokens))
            .min()
            .orElseThrow();
    return new CompactionBranchPlan(inherited, outputTokens);
  }

  private ModelRequestSpec compactionSpec(SelectionSnapshot resolved, CompactionBranchPlan plan) {
    MemberRuntime first = resolved.members().getFirst();
    ModelVariant requestVariant = first.variant();
    ModelGroupExecution group = resolved.group();
    if (resolved.descriptor().reasoning() && resolved.descriptor().messageLevelEffort()) {
      requestVariant = lowEffort(requestVariant);
      if (group != null) {
        group =
            new ModelGroupExecution(
                group.groupRef(),
                group.groupVersion(),
                group.members().stream()
                    .map(
                        member ->
                            new ModelGroupMemberExecution(
                                member.providerType(), member.model(), lowEffort(member.variant())))
                    .toList(),
                group.fallbackStatusCodes(),
                group.cooldownSeconds());
      }
    }
    return new ModelRequestSpec(
        first.providerType(),
        resolved.descriptor(),
        requestVariant,
        plan.outputTokens(),
        List.of(),
        List.of(),
        group,
        plan.inherited().sections(),
        systemSettings.get().storageMedia().imageTier());
  }

  private static ModelSelection lastAssistantModelSelection(EntryPath path) {
    List<Entry> entries = path.entries();
    for (int index = entries.size() - 1; index >= 0; index--) {
      EntryPayload payload = entries.get(index).payload();
      if (payload instanceof MessagePayload message
          && message.message().role() == AgentMessageRole.ASSISTANT
          && message.assistantMetadata() != null
          && message.assistantMetadata().model() != null) {
        return message.assistantMetadata().model();
      }
    }
    return null;
  }

  private static ModelVariant lowEffort(ModelVariant variant) {
    return new ModelVariant(
        variant.id(), "low", variant.promptCacheRetention(), variant.protocolOptions());
  }

  private static TurnStartPayload openStart(EntryPath path) {
    Entry open = path.openTurnStart().orElse(null);
    if (open == null || !(open.payload() instanceof TurnStartPayload start)) {
      throw TurnRejection.of("open turn start is unavailable");
    }
    return start;
  }

  private static CompactionStartPayload compactionStart(EntryPath path) {
    Entry open = path.openCompactionStart().orElse(null);
    if (open == null || !(open.payload() instanceof CompactionStartPayload start)) {
      throw TurnRejection.of("open COMPACTION_START is unavailable");
    }
    return start;
  }

  private static TurnIdentity requiredIdentity(EntryPath path) {
    TurnStartPayload start = openStart(path);
    if (start.identity() == null
        || !BuiltinExecution.DRIVER.equals(start.identity().agent().driverId())) {
      throw TurnRejection.of("Builtin Agent identity is unavailable for this turn");
    }
    return start.identity();
  }

  private static Result rejected(String message) {
    return new TurnResolver.Rejected(
        new AssistantError(
            REJECTION_CODE,
            message == null || message.isBlank() ? "turn planning rejected" : message));
  }
}
