package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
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
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore.Binding;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.spi.driver.DriverApplied;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCapabilities;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCapabilities.ManualCompaction;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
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
import java.util.TreeMap;
import java.util.UUID;

/** Freezes the accepted Catalog snapshot and installs one environment-affine Work per turn. */
public final class LocalAgentDriver implements AgentDriver {
  public static final String ID = "local";
  private static final ObjectMapper JSON = new ObjectMapper();

  private final LocalTurnWorker worker;

  @Override
  public Optional<DriverExecution> liveExecution(DriverStorage storage, ThreadState thread) {
    if (thread.executionControl().isStopped()) {
      return Optional.empty();
    }
    return storage.privateStorage(LocalTurnStore.class).openTurns(thread.id()).stream()
        .filter(turn -> !JSON.readTree(turn.journal()).path("stop").asBoolean(false))
        .findFirst()
        .map(
            turn -> {
              var journal = JSON.readTree(turn.journal());
              var checkpoint = checkpoint(journal);
              return new DriverExecution(
                  turn.id(),
                  turn.startEntryId(),
                  checkpoint.waiting(),
                  LocalStepView.jobs(checkpoint, journal));
            });
  }

  @Override
  public DriverWorkRequest cancelJob(ThreadState thread, String jobId, DriverCommit commit) {
    var local = commit.privateStorage(LocalTurnStore.class);
    var candidate = local.openTurns(thread.id()).stream().findFirst().orElse(null);
    if (candidate == null || thread.executionControl().isStopped()) {
      return null;
    }
    var turn = local.lock(candidate.id()).orElseThrow();
    var journal = (ObjectNode) JSON.readTree(turn.journal());
    var job =
        LocalStepView.from(checkpoint(journal)).jobs().stream()
            .filter(j -> j.jobId().equals(jobId))
            .findFirst()
            .orElse(null);
    if (job == null || journal.path("stop").asBoolean(false)) {
      return null;
    }
    var stops = journal.withObjectProperty("jobStops");
    if (!stops.has(jobId)) {
      if (!journal.path("sessionCapabilities").path("stopJob").asBoolean(false)
          || !job.stoppable()) {
        throw DomainException.conflict(
            "JOB_STOP_UNSUPPORTED", "This runtime cannot stop the selected Job");
      }
      stops.put(jobId, "PENDING");
      local.journal(turn.id(), journal.toString());
      DriverCommits.transactionOf(commit).threads().update(thread.touchVersion(commit.now()));
    }
    return new DriverWorkRequest(
        new WorkTarget(LocalTurnWorker.TYPE, turn.id()), EnvironmentId.of(turn.environmentId()));
  }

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
    boolean hasSkills = !parameters.path("agent").path("skills").isEmpty();
    String appendSystemPrompt = appendSystemPrompt(parameters);
    if (LocalRuntimeIds.NO_SKILLS.contains(settings.runtime())
        && (hasSkills || !appendSystemPrompt.isEmpty())) {
      return rejected("The selected Local runtime does not support platform skills.");
    }
    if (hasSkills && !hasFrozenAppendPrompt(parameters)) {
      return rejected("The Local turn has no frozen platform skills prompt.");
    }
    if (start.reason() == TurnStartReason.COMPACTION) {
      if (!hasRuntimeVersion(identity)
          || !LocalRuntimeEvidence.from(identity.agent()).compact(null)
          || !canResume(
              previous, binding(thread, identity, runInputHead(path, anchor.id()), null))) {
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
              LocalRuntimeIds.NO_SKILLS.contains(settings.runtime())
                  ? ""
                  : mergePrompt(reminder(identity), appendSystemPrompt),
              List.of(),
              true);
      return new Accepted(thread.sessionId(), placement.environmentId(), plan, null);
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
    var next = binding(thread, identity, runInputHead(path, anchor.id()), null);
    boolean reuse = hasRuntimeVersion(identity) && canResume(previous, next);
    String nativeSessionId = reuse ? previous.nativeSessionId() : null;
    var plan =
        new LocalTurnPlan(
            settings.runtime(),
            settings.model(),
            settings.effort(),
            settings.nativeAgent(),
            settings.launchArgs(),
            placement.cwd(),
            nativeSessionId,
            LocalRuntimeIds.NO_SKILLS.contains(settings.runtime())
                ? "<system-reminder>\n" + reminder + "\n</system-reminder>"
                : "",
            LocalRuntimeIds.NO_SKILLS.contains(settings.runtime())
                ? ""
                : mergePrompt(reminder, appendSystemPrompt),
            inputs,
            false);
    if (inputAndContextSize(plan) > 256 * 1024) {
      return rejected("The frozen Local turn exceeds the Daemon request limit.");
    }
    var sections = new TreeMap<String, String>();
    sections.put("platform", reminder);
    if (!appendSystemPrompt.isBlank()) {
      sections.put("4-skills", appendSystemPrompt);
    }
    return new Accepted(
        thread.sessionId(),
        placement.environmentId(),
        plan,
        reuse ? null : new SystemPayload(sections, List.of(), List.of(), true));
  }

