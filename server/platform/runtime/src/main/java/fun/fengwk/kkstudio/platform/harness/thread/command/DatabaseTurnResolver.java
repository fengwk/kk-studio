package fun.fengwk.kkstudio.platform.harness.thread.command;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SystemContext;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.compaction.RequestTokenEstimator;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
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

  public DatabaseTurnResolver(
      AgentRuntimeReader agentRuntimeReader,
      AgentAccessQuery access,
      ModelRuntimeConfigParser modelConfigParser,
      ModelGroupConfigCodec groupConfigCodec,
      Map<ProviderType, ProviderFactory> providerFactories,
      CompactionConfigProvider compactionConfigProvider,
      DatabaseAgentTurnContextResolver contextResolver,
      RequestTokenEstimator requestTokenEstimator,
      SystemSettingsSnapshot systemSettings) {
    this.agentRuntimeReader = Objects.requireNonNull(agentRuntimeReader, "agentRuntimeReader");
    this.selectionResolver =
        new TurnModelSelectionResolver(
            modelConfigParser, groupConfigCodec, providerFactories, access);
    this.compactionConfigProvider =
        Objects.requireNonNull(compactionConfigProvider, "compactionConfigProvider");
    this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver");
    this.requestTokenEstimator =
        Objects.requireNonNull(requestTokenEstimator, "requestTokenEstimator");
    this.systemSettings = Objects.requireNonNull(systemSettings, "systemSettings");
  }

  @Override
  public Result resolve(
      UUID threadId,
      UUID rootSessionId,
      EntryPath path,
      CompactionPreparation compactionPreparation,
      String preparationJson) {
    Objects.requireNonNull(path, "path");
    try {
      if (compactionPreparation != null) {
        return resolveCompaction(path);
      }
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
      return new TurnResolver.Resolved(request.spec());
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
      ModelRequestSpec spec,
      long estimatedInputTokens,
      long conversationMaxOutputTokens,
      int conversationContextWindow) {}

  private AgentRuntime currentAgent(EntryPath path, TurnIdentity identity) {
    TurnStartPayload start = openStart(path);
    BranchSettings settings = start.settings();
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
    EntryPath requestPath = VisibleHistory.forExecution(path, resolved.group() != null);
    AgentTurnContext context =
        contextResolver.resolve(
            threadId, rootSessionId, requestPath, identity, runtime, preparationJson);
    for (MemberRuntime member : resolved.members()) {
      if (!context.toolBindings().isEmpty() && !member.parsed().tools()) {
        throw TurnRejection.of("model does not support tools: " + member.modelName());
      }
      requireReasoningSupport(member);
    }
    String systemInstruction = context.systemInstruction();
    int contextWindow = resolved.contextWindow();
    List<String> requestSystemMessages =
        TurnSystemMessageProjector.project(
            requestPath, context, first.providerType(), resolved.descriptor());
    long estimatedInputTokens =
        requestTokenEstimator.estimateRequestTokens(requestPath, requestSystemMessages);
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
    long conversationMaxOutputTokens =
        resolved.members().stream()
            .mapToLong(member -> member.parsed().maxOutputTokens())
            .min()
            .orElseThrow();
    return new RequestPlan(
        new ModelRequestSpec(
            first.providerType(),
            resolved.descriptor(),
            first.variant(),
            outputTokens,
            systemInstruction,
            context.toolBindings(),
            context.subagentBindings(),
            resolved.group(),
            context.systemSections(),
            systemSettings.get().storageMedia().imageTier()),
        estimatedInputTokens,
        conversationMaxOutputTokens,
        contextWindow);
  }

  private static void requireReasoningSupport(MemberRuntime member) {
    if (member.variant().reasoningEffort() != null && !member.parsed().reasoning()) {
      throw TurnRejection.of("model does not support reasoning: " + member.modelName());
    }
  }

  private Result resolveCompaction(EntryPath path) {
    TurnIdentity identity = requiredIdentity(path);
    AgentRuntime runtime = currentAgent(path, identity);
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
    for (MemberRuntime member : resolved.members()) {
      requireReasoningSupport(member);
    }
    EntryPath requestPath = VisibleHistory.forExecution(path, resolved.group() != null);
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
    MemberRuntime first = resolved.members().getFirst();
    ModelVariant requestVariant = first.variant();
    ModelGroupExecution group = resolved.group();
    if (resolved.descriptor().reasoning() && resolved.descriptor().messageLevelEffort()) {
      requestVariant = lowEffort(requestVariant);
      if (group != null) {
        group =
            new ModelGroupExecution(
                group.groupName(),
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
    return new TurnResolver.Resolved(
        new ModelRequestSpec(
            first.providerType(),
            resolved.descriptor(),
            requestVariant,
            outputTokens,
            systemInstruction,
            List.of(),
            List.of(),
            group,
            inherited.sections(),
            systemSettings.get().storageMedia().imageTier()));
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
