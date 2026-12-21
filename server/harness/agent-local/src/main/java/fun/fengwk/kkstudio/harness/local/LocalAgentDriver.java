package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability.DisabledReason;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnCapabilities;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore.Binding;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.spi.driver.DriverApplied;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCapabilities;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCapabilities.ManualCompaction;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStopResult;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.driver.DriverWork;
import fun.fengwk.kkstudio.harness.spi.driver.DriverWorkRequest;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Freezes the accepted Catalog snapshot and installs one environment-affine Work per turn. */
public final class LocalAgentDriver implements AgentDriver {
  public static final String ID = "local";
  private static final Set<String> RUNTIMES = Set.copyOf(LocalRuntimeIds.ALL);
  private static final Set<String> NO_LAUNCH_ARGS_RUNTIMES = Set.of("pi", "dsh", "bottega");
  private static final Set<String> NO_SKILL_RUNTIMES = Set.of("codebuddy", "devin");
  private static final ObjectMapper JSON = new ObjectMapper();

  private final LocalTurnWorker worker;

  public LocalAgentDriver(LocalTurnWorker worker) {
    this.worker = Objects.requireNonNull(worker, "worker");
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public DriverCapabilities capabilities() {
    return new DriverCapabilities(true, ManualCompaction.IDLE_NATIVE);
  }

  @Override
  public List<DriverWork> works() {
    return List.of(new DriverWork(LocalTurnWorker.TYPE, worker));
  }

  @Override
  public void validateSettings(String settingsJson) {
    settings(settingsJson);
  }

  /** Whether a runtime can receive platform skills through appendSystemPrompt. */
  public static boolean supportsPlatformSkills(String runtime) {
    return !NO_SKILL_RUNTIMES.contains(runtime);
  }

  @Override
  public ManualCompactionAvailability nativeCompactionAvailability(
      CompactThreadCommand.Idle target, ThreadState thread, EntryPath path, DriverStorage storage) {
    for (Entry entry : path.entries().reversed()) {
      if (!(entry.payload() instanceof TurnStartPayload start)) {
        continue;
      }
      if (!thread.id().equals(start.ownerThreadId())) {
        return ManualCompactionAvailability.disabled(DisabledReason.OWNERSHIP_BARRIER);
      }
      if (start.reason() != TurnStartReason.INPUT
          && start.reason() != TurnStartReason.CONTINUATION) {
        continue;
      }
      var prior = start.identity();
      if (prior == null || !ID.equals(prior.agent().driverId())) {
        break;
      }
      if (!hasRuntimeVersion(prior)) {
        continue;
      }
      if (!LocalRuntimeEvidence.from(prior.agent()).compact(null)) {
        return ManualCompactionAvailability.disabled(DisabledReason.EXECUTION_UNSUPPORTED);
      }
      if (prior.placement() != null
          && prior.placement().equals(target.placement())
          && prior.actorId().equals(target.actorId())
          && prior.agent().agentId().equals(target.agent().agentId())
          && prior.agent().ownerId().equals(target.agent().ownerId())
          && prior.agent().version().equals(target.agent().version())
          && prior.agent().settings().execution().equals(target.agent().settings().execution())
          && canResume(
              storage.privateStorage(LocalTurnStore.class).binding(thread.id()).orElse(null),
              binding(thread, prior, thread.headEntryId(), null))) {
        return ManualCompactionAvailability.enabled();
      }
      break;
    }
    return ManualCompactionAvailability.disabled(DisabledReason.NO_RESOLVED_CONTEXT);
  }

  @Override
  public TurnResolution resolveTurn(
      UUID rootSessionId, ThreadState thread, EntryPath path, CompactionPreparation preparation) {
    return plan(thread, path, null);
  }

  @Override
  public TurnResolution resolveTurn(
      UUID rootSessionId,
      ThreadState thread,
      EntryPath path,
      CompactionPreparation preparation,
      DriverStorage storage) {
    return plan(
        thread,
        path,
        storage.privateStorage(LocalTurnStore.class).binding(thread.id()).orElse(null));
  }

  private static TurnResolution plan(ThreadState thread, EntryPath path, Binding previous) {
    var anchor = path.openTurnStart().orElseThrow();
    var start = (TurnStartPayload) anchor.payload();
    var identity = start.identity();
    if (identity == null
        || !ID.equals(identity.agent().driverId())
        || identity.placement() == null
        || identity.placement().cwd().isBlank()) {
      return rejected("A Local turn requires a frozen Agent and Environment placement.");
    }
    var placement = identity.placement();
    var parameters = JSON.readTree(identity.agent().effectiveParameters());
    String boundEnvironment = parameters.path("agent").path("environmentId").asString("");
    if (!placement.environmentId().toString().equals(boundEnvironment)) {
      return rejected("The Local Agent is bound to another Environment.");
    }
    var settings = settings(identity.agent().settings().execution().settingsJson());
    List<String> skills = skillNames(parameters);
    String appendSystemPrompt = appendSystemPrompt(parameters);
    if (!supportsPlatformSkills(settings.runtime())
        && (!skills.isEmpty() || !appendSystemPrompt.isEmpty())) {
      return rejected("The selected Local runtime does not support platform skills.");
    }
    if (!skills.isEmpty() && !hasFrozenAppendPrompt(parameters)) {
      return rejected("The Local turn has no frozen platform skills prompt.");
    }
    if (start.reason() == TurnStartReason.COMPACTION) {
      if (!hasRuntimeVersion(identity)
          || !LocalRuntimeEvidence.from(identity.agent()).compact(null)
          || !canResume(
              previous, binding(thread, identity, identity.acceptedHeadEntryId(), null))) {
        return rejected("Local compaction requires a supported, reusable native session.");
      }
      var plan =
          new LocalTurnPlan(
              settings.runtime(),
              settings.model(),
              settings.effort(),
              settings.nativeAgent(),
              settings.launchArgs(),
              placement.cwd(),
              previous.nativeSessionId(),
              "",
              "",
              appendSystemPrompt,
              List.of(),
              true);
      return new Accepted(thread.sessionId(), identity.turnId(), placement.environmentId(), plan);
    }
    List<LocalTurnPlan.Input> inputs = new ArrayList<>();
    boolean hasUsableInput = false;
    boolean inTurn = false;
    for (Entry entry : path.entries()) {
      if (entry.id().equals(anchor.id())) {
        inTurn = true;
      } else if (inTurn
          && entry.payload() instanceof MessagePayload message
          && message.message().role() == AgentMessageRole.USER) {
        for (AgentMessageContent content : message.message().contents()) {
          LocalTurnPlan.Input input = LocalTurnPlan.input(content);
          if (input == null) {
            return rejected(
                "Local input requires text, a Temp reference, or a Resource reference.");
          }
          inputs.add(input);
          if (input.type() != LocalTurnPlan.InputType.TEXT || !input.value().isBlank()) {
            hasUsableInput = true;
          }
        }
      }
    }
    if (!hasUsableInput) {
      return rejected("A Local turn requires an input message.");
    }
    String reminder = reminder(identity);
    if (reminder.isBlank()) {
      return rejected("The Local turn has no frozen system reminder.");
    }
    var next = binding(thread, identity, identity.acceptedHeadEntryId(), null);
    boolean reuse = hasRuntimeVersion(identity) && canResume(previous, next);
    String nativeSessionId = reuse ? previous.nativeSessionId() : null;
    String freshSessionContext = reuse ? reminder : null;
    String injectedContext =
        !reuse || !next.contextHash().equals(previous.contextHash()) ? reminder : null;
    var plan =
        new LocalTurnPlan(
            settings.runtime(),
            settings.model(),
            settings.effort(),
            settings.nativeAgent(),
            settings.launchArgs(),
            placement.cwd(),
            nativeSessionId,
            injectedContext,
            freshSessionContext,
            appendSystemPrompt,
            inputs,
            false);
    if (inputAndContextSize(plan) > 256 * 1024) {
      return rejected("The frozen Local turn exceeds the Daemon request limit.");
    }
    return new Accepted(thread.sessionId(), identity.turnId(), placement.environmentId(), plan);
  }

  private static boolean canResume(Binding previous, Binding next) {
    return previous != null
        && previous.nativeSessionId() != null
        && !previous.nativeSessionId().isBlank()
        && matches(previous, next);
  }

  static boolean matches(Binding previous, Binding next) {
    return previous.threadId().equals(next.threadId())
        && previous.sessionId().equals(next.sessionId())
        && previous.actorId().equals(next.actorId())
        && previous.agentId().equals(next.agentId())
        && previous.environmentId().equals(next.environmentId())
        && previous.cwd().equals(next.cwd())
        && previous.runtime().equals(next.runtime())
        && previous.fingerprint().equals(next.fingerprint())
        && previous.head().equals(next.head());
  }

  private static boolean hasRuntimeVersion(TurnIdentity identity) {
    return !runtimeVersion(identity).isBlank();
  }

  private static String runtimeVersion(TurnIdentity identity) {
    return JSON.readTree(identity.agent().effectiveParameters())
        .path("localRuntimeVersion")
        .asString("");
  }

  public static Binding binding(
      ThreadState thread, TurnIdentity identity, UUID head, String nativeId) {
    var agent = identity.agent();
    var execution = agent.settings().execution();
    var placement = identity.placement();
    String appendSystemPrompt = appendSystemPrompt(identity);

    String fingerprint =
        Sha256.hex(
            JSON.createArrayNode()
                .add(agent.version())
                .add(execution.settingsJson())
                .add(runtimeVersion(identity))
                .add(Sha256.hex(appendSystemPrompt))
                .toString());
    return new Binding(
        thread.id(),
        thread.sessionId(),
        identity.actorId(),
        agent.agentId(),
        placement.environmentId(),
        placement.cwd(),
        settings(execution.settingsJson()).runtime(),
        fingerprint,
        head,
        nativeId,
        Sha256.hex(reminder(identity)));
  }

  private static String reminder(TurnIdentity identity) {
    var text = JSON.readTree(identity.agent().effectiveParameters()).path("localSystemReminder");
    return text.isString() ? text.asString() : "";
  }

  private static String appendSystemPrompt(TurnIdentity identity) {
    return appendSystemPrompt(JSON.readTree(identity.agent().effectiveParameters()));
  }

  private static String appendSystemPrompt(JsonNode parameters) {
    var text = parameters.path("localAppendSystemPrompt");
    return text.isString() ? text.asString() : "";
  }

  private static boolean hasFrozenAppendPrompt(JsonNode parameters) {
    return parameters.path("localAppendSystemPrompt").isString();
  }

  private static List<String> skillNames(JsonNode parameters) {
    var skills = parameters.path("agent").path("skills");
    if (!skills.isArray()) {
      return List.of();
    }
    List<String> names = new ArrayList<>();
    for (var skill : skills) {
      if (skill.isString()) {
        names.add(skill.asString());
      }
    }
    return List.copyOf(names);
  }

  private static TurnResolution.Rejected rejected(String message) {
    return new TurnResolution.Rejected(new AssistantError("LOCAL_PLAN_REJECTED", message));
  }

  private static Settings settings(String json) {
    JsonNode node = JSON.readTree(json);
    if (!node.isObject()) {
      throw new IllegalArgumentException("Local Agent settings must be an object");
    }
    String runtime = text(node, "runtime");
    String nativeAgent = text(node, "nativeAgent");
    List<String> args = new ArrayList<>();
    var launchArgs = node.get("launchArgs");
    if (launchArgs != null && !launchArgs.isNull()) {
      if (!launchArgs.isArray()) {
        throw new IllegalArgumentException("launchArgs must be an array");
      }
      for (var arg : launchArgs) {
        if (!arg.isString() || arg.asString().indexOf(0) >= 0) {
          throw new IllegalArgumentException("launchArgs must contain valid command arguments");
        }
        args.add(arg.asString());
      }
    }
    if (!RUNTIMES.contains(runtime)
        || (!nativeAgent.isEmpty() && !runtime.equals("claude"))
        || (!args.isEmpty() && NO_LAUNCH_ARGS_RUNTIMES.contains(runtime))) {
      throw new IllegalArgumentException("Unsupported Local Agent runtime or options");
    }
    return new Settings(runtime, text(node, "model"), text(node, "effort"), nativeAgent, args);
  }

  private static String text(JsonNode node, String field) {
    var value = node.get(field);
    if (value == null || value.isNull()) {
      return "";
    }
    if (!value.isString() || value.asString().indexOf(0) >= 0) {
      throw new IllegalArgumentException(field + " must be a string");
    }
    return value.asString();
  }

  public static LocalTurnPlan decodePlan(String storedPlan) {
    try {
      var node = JSON.readTree(storedPlan).required("plan");
      if (!node.isObject()) {
        throw new IllegalArgumentException("Invalid frozen Local turn plan");
      }
      return JSON.treeToValue(node, LocalTurnPlan.class);
    } catch (RuntimeException malformed) {
      throw new IllegalStateException("Invalid frozen Local turn plan", malformed);
    }
  }

  @Override
  public LockedDriverState readState(
      DriverStorage storage, ThreadState thread, EntryCurrentState state) {
    return state(storage, thread, state, false);
  }

  @Override
  public LockedDriverState lockState(
      DriverStorage storage, ThreadState thread, EntryCurrentState state) {
    return state(storage, thread, state, true);
  }

  private static LockedDriverState state(
      DriverStorage storage, ThreadState thread, EntryCurrentState state, boolean lock) {
    Entry anchor = state.openTurnStartEntry();
    if (anchor != null
        && anchor.payload() instanceof TurnStartPayload start
        && thread.id().equals(start.ownerThreadId())
        && start.identity() != null) {
      var turns = storage.privateStorage(LocalTurnStore.class);
      UUID id = start.identity().turnId();
      var turn = lock ? turns.lock(id) : turns.find(id);
      if (turn.isPresent() && turn.get().endEntryId() == null) {
        var journal = JSON.readTree(turn.get().frozenPlan()).path("journal");
        return new State(
            new GenerationProjection(
                id,
                anchor.id(),
                thread.headEntryId(),
                GenerationStatus.RUNNING,
                1,
                journal.path("outputSequence").asLong(0),
                LocalTurnProjection.outputContents(journal.path("projection").asString(null)),
                null,
                null,
                anchor.createdAt(),
                thread.updatedAt(),
                List.of()));
      }
    }
    return new State(null);
  }

  @Override
  public boolean allowsQueuedInputHarvest(
      DriverStorage storage, ThreadState thread, EntryPath path) {
    var turns = storage.privateStorage(LocalTurnStore.class);
    return !turns.hasOpenTurn(thread.id());
  }

  @Override
  public DriverApplied applyResponse(
      ThreadState thread, EntryPath path, LockedDriverState state, DriverCommit commit) {
    throw new IllegalStateException("Local responses are committed by LOCAL_TURN Work");
  }

  @Override
  public void completeToolBatch(
      ThreadState thread,
      EntryPath path,
      LockedDriverState state,
      List<ToolInvocation> siblings,
      DriverCommit commit) {}

  @Override
  public DriverStopResult stop(
      ThreadState thread,
      EntryPath path,
      LockedDriverState state,
      DriverCommit commit,
      UUID stopRequestId,
      TurnEndReason reason) {
    // Runtime materializes the logical Stop. Do not declare this Work for deletion on Stop:
    // the daemon scope remains attached until there is independent exit evidence.
    var local = commit.privateStorage(LocalTurnStore.class);
    local.unbind(thread.id());
    if (state.activity() != DriverActivity.ACTIVE) {
      return new DriverStopResult(null, List.of());
    }
    var turn = local.find(state.generationId()).orElseThrow();
    var root = JSON.readTree(turn.frozenPlan());
    var journal = root.has("journal") ? (ObjectNode) root.get("journal") : JSON.createObjectNode();
    journal.put("stop", true);
    journal.remove("question");
    local.journal(turn.id(), journal.toString());
    UUID barrier = commit.nextId();
    commit.insertEntry(
        new Entry(
            barrier,
            thread.sessionId(),
            path.head().id(),
            new AssistantErrorPayload(
                new AssistantError(
                    AssistantError.CANCELLED_CODE,
                    reason == TurnEndReason.ACCESS_REVOKED
                        ? "Access revoked"
                        : "The Local turn was stopped."),
                null),
            commit.now()));
    return new DriverStopResult(barrier, List.of());
  }

  @Override
  public void completeStop(ThreadState thread, DriverCommit commit) {
    var local = commit.privateStorage(LocalTurnStore.class);
    for (var turn : local.openTurns(thread.id())) {
      if (JSON.readTree(turn.frozenPlan()).path("journal").path("stop").asBoolean()) {
        local.end(turn.id(), thread.headEntryId(), "CANCELLED");
      }
    }
  }

  @Override
  public List<WorkTarget> lockThreadStateForDeletion(DriverStorage storage, List<UUID> threadIds) {
    var turns = storage.privateStorage(LocalTurnStore.class);
    return threadIds.stream()
        .flatMap(threadId -> turns.forThread(threadId).stream())
        .map(LocalTurnStore.Turn::id)
        .sorted(UuidOrder.COMPARATOR)
        .map(turns::lock)
        .map(Optional::orElseThrow)
        .map(turn -> new WorkTarget(LocalTurnWorker.TYPE, turn.id()))
        .toList();
  }

  @Override
  public void deleteLockedThreadState(
      DriverStorage storage, List<UUID> threadIds, List<WorkTarget> lockedWorkTargets) {
    threadIds.forEach(storage.privateStorage(LocalTurnStore.class)::deleteThread);
  }

  private static long inputAndContextSize(LocalTurnPlan plan) {
    long size =
        utf8Size(plan.injectedContext())
            + utf8Size(plan.freshSessionContext())
            + utf8Size(plan.appendSystemPrompt());
    for (LocalTurnPlan.Input input : plan.inputs()) {
      size += utf8Size(input.value());
    }
    return size;
  }

  private static int utf8Size(String value) {
    return value.getBytes(StandardCharsets.UTF_8).length;
  }

  private record Settings(
      String runtime, String model, String effort, String nativeAgent, List<String> launchArgs) {}

  private record State(GenerationProjection projection) implements LockedDriverState {
    @Override
    public DriverActivity activity() {
      return projection == null ? DriverActivity.NONE : DriverActivity.ACTIVE;
    }

    @Override
    public UUID generationId() {
      return projection == null ? null : projection.generationId();
    }

    @Override
    public UUID requestHeadEntryId() {
      return projection == null ? null : projection.requestHeadEntryId();
    }

    @Override
    public UUID resultEntryId() {
      return null;
    }
  }

  private record Accepted(UUID sessionId, UUID turnId, UUID environmentId, LocalTurnPlan plan)
      implements TurnResolution.Accepted {
    @Override
    public Integer contextWindow() {
      return null;
    }

    @Override
    public Integer maxOutputTokens() {
      return null;
    }

    @Override
    public TurnCapabilities capabilities() {
      // Local 的原生工具不使用 Studio 的图片缩放策略。
      return new TurnCapabilities(List.of(), TurnMediaCapabilities.NONE, ImageInputTier.P1080);
    }

    @Override
    public SystemPayload systemChange() {
      return null;
    }

    @Override
    public String injectedContext() {
      return plan.injectedContext().isEmpty() ? null : plan.injectedContext();
    }

    @Override
    public ExecutionSelection executedSelection() {
      return null;
    }

    @Override
    public List<DriverWorkRequest> install(
        DriverCommit commit, UUID threadId, UUID turnStartEntryId, UUID requestHeadEntryId) {
      String frozen = JSON.createObjectNode().set("plan", JSON.valueToTree(plan)).toString();
      commit
          .privateStorage(LocalTurnStore.class)
          .insert(
              new LocalTurnStore.Turn(
                  turnId,
                  sessionId,
                  threadId,
                  turnStartEntryId,
                  environmentId,
                  frozen,
                  null,
                  null,
                  false,
                  null,
                  0,
                  null,
                  null,
                  null));
      return List.of(
          new DriverWorkRequest(
              new WorkTarget(LocalTurnWorker.TYPE, turnId), EnvironmentId.of(environmentId)));
    }
  }
}