  /** Head preceding this run's first step, excluding trailing control entries. */
  public static UUID runInputHead(EntryPath path, UUID startEntryId) {
    for (int index = 1; index < path.entries().size(); index++) {
      if (path.entries().get(index).id().equals(startEntryId)) {
        int end = index;
        if (path.entries().get(end - 1).payload() instanceof SystemPayload) {
          end--;
        }
        return EntryCurrentState.from(new EntryPath(path.entries().subList(0, end)))
            .headIgnoringTrailingControlEntries()
            .id();
      }
    }
    throw new IllegalArgumentException("run start is not in history");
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
                .add(Sha256.hex(mergePrompt(reminder(identity), appendSystemPrompt)))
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
        nativeId);
  }

  private static String mergePrompt(String platform, String skills) {
    return skills.isBlank() ? platform : platform + "\n\n" + skills;
  }

  private static String reminder(TurnIdentity identity) {
    var text = JSON.readTree(identity.agent().effectiveParameters()).path("localPlatformPrompt");
    return text.isString() ? text.asString() : "";
  }

  private static String appendSystemPrompt(TurnIdentity identity) {
    return appendSystemPrompt(JSON.readTree(identity.agent().effectiveParameters()));
  }

  private static String appendSystemPrompt(JsonNode parameters) {
    var text = parameters.path("localSkillsPrompt");
    return text.isString() ? text.asString() : "";
  }

  private static boolean hasFrozenAppendPrompt(JsonNode parameters) {
    return parameters.path("localSkillsPrompt").isString();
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
    if (!LocalRuntimeIds.ALL.contains(runtime)
        || (!nativeAgent.isEmpty() && !runtime.equals("claude"))
        || (!args.isEmpty() && LocalRuntimeIds.NO_LAUNCH_ARGS.contains(runtime))) {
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
      var node = JSON.readTree(storedPlan);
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
    var turns = storage.privateStorage(LocalTurnStore.class);
    var runs = turns.openTurns(thread.id());
    if (lock) {
      // WAITING has no open history step, but Stop still mutates the live native run.
      runs = runs.stream().map(run -> turns.lock(run.id()).orElseThrow()).toList();
    }
    Entry anchor = state.openTurnStartEntry();
    if (anchor == null
        || !(anchor.payload() instanceof TurnStartPayload start)
        || !thread.id().equals(start.ownerThreadId())) {
      return new State(null);
    }
    for (var run : runs) {
      var journal = JSON.readTree(run.journal());
      var checkpoint = checkpoint(journal);
      if (checkpoint.ended() || checkpoint.openStep() == null || journal.path("stop").asBoolean()) {
        continue;
      }
      var view = LocalStepView.from(checkpoint);
      var contents = new ArrayList<AgentMessageContent>();
      var tools = new ArrayList<GenerationProjection.ActiveTool>();
      for (var content : view.contents()) {
        if (content instanceof LocalStepView.Text text) {
          contents.add(new TextMessageContent(text.text()));
        } else if (content instanceof LocalStepView.Thinking thinking) {
          contents.add(new ThinkingMessageContent(thinking.text()));
        } else if (content instanceof LocalStepView.Tool tool) {
          contents.add(
              new ToolCallMessageContent(
                  tool.callId(),
                  tool.toolName(),
                  tool.rendererKey(),
                  tool.argumentsJson(),
                  tool.historyAction()));
          tools.add(
              new GenerationProjection.ActiveTool(
                  tool.callId(),
                  tool.toolName(),
                  tool.rendererKey(),
                  tool.argumentsJson(),
                  tool.status(),
                  tool.resultText(),
                  tool.detailsJson()));
        }
      }
      return new State(
          new GenerationProjection(
              run.id(),
              anchor.id(),
              thread.headEntryId(),
              GenerationStatus.RUNNING,
              1,
              journal.path("outputSequence").asLong(0),
              contents,
              null,
              null,
              anchor.createdAt(),
              thread.updatedAt(),
              List.of(),
              tools));
    }
    return new State(null);
  }

  private static LocalStepCheckpoint checkpoint(JsonNode journal) {
    return journal.has("checkpoint")
        ? LocalStepCheckpoint.fromJson(journal.path("checkpoint").asString())
        : LocalStepCheckpoint.initial();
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
    var tx = DriverCommits.transactionOf(commit);
    var local = commit.privateStorage(LocalTurnStore.class);
    local.unbind(thread.id());
    for (var run : local.openTurns(thread.id())) {
      var journal = (ObjectNode) JSON.readTree(run.journal());
      if (journal.path("stop").asBoolean()) {
        continue;
      }
      var checkpoint = checkpoint(journal);
      var first = (TurnStartPayload) tx.entries().find(run.startEntryId()).orElseThrow().payload();
      var projector =
          new LocalStepProjector(
              run.id(), LocalRuntimeEvidence.from(first.identity().agent()).runtime());
      checkpoint =
          projector.includePendingInputs(
              checkpoint,
              LocalStepProjector.pendingInputs(journal, tx.commands().listQueued(thread.id())));
      var projection =
          projector.terminate(checkpoint, new LocalStepFrame.Outcome("aborted", null, null));
      var current = tx.threads().find(thread.id()).orElseThrow();
      new LocalHistoryWriter()
          .write(
              tx,
              run,
              current,
              projection.actions(),
              request ->
                  tx.commands()
                      .find(thread.id(), Long.parseLong(request.substring("steer:".length())))
                      .orElseThrow(),
              stopRequestId,
              reason);
      journal.put("checkpoint", projection.checkpoint().toJson());
      journal.remove("jobStops");
      journal.remove("jobStopAttempts");
      journal.put("waiting", false);
      journal.put("stop", true);
      journal.remove("question");
      local.journal(run.id(), journal.toString());
    }
    return new DriverStopResult(null, List.of());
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
    long size = utf8Size(plan.freshSessionPrefix()) + utf8Size(plan.appendSystemPrompt());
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

  private record Accepted(
      UUID sessionId, UUID environmentId, LocalTurnPlan plan, SystemPayload systemChange)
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
    public ExecutionSelection executedSelection() {
      return null;
    }

    @Override
    public List<DriverWorkRequest> install(
        DriverCommit commit, UUID threadId, UUID turnStartEntryId, UUID requestHeadEntryId) {
      UUID runId = commit.nextId();
      String frozen = JSON.valueToTree(plan).toString();
      commit
          .privateStorage(LocalTurnStore.class)
          .insert(
              new LocalTurnStore.Turn(
                  runId,
                  sessionId,
                  threadId,
                  turnStartEntryId,
                  environmentId,
                  frozen,
                  "{}",
                  null,
                  null,
                  false,
                  null,
                  0,
                  null,
                  null,
                  null,
                  null));
      return List.of(
          new DriverWorkRequest(
              new WorkTarget(LocalTurnWorker.TYPE, runId), EnvironmentId.of(environmentId)));
    }
  }
}
