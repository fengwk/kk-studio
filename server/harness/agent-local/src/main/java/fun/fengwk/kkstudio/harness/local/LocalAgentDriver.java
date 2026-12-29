package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability.DisabledReason;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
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
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore.Binding;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.spi.driver.DriverApplied;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStopResult;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.driver.DriverWork;
import fun.fengwk.kkstudio.harness.spi.driver.DriverWorkRequest;
import fun.fengwk.kkstudio.harness.spi.driver.FinalAnswerEntry;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.ManualCompaction;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
    return liveFromExecutions(
        storage.privateStorage(LocalExecutionStore.class).openExecutions(thread.id()));
  }

  @Override
  public Map<Long, DriverExecution> liveExecutions(
      DriverStorage storage, List<ThreadState> threads) {
    List<Long> ids = threads.stream().map(ThreadState::id).toList();
    if (ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, List<LocalExecutionStore.Execution>> byThread = new HashMap<>();
    for (var turn : storage.privateStorage(LocalExecutionStore.class).openExecutionsBatch(ids)) {
      byThread.computeIfAbsent(turn.threadId(), key -> new ArrayList<>()).add(turn);
    }
    Map<Long, DriverExecution> result = new HashMap<>();
    for (ThreadState thread : threads) {
      if (!thread.executionControl().isStopped()) {
        liveFromExecutions(byThread.getOrDefault(thread.id(), List.of()))
            .ifPresent(execution -> result.put(thread.id(), execution));
      }
    }
    return Map.copyOf(result);
  }

  private static Optional<DriverExecution> liveFromExecutions(
      List<LocalExecutionStore.Execution> turns) {
    return turns.stream()
        .filter(turn -> !JSON.readTree(turn.journal()).path("stop").asBoolean(false))
        .findFirst()
        .map(LocalAgentDriver::toDriverExecution);
  }

  private static DriverExecution toDriverExecution(LocalExecutionStore.Execution turn) {
    var journal = JSON.readTree(turn.journal());
    var checkpoint = checkpoint(journal, turn.terminalStatus() != null, turn.nativeSessionId());
    return new DriverExecution(
        turn.id(),
        turn.launchEntryId(),
        checkpoint.waiting(),
        LocalStepView.jobs(checkpoint, journal));
  }

  @Override
  public DriverWorkRequest cancelJob(ThreadState thread, String jobId, DriverCommit commit) {
    var local = commit.privateStorage(LocalExecutionStore.class);
    var candidate = local.openExecutions(thread.id()).stream().findFirst().orElse(null);
    if (candidate == null || thread.executionControl().isStopped()) {
      return null;
    }
    var turn = local.lock(candidate.id()).orElseThrow();
    var journal = (ObjectNode) JSON.readTree(turn.journal());
    var job =
        LocalStepView.from(
                checkpoint(journal, turn.terminalStatus() != null, turn.nativeSessionId()))
            .jobs()
            .stream()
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
  public ManualCompaction manualCompaction() {
    return ManualCompaction.IDLE_NATIVE;
  }

  @Override
  public Set<String> publicSettingFields() {
    return Set.of("model", "effort");
  }

  @Override
  public List<DriverWork> works() {
    return List.of(new DriverWork(LocalTurnWorker.TYPE, worker));
  }

  @Override
  public void handoverWork() {
    worker.close();
  }

  @Override
  public void validateSettings(String settingsJson) {
    var node = JSON.readTree(settingsJson);
    if (!node.isObject()) {
      throw new IllegalArgumentException("Local model override must be an object");
    }
    var fields = node.propertyNames().iterator();
    boolean any = false;
    while (fields.hasNext()) {
      String field = fields.next();
      if (!"model".equals(field) && !"effort".equals(field)) {
        throw new IllegalArgumentException("Unrecognized field in Local model override: " + field);
      }
      var value = node.get(field);
      if (!value.isString() || value.asString().isBlank() || value.asString().indexOf(0) >= 0) {
        throw new IllegalArgumentException(field + " must be a nonblank string");
      }
      any = true;
    }
    if (!any) {
      throw new IllegalArgumentException("Local model override must include model or effort");
    }
  }

  @Override
  public ManualCompactionAvailability nativeCompactionAvailability(
      CompactThreadCommand.Idle target, ThreadState thread, EntryPath path, DriverStorage storage) {
    Binding previous =
        storage.privateStorage(LocalExecutionStore.class).binding(thread.id()).orElse(null);
    if (previous == null
        || previous.nativeSessionId() == null
        || previous.nativeSessionId().isBlank()
        || previous.head() == null
        || target.placement() == null
        || !target.actorId().equals(previous.actorId())
        || !target.agent().agentId().equals(previous.agentId())
        || !target.placement().environmentId().equals(previous.environmentId())
        || !target.placement().cwd().equals(previous.cwd())
        || !previous.head().equals(path.headIgnoringTrailingControlEntries().id())) {
      return ManualCompactionAvailability.disabled(DisabledReason.NO_RESOLVED_CONTEXT);
    }
    if (!previous.evidence().compact()) {
      return ManualCompactionAvailability.disabled(DisabledReason.EXECUTION_UNSUPPORTED);
    }
    return ManualCompactionAvailability.enabled();
  }

  @Override
  public boolean defersTurnStart(TurnStartReason reason) {
    return reason == TurnStartReason.INPUT;
  }

  @Override
  public TurnResolution resolveTurn(
      Long rootSessionId, ThreadState thread, EntryPath path, String preparationJson) {
    return plan(thread, path, null, preparationJson);
  }

  @Override
  public TurnResolution resolveTurn(
      Long rootSessionId,
      ThreadState thread,
      EntryPath path,
      String preparationJson,
      DriverStorage storage) {
    return plan(
        thread,
        path,
        storage == null ? null : storage.privateStorage(LocalExecutionStore.class),
        preparationJson);
  }

  @Override
  public TurnResolution resolveCompaction(
      Long rootSessionId,
      ThreadState thread,
      EntryPath path,
      String preparationJson,
      DriverStorage storage) {
    var anchor = path.openCompactionStart().orElse(null);
    if (anchor == null
        || !(anchor.payload() instanceof CompactionStartPayload start)
        || start.compaction().mode() != CompactionMode.NATIVE
        || start.identity() == null) {
      return rejected("Local native compaction requires a NATIVE COMPACTION_START.");
    }
    return compactPlan(
        thread,
        path,
        anchor,
        start.settings(),
        start.identity(),
        storage == null ? null : storage.privateStorage(LocalExecutionStore.class),
        preparationJson);
  }

  private static TurnResolution plan(
      ThreadState thread, EntryPath path, LocalExecutionStore local, String preparationJson) {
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
    Binding previous = local == null ? null : local.binding(thread.id()).orElse(null);
    if (preparationJson == null) {
      if (previous == null || !identityMatches(previous, thread, identity)) {
        return rejected("The Local turn has no matching stored preparation.");
      }
      preparationJson = previous.preparation();
    }
    PreparedTurn preparedTurn;
    try {
      preparedTurn = prepareTurn(preparationJson, identity, start.settings().execution());
    } catch (IllegalArgumentException invalid) {
      return rejected(invalid.getMessage());
    }
    LocalPrepared prepared = preparedTurn.prepared();
    Settings settings = preparedTurn.settings();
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
    String reminder = preparedTurn.reminder();
    Long head = runInputHead(path, anchor.id());
    String configHash = configHash(preparationJson, start.settings().execution());
    Binding candidate = binding(thread, identity, preparationJson, configHash, head, null);
    boolean reuse = canResume(previous, candidate);
    Binding installed =
        reuse
            ? candidate.establishSession(previous.head(), previous.nativeSessionId())
            : candidate.clearSession();
    String nativeSessionId = reuse ? previous.nativeSessionId() : null;
    boolean noSkills = LocalRuntimeIds.NO_SKILLS.contains(settings.runtime());
    var plan =
        new LocalTurnPlan(
            settings.runtime(),
            settings.model(),
            settings.effort(),
            settings.nativeAgent(),
            settings.launchArgs(),
            placement.cwd(),
            nativeSessionId,
            noSkills ? "<system-reminder>\n" + reminder + "\n</system-reminder>" : "",
            noSkills ? "" : mergePrompt(reminder, prepared.skillsPrompt()),
            inputs,
            false);
    if (inputAndContextSize(plan) > 256 * 1024) {
      return rejected("The frozen Local turn exceeds the Daemon request limit.");
    }
    var sections = new TreeMap<String, String>();
    sections.put("platform", reminder);
    if (!prepared.skillsPrompt().isBlank()) {
      sections.put("4-skills", prepared.skillsPrompt());
    }
    return new Accepted(
        thread.sessionId(),
        placement.environmentId(),
        plan,
        reuse ? null : new SystemPayload(sections, List.of(), List.of(), true),
        installed);
  }

  private static TurnResolution compactPlan(
      ThreadState thread,
      EntryPath path,
      Entry anchor,
      BranchSettings branchSettings,
      TurnIdentity identity,
      LocalExecutionStore local,
      String preparationJson) {
    if (local == null) {
      return rejected("Local compaction requires a stored thread binding.");
    }
    Binding previous = local.binding(thread.id()).orElse(null);
    if (previous == null
        || previous.nativeSessionId() == null
        || previous.nativeSessionId().isBlank()
        || previous.head() == null
        || !identityMatches(previous, thread, identity)
        || !previous.head().equals(runInputHead(path, anchor.id()))) {
      return rejected("Local compaction requires a supported, reusable native session.");
    }
    if (preparationJson == null) {
      return rejected("Local compaction requires a freshly prepared configuration.");
    }
    PreparedTurn preparedTurn;
    try {
      preparedTurn = prepareTurn(preparationJson, identity, branchSettings.execution());
    } catch (IllegalArgumentException invalid) {
      return rejected(invalid.getMessage());
    }
    LocalPrepared prepared = preparedTurn.prepared();
    Settings settings = preparedTurn.settings();
    String reminder = preparedTurn.reminder();
    String configHash = configHash(preparationJson, branchSettings.execution());
    if (!configHash.equals(previous.configHash())) {
      return rejected("Local compaction configuration changed.");
    }
    LocalRuntimeEvidence evidence =
        LocalRuntimeEvidence.of(
            settings.runtime(), prepared.runtimeVersion(), prepared.capabilities());
    if (!evidence.compact()) {
      return rejected("Local compaction requires a supported, reusable native session.");
    }
    boolean noSkills = LocalRuntimeIds.NO_SKILLS.contains(settings.runtime());
    var plan =
        new LocalTurnPlan(
            settings.runtime(),
            settings.model(),
            settings.effort(),
            settings.nativeAgent(),
            settings.launchArgs(),
            identity.placement().cwd(),
            previous.nativeSessionId(),
            "",
            noSkills ? "" : mergePrompt(reminder, prepared.skillsPrompt()),
            List.of(),
            true);
    if (inputAndContextSize(plan) > 256 * 1024) {
      return rejected("The frozen Local turn exceeds the Daemon request limit.");
    }
    Binding next =
        binding(
            thread,
            identity,
            preparationJson,
            configHash,
            previous.head(),
            previous.nativeSessionId());
    return new Accepted(thread.sessionId(), identity.placement().environmentId(), plan, null, next);
  }

  private record PreparedTurn(LocalPrepared prepared, Settings settings, String reminder) {}

  private static PreparedTurn prepareTurn(
      String preparationJson, TurnIdentity identity, ExecutionSelection override) {
    JsonNode preparation;
    try {
      preparation = JSON.readTree(preparationJson).path("local");
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("The Local turn preparation is invalid.", invalid);
    }
    if (!preparation.isObject()) {
      throw new IllegalArgumentException("The Local turn has no Local preparation.");
    }
    LocalPrepared prepared = parsePreparation(preparation);
    if (!identity.placement().environmentId().toString().equals(prepared.environmentId())) {
      throw new IllegalArgumentException("The Local Agent is bound to another Environment.");
    }
    Settings settings = applyOverride(prepared.settings(), override);
    if (LocalRuntimeIds.NO_SKILLS.contains(settings.runtime())
        && !prepared.skillsPrompt().isBlank()) {
      throw new IllegalArgumentException(
          "The selected Local runtime does not support platform skills.");
    }
    String reminder = prepared.platformPrompt();
    if (reminder.isBlank()) {
      throw new IllegalArgumentException("The Local turn has no frozen system reminder.");
    }
    return new PreparedTurn(prepared, settings, reminder);
  }

  private record LocalPrepared(
      Settings settings,
      String environmentId,
      String runtimeVersion,
      JsonNode capabilities,
      String platformPrompt,
      String skillsPrompt) {}

  private static LocalPrepared parsePreparation(JsonNode local) {
    Settings settings = settings(local.get("settings"));
    String environmentId = text(local, "environmentId");
    String runtimeVersion = text(local, "runtimeVersion");
    JsonNode capabilities = local.get("runtimeCapabilities");
    if (capabilities == null || !capabilities.isObject()) {
      throw new IllegalArgumentException("Local preparation runtimeCapabilities must be an object");
    }
    String platformPrompt = text(local, "platformPrompt");
    String skillsPrompt = text(local, "skillsPrompt");
    if (environmentId.isBlank() || runtimeVersion.isBlank()) {
      throw new IllegalArgumentException("Local preparation is incomplete");
    }
    return new LocalPrepared(
        settings, environmentId, runtimeVersion, capabilities, platformPrompt, skillsPrompt);
  }

  private static Settings applyOverride(Settings base, ExecutionSelection override) {
    if (override == null) {
      return base;
    }
    try {
      JsonNode node = JSON.readTree(override.settingsJson());
      String model = text(node, "model");
      String effort = text(node, "effort");
      return new Settings(
          base.runtime(),
          model.isBlank() ? base.model() : model,
          effort.isBlank() ? base.effort() : effort,
          base.nativeAgent(),
          base.launchArgs());
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("Local model override is invalid", invalid);
    }
  }

  /** Head preceding this run's first step, excluding trailing control entries. */
  public static Long runInputHead(EntryPath path, Long startEntryId) {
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

  private static boolean identityMatches(
      Binding previous, ThreadState thread, TurnIdentity identity) {
    var placement = identity.placement();
    return previous.threadId().equals(thread.id())
        && previous.sessionId().equals(thread.sessionId())
        && previous.actorId().equals(identity.actorId())
        && previous.agentId().equals(identity.agent().agentId())
        && previous.environmentId().equals(placement.environmentId())
        && previous.cwd().equals(placement.cwd());
  }

  private static boolean canResume(Binding previous, Binding next) {
    return previous != null
        && previous.nativeSessionId() != null
        && !previous.nativeSessionId().isBlank()
        && previous.head() != null
        && matches(previous, next);
  }

  static boolean matches(Binding previous, Binding next) {
    return previous.threadId().equals(next.threadId())
        && previous.sessionId().equals(next.sessionId())
        && previous.actorId().equals(next.actorId())
        && previous.agentId().equals(next.agentId())
        && previous.environmentId().equals(next.environmentId())
        && previous.cwd().equals(next.cwd())
        && previous.configHash().equals(next.configHash())
        && Objects.equals(previous.head(), next.head());
  }

  public static String configHash(String preparationJson, ExecutionSelection override) {
    JsonNode canonicalPreparation = HarnessJson.canonicalTree(JSON.readTree(preparationJson));
    return Sha256.hex(
        JSON.createArrayNode()
            .add(JSON.valueToTree(canonicalPreparation))
            .add(override == null ? "" : override.driver() + ":" + override.settingsJson())
            .toString());
  }

  private static Binding binding(
      ThreadState thread,
      TurnIdentity identity,
      String preparationJson,
      String configHash,
      Long head,
      String nativeId) {
    var agent = identity.agent();
    var placement = identity.placement();
    return new Binding(
        thread.id(),
        thread.sessionId(),
        identity.actorId(),
        agent.agentId(),
        placement.environmentId(),
        placement.cwd(),
        preparationJson,
        configHash,
        head,
        nativeId);
  }

  private static String mergePrompt(String platform, String skills) {
    return skills.isBlank() ? platform : platform + "\n\n" + skills;
  }

  private static TurnResolution.Rejected rejected(String message) {
    return new TurnResolution.Rejected(new AssistantError("LOCAL_PLAN_REJECTED", message));
  }

  private static Settings settings(JsonNode node) {
    if (node == null || !node.isObject()) {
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
  public Optional<GenerationAttempt> generationAttempt(
      DriverStorage storage, ThreadState thread, Long turnStartEntryId) {
    var state = storage.privateStorage(LocalExecutionStore.class);
    return state
        .activeStepRunId(thread.id())
        .map(id -> new GenerationAttempt(id, 1, GenerationStatus.RUNNING));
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
    var turns = storage.privateStorage(LocalExecutionStore.class);
    var runs = turns.openExecutions(thread.id());
    List<WorkTarget> retainedTargets = List.of();
    if (lock) {
      // WAITING has no open history step, but Stop still mutates the live native run.
      runs =
          runs.stream()
              .sorted(Comparator.comparing(LocalExecutionStore.Execution::id, UuidOrder.COMPARATOR))
              .map(run -> turns.lock(run.id()).orElseThrow())
              .toList();
      retainedTargets =
          turns.forThread(thread.id()).stream()
              .map(LocalExecutionStore.Execution::id)
              .sorted(UuidOrder.COMPARATOR)
              .map(id -> new WorkTarget(LocalTurnWorker.TYPE, id))
              .toList();
    }
    Entry anchor = state.openTurnStartEntry();
    if (anchor == null
        || !(anchor.payload() instanceof TurnStartPayload start)
        || !thread.id().equals(start.ownerThreadId())) {
      return new State(null, retainedTargets);
    }
    for (var run : runs) {
      var journal = JSON.readTree(run.journal());
      var checkpoint = checkpoint(journal, run.terminalStatus() != null, run.nativeSessionId());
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
              tools),
          retainedTargets);
    }
    return new State(null, retainedTargets);
  }

  private static LocalStepCheckpoint checkpoint(
      JsonNode journal, boolean ended, String nativeSessionId) {
    return LocalStepCheckpoint.fromJournal(journal, ended, nativeSessionId);
  }

  @Override
  public DriverApplied applyResponse(
      ThreadState thread, EntryPath path, LockedDriverState state, DriverCommit commit) {
    throw new IllegalStateException("Local responses are committed by LOCAL_EXECUTION Work");
  }

  /** Local 步骤先写 ASSISTANT 再写该步骤的原生工具结果尾部；最终回答始终是带文本的 ASSISTANT 本身。 */
  @Override
  public Long finalAnswerEntry(
      TurnEndOutcome outcome, boolean continueModel, List<Entry> turnEntries) {
    return FinalAnswerEntry.resolveWithToolTail(outcome, continueModel, turnEntries);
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
    var local = commit.privateStorage(LocalExecutionStore.class);
    local.unbind(thread.id());
    var turns =
        local.forThread(thread.id()).stream()
            .sorted(Comparator.comparing(LocalExecutionStore.Execution::id, UuidOrder.COMPARATOR))
            .toList();
    for (var run : turns) {
      WorkTarget workTarget = new WorkTarget(LocalTurnWorker.TYPE, run.id());
      var journal = (ObjectNode) JSON.readTree(run.journal());
      if (run.terminalStatus() != null || journal.path("stop").asBoolean()) {
        if (hasUnconfirmedExit(tx, run.id())) {
          tx.work().request(workTarget, EnvironmentId.of(run.environmentId()));
        }
        continue;
      }
      var checkpoint = checkpoint(journal, false, run.nativeSessionId());
      boolean unstarted = provablyNeverStarted(tx, run, journal, checkpoint);
      var projector = new LocalStepProjector(decodePlan(run.plan()).runtime());
      var queued = tx.commands().listQueued(thread.id());
      checkpoint =
          projector.includePendingInputs(
              checkpoint, LocalStepProjector.pendingInputs(journal, queued));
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
                  queued.stream()
                      .filter(command -> request.equals("steer:" + command.sequence()))
                      .findFirst()
                      .orElseThrow(),
              stopRequestId,
              reason,
              journal);
      if (unstarted) {
        tx.work().delete(workTarget);
        local.delete(run.id());
        continue;
      }
      projection.checkpoint().writeTo(journal);
      journal.remove("jobStops");
      journal.remove("jobStopAttempts");
      journal.remove("pendingSteer");
      journal.remove("steerInput");
      journal.put("stop", true);
      journal.remove("question");
      journal.remove("approvals");
      local.journal(run.id(), journal.toString());
      tx.work().request(workTarget, EnvironmentId.of(run.environmentId()));
    }
    return new DriverStopResult(null, List.of());
  }

  private static boolean hasUnconfirmedExit(HarnessStore.Transaction tx, Long runId) {
    return tx.exits().find(runId).filter(fact -> !fact.state().confirmed()).isPresent();
  }

  /** 仅当执行从未获得路由授权、未登记退出事实且没有任何启动/事件/检查点证据时，才可证明宿主机上不可能存在物理进程。 */
  private static boolean provablyNeverStarted(
      HarnessStore.Transaction tx,
      LocalExecutionStore.Execution run,
      ObjectNode journal,
      LocalStepCheckpoint checkpoint) {
    return run.daemonInstanceId() == null
        && run.routeGeneration() == null
        && !run.accepted()
        && run.epoch() == null
        && run.cursor() == 0
        && run.nativeSessionId() == null
        && run.lastTurnEndEntryId() == null
        && !journal.path("offered").asBoolean(false)
        && !journal.has("preparedPlan")
        && checkpoint.lastSeq() == 0
        && checkpoint.nativeSession() == null
        && checkpoint.liveJobs().isEmpty()
        && !checkpoint.waiting()
        && tx.exits().find(run.id()).isEmpty();
  }

  @Override
  public List<WorkTarget> lockThreadStateForDeletion(DriverStorage storage, List<Long> threadIds) {
    var turns = storage.privateStorage(LocalExecutionStore.class);
    return threadIds.stream()
        .flatMap(threadId -> turns.forThread(threadId).stream())
        .map(LocalExecutionStore.Execution::id)
        .sorted(UuidOrder.COMPARATOR)
        .map(turns::lock)
        .map(Optional::orElseThrow)
        .map(turn -> new WorkTarget(LocalTurnWorker.TYPE, turn.id()))
        .toList();
  }

  @Override
  public void deleteLockedThreadState(
      DriverStorage storage, List<Long> threadIds, List<WorkTarget> lockedWorkTargets) {
    threadIds.forEach(storage.privateStorage(LocalExecutionStore.class)::deleteThread);
  }

  /** 接受时按文本字节预估大小以给出可读错误；最终计划大小上限由 Daemon 按序列化大小判定。 */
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

  private record State(GenerationProjection projection, List<WorkTarget> retainedWorkTargets)
      implements LockedDriverState {
    private State {
      retainedWorkTargets = List.copyOf(Objects.requireNonNull(retainedWorkTargets));
    }

    @Override
    public DriverActivity activity() {
      return projection == null ? DriverActivity.NONE : DriverActivity.ACTIVE;
    }

    @Override
    public Long generationId() {
      return projection == null ? null : projection.generationId();
    }

    @Override
    public Long requestHeadEntryId() {
      return projection == null ? null : projection.requestHeadEntryId();
    }

    @Override
    public Long resultEntryId() {
      return null;
    }

    @Override
    public List<WorkTarget> retainedWorkTargets() {
      return retainedWorkTargets;
    }
  }

  private record Accepted(
      Long sessionId,
      Long environmentId,
      LocalTurnPlan plan,
      SystemPayload systemChange,
      Binding binding)
      implements TurnResolution.Accepted {
    @Override
    public List<DriverWorkRequest> install(
        DriverCommit commit, Long threadId, Long turnStartEntryId, Long requestHeadEntryId) {
      Long runId = commit.nextId();
      String frozen = JSON.valueToTree(plan).toString();
      LocalExecutionStore local = commit.privateStorage(LocalExecutionStore.class);
      local.bind(binding);
      local.insert(
          new LocalExecutionStore.Execution(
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
