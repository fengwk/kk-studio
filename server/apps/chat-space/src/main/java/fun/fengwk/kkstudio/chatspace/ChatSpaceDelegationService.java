package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceDelegationLedger.Entry;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.CommandProgress;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.OpenTurnRow;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadControlRow;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper.TurnSubmission;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;

import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Authorized, idempotent, one-level cross-session delegation over existing business services. */
@Service
public class ChatSpaceDelegationService {
  public static final int MAX_DISPATCHES_PER_CONTROL = 8;
  public static final int MAX_CONCURRENT_CONTROLS = 4;
  public static final long MAX_WAIT_SECONDS = 15;

  private static final long POLL_MILLIS = 200;

  public record SessionCreate(
      UUID key,
      UUID agentId,
      UUID environmentId,
      String title,
      String message,
      WorkspaceMode workspaceMode,
      @Nullable String cwd) {}

  public record Branch(
      UUID key,
      UUID threadId,
      UUID agentId,
      String title,
      String message,
      @Nullable UUID head,
      @Nullable UUID entry) {}

  public record Send(
      UUID key,
      UUID threadId,
      String message,
      @Nullable UUID head,
      @Nullable UUID agentId,
      @Nullable UUID control) {}

  public record Stop(UUID key, UUID threadId, UUID control) {}

  public record Wait(UUID threadId, long sequence, long timeoutSeconds) {}

  private final ChatSpaceSessionCreation sessionCreation;
  private final ObjectProvider<HarnessTurnSubmissionService> turnSubmissions;
  private final ObjectProvider<HarnessThreadService> threads;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final AgentAccessQuery agents;
  private final HarnessPlacementQuery placements;
  private final ChatSpaceDelegationLedger ledger;
  private final HarnessStore harnessStore;
  private final ObjectProvider<DriverRegistry> drivers;
  private final JdbcClient jdbc;
  private final TransactionTemplate checks;

  public ChatSpaceDelegationService(
      ChatSpaceSessionCreation sessionCreation,
      ObjectProvider<HarnessTurnSubmissionService> turnSubmissions,
      ObjectProvider<HarnessThreadService> threads,
      SpaceRelations relations,
      SpaceAccess access,
      AgentAccessQuery agents,
      HarnessPlacementQuery placements,
      ChatSpaceDelegationLedger ledger,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      HarnessStore harnessStore,
      ObjectProvider<DriverRegistry> drivers) {
    this.sessionCreation = Objects.requireNonNull(sessionCreation);
    this.turnSubmissions = Objects.requireNonNull(turnSubmissions);
    this.threads = Objects.requireNonNull(threads);
    this.relations = Objects.requireNonNull(relations);
    this.access = Objects.requireNonNull(access);
    this.agents = Objects.requireNonNull(agents);
    this.placements = Objects.requireNonNull(placements);
    this.ledger = Objects.requireNonNull(ledger);
    this.harnessStore = Objects.requireNonNull(harnessStore);
    this.drivers = Objects.requireNonNull(drivers);
    this.jdbc = Objects.requireNonNull(jdbc);
    this.checks = new TransactionTemplate(transactions);
    this.checks.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> sessionCreate(Execution execution, SessionCreate request) {
    if (request.workspaceMode() == null) {
      throw DomainException.validation("workspaceMode", "Explicit workspaceMode is required");
    }
    validateSessionCwd(request.workspaceMode(), request.cwd());
    String hash =
        requestHash(
            "session.create",
            request.key(),
            request.agentId(),
            request.environmentId(),
            request.title(),
            request.workspaceMode(),
            request.cwd() == null ? "-" : request.cwd(),
            request.message());
    UUID targetThread =
        ChatSpaceSessionCreation.id(
            "thread", execution.actor().toString() + execution.space() + request.key());
    String sessionName = request.title();
    BiConsumer<Runnable, Runnable> action =
        (before, after) ->
            sessionCreation.create(
                execution.actor(),
                execution.space(),
                request.key(),
                new ChatSpaceSessionCreateDTO(
                    sessionName,
                    null,
                    request.environmentId(),
                    request.cwd(),
                    request.workspaceMode(),
                    request.agentId(),
                    textContents(request.message())),
                before,
                after);
    return runDispatch(execution, request.key(), hash, targetThread, true, () -> {}, action);
  }

  public Map<String, Object> threadBranch(Execution execution, Branch request) {
    String hash =
        requestHash(
            "thread.branch",
            request.key(),
            request.threadId(),
            request.agentId(),
            request.title(),
            request.head() == null ? "-" : request.head(),
            request.entry() == null ? "-" : request.entry(),
            request.message());
    UUID targetThread =
        ChatSpaceSessionCreation.id(
            "branch-thread",
            execution.actor().toString() + request.threadId().toString() + request.key());
    BiConsumer<Runnable, Runnable> action =
        (before, after) ->
            sessionCreation.branch(
                execution.actor(),
                execution.space(),
                request.threadId(),
                request.key(),
                new ChatSpaceBranchCreateDTO(
                    request.title(),
                    request.head(),
                    request.entry(),
                    request.agentId(),
                    textContents(request.message()),
                    false),
                before,
                after);
    return runDispatch(
        execution,
        request.key(),
        hash,
        targetThread,
        true,
        () -> requirePublicTarget(execution, request.threadId(), false),
        action);
  }

  public Map<String, Object> threadSend(Execution execution, Send request) {
    String hash =
        requestHash(
            "thread.send",
            request.key(),
            request.threadId(),
            request.head() == null ? "-" : request.head(),
            request.agentId() == null ? "-" : request.agentId(),
            request.control() == null ? "-" : request.control(),
            request.message());
    boolean startsControl = request.control() == null;
    BiConsumer<Runnable, Runnable> action =
        (before, after) ->
            turnSubmissions
                .getObject()
                .submit(
                    execution.actor(),
                    new TurnSubmission(
                        request.threadId(),
                        request.key(),
                        request.head(),
                        request.agentId(),
                        null,
                        request.control(),
                        new AgentMessage(
                            AgentMessageRole.USER,
                            List.of(new TextMessageContent(request.message())))),
                    before,
                    after);
    return runDispatch(
        execution,
        request.key(),
        hash,
        request.threadId(),
        startsControl,
        () -> requirePublicTarget(execution, request.threadId(), true),
        action);
  }

  public Map<String, Object> threadStop(Execution execution, Stop request) {
    ThreadControlRow target =
        Objects.requireNonNull(
            checks.execute(
                status -> {
                  access.lockUse(execution.actor(), execution.space(), List.of(), false);
                  verifySourceControl(execution);
                  ThreadControlRow row = requirePublicTarget(execution, request.threadId(), true);
                  ledger
                      .findStoppableControl(
                          execution.turnId(),
                          execution.actor(),
                          request.threadId(),
                          request.control())
                      .orElseThrow(
                          () ->
                              DomainException.forbidden(
                                  "DISPATCH_NOT_OWNED",
                                  "Control was not started by this delegation"));
                  return row;
                }));
    HarnessThreadStopResultDTO stopped =
        threads
            .getObject()
            .stop(
                new StudioPrincipal(execution.actor(), StudioRole.USER),
                new TurnStopCommand(
                    request.threadId(),
                    execution.actor(),
                    request.control(),
                    request.key(),
                    target.version()));
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("threadId", request.threadId());
    result.put("controlId", request.control());
    result.put("status", stopped.getStatus().name());
    result.put("key", request.key());
    return result;
  }

  public Map<String, Object> threadWait(
      Execution execution, Wait request, BooleanSupplier authorized) {
    Entry owned =
        ledger
            .findCommand(
                execution.turnId(), execution.actor(), request.threadId(), request.sequence())
            .filter(entry -> entry.spaceId().equals(execution.space()))
            .orElseThrow(
                () -> DomainException.forbidden("DISPATCH_NOT_OWNED", "Not a dispatched command"));
    if (request.timeoutSeconds() < 0 || request.timeoutSeconds() > MAX_WAIT_SECONDS) {
      throw DomainException.validation("timeout", "timeoutSeconds must be between 0 and 15");
    }
    long timeoutSeconds = request.timeoutSeconds();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    while (true) {
      checkWaitAccess(execution, owned, authorized);
      CommandProgress progress =
          placements
              .commandBySequence(owned.targetThreadId(), owned.targetSequence())
              .orElseThrow(() -> DomainException.notFound("command", "Command not found"));
      if (!"QUEUED".equals(progress.state())) {
        checkWaitAccess(execution, owned, authorized);
        return waitMap(owned, progress, false);
      }
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        checkWaitAccess(execution, owned, authorized);
        return waitMap(owned, progress, true);
      }
      try {
        Thread.sleep(Math.min(POLL_MILLIS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining))));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        checkWaitAccess(execution, owned, authorized);
        return waitMap(owned, progress, false);
      }
    }
  }

  private Map<String, Object> runDispatch(
      Execution execution,
      UUID key,
      String requestHash,
      UUID targetThreadId,
      boolean startsControl,
      Runnable targetCheck,
      BiConsumer<Runnable, Runnable> action) {
    Entry prior = ledger.findByKey(execution.turnId(), key).orElse(null);
    if (prior != null) {
      return replayDispatch(execution, key, requestHash, targetCheck, prior);
    }
    AtomicReference<Entry> recorded = new AtomicReference<>();
    Runnable before =
        () -> {
          targetCheck.run();
          checkAdmissionBefore(execution, key, targetThreadId);
        };
    Runnable after =
        () -> {
          CommandProgress progress =
              placements
                  .commandByKey(targetThreadId, key)
                  .filter(item -> item.controlId() != null)
                  .orElseThrow(
                      () ->
                          DomainException.conflict(
                              "DELEGATION_COMMAND_MISSING", "Accepted command is unavailable"));
          Entry entry =
              new Entry(
                  execution.turnId(),
                  key,
                  requestHash,
                  execution.rootThread(),
                  execution.actor(),
                  execution.space(),
                  targetThreadId,
                  progress.sequence(),
                  progress.controlId(),
                  startsControl);
          ledger.insert(entry);
          recorded.set(entry);
        };
    action.accept(before, after);
    Entry entry = recorded.get();
    if (entry == null) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Key belongs to an existing command outside this delegation");
    }
    UUID sessionId = threadSessionId(entry.targetThreadId());
    return receiptMap(
        sessionId, entry.targetThreadId(), entry.targetSequence(), entry.targetControlId(), key);
  }

  private Map<String, Object> replayDispatch(
      Execution execution, UUID key, String requestHash, Runnable targetCheck, Entry prior) {
    if (!prior.requestHash().equals(requestHash) || !prior.actorId().equals(execution.actor())) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Key was used by a different delegation request or actor");
    }
    Objects.requireNonNull(
        checks.execute(
            status -> {
              access.lockUse(execution.actor(), execution.space(), List.of(), false);
              verifySourceControl(execution);
              targetCheck.run();
              return Boolean.TRUE;
            }));
    UUID sessionId = threadSessionId(prior.targetThreadId());
    return receiptMap(
        sessionId, prior.targetThreadId(), prior.targetSequence(), prior.targetControlId(), key);
  }

  /**
   * Runs inside the business service's own READ_COMMITTED admission transaction after its real
   * space/asset/placement locks, before Harness writes. Host preparation has already completed.
   */
  private void checkAdmissionBefore(Execution execution, UUID key, UUID targetThreadId) {
    lockSourceControl(execution.turnId());
    verifySourceControl(execution);
    if (ledger.isDelegatedTargetControl(execution.turnId())) {
      throw DomainException.forbidden(
          "DELEGATION_DEPTH_EXCEEDED", "Delegated control targets cannot dispatch outward");
    }
    if (placements.commandByKey(targetThreadId, key).isPresent()) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Target command key already exists outside this dispatch");
    }
    List<Entry> existing = ledger.listBySourceControl(execution.turnId());
    if (existing.size() >= MAX_DISPATCHES_PER_CONTROL) {
      throw DomainException.conflict(
          "DELEGATION_LIMIT_EXCEEDED", "Each source control may dispatch at most 8 items");
    }
    long busyControls = busyControlCount(existing);
    if (busyControls >= MAX_CONCURRENT_CONTROLS) {
      throw DomainException.conflict(
          "DELEGATION_CONCURRENCY_EXCEEDED", "At most 4 target controls may run concurrently");
    }
  }

  private UUID verifySourceControl(Execution execution) {
    UUID space = execution.space();
    UUID actor = execution.actor();
    if (relations.membership(space, actor).isEmpty() || !relations.isActive(space)) {
      throw DomainException.forbidden("SPACE_UNAVAILABLE", "Source space is not available");
    }
    ThreadControlRow source =
        publicRoot(placements.threadControlRow(execution.rootThread()).orElse(null));
    if (!source.sessionId().equals(execution.session())
        || "STOPPED".equals(source.executionControl())) {
      throw DomainException.forbidden("SOURCE_INVALID", "Source execution is not dispatchable");
    }
    relations
        .placement(source.sessionId())
        .filter(p -> p.spaceId().equals(space))
        .orElseThrow(() -> DomainException.forbidden("TARGET_OUT_OF_SPACE", "Source out of space"));
    OpenTurnRow open =
        placements
            .openTurnRow(execution.rootThread())
            .filter(turn -> turn.controlId().equals(execution.turnId()))
            .filter(turn -> turn.ownerThreadId().equals(execution.rootThread()))
            .filter(turn -> turn.actorId().equals(execution.actor()))
            .filter(turn -> turn.delegationDepth() == 0)
            .orElseThrow(
                () -> DomainException.forbidden("SOURCE_INACTIVE", "Source control is not active"));
    if (!agents.allowsDelegation(actor, open.agentId())) {
      throw DomainException.forbidden(
          "DELEGATION_NOT_ALLOWED", "Explicit owner delegation permission is required");
    }
    return open.agentId();
  }

  private ThreadControlRow requirePublicTarget(
      Execution execution, UUID targetThreadId, boolean forbidSelf) {
    if (forbidSelf && targetThreadId.equals(execution.rootThread())) {
      throw DomainException.forbidden("SELF_DISPATCH_FORBIDDEN", "Cannot target the source Thread");
    }
    ThreadControlRow target = publicRoot(placements.threadControlRow(targetThreadId).orElse(null));
    relations
        .placement(target.sessionId())
        .filter(p -> p.spaceId().equals(execution.space()))
        .orElseThrow(() -> DomainException.forbidden("TARGET_OUT_OF_SPACE", "Cross-space target"));
    return target;
  }

  private static ThreadControlRow publicRoot(@Nullable ThreadControlRow row) {
    if (row == null
        || !"USER".equals(row.kind())
        || row.parentThreadId() != null
        || !row.id().equals(row.rootThreadId())) {
      throw DomainException.forbidden("TARGET_NOT_PUBLIC", "Target is not a public root Thread");
    }
    return row;
  }

  private void checkWaitAccess(Execution execution, Entry owned, BooleanSupplier authorized) {
    if (!authorized.getAsBoolean()) {
      throw DomainException.forbidden(
          "SOURCE_EXECUTION_ENDED", "Source execution handle is no longer authorized");
    }
    if (relations.membership(execution.space(), execution.actor()).isEmpty()
        || !execution.space().equals(owned.spaceId())) {
      throw DomainException.forbidden("SPACE_UNAVAILABLE", "Actor is not a member of source space");
    }
    ThreadControlRow source =
        publicRoot(placements.threadControlRow(execution.rootThread()).orElse(null));
    if (!source.sessionId().equals(execution.session())
        || relations
            .placement(source.sessionId())
            .map(p -> !p.spaceId().equals(execution.space()))
            .orElse(true)) {
      throw DomainException.forbidden("SOURCE_INVALID", "Source Thread is no longer in the space");
    }
    ThreadControlRow target =
        publicRoot(placements.threadControlRow(owned.targetThreadId()).orElse(null));
    var visible = access.visiblePlacement(execution.actor(), target.sessionId());
    if (visible.isEmpty() || !execution.space().equals(visible.get().spaceId())) {
      throw DomainException.forbidden(
          "TARGET_OUT_OF_SPACE", "Target Thread is no longer visible in space");
    }
  }

  private record ThreadActivityFact(
      ThreadRuntimeStatus status, @Nullable UUID controlId, Set<Long> queuedSequences) {}

  private long busyControlCount(List<Entry> entries) {
    List<UUID> threadIds = entries.stream().map(Entry::targetThreadId).distinct().toList();
    if (threadIds.isEmpty()) {
      return 0;
    }
    DriverRegistry driverRegistry = drivers.getIfAvailable();
    if (driverRegistry == null) {
      throw DomainException.unavailable(
          "DRIVER_REGISTRY_UNAVAILABLE", "Driver registry unavailable");
    }
    Map<UUID, ThreadActivityFact> facts =
        harnessStore.transaction(
            tx -> {
              Map<UUID, ThreadState> byId = new HashMap<>();
              for (UUID id : threadIds) {
                tx.threads().find(id).ifPresent(t -> byId.put(id, t));
              }
              List<ThreadState> present =
                  threadIds.stream().map(byId::get).filter(Objects::nonNull).toList();
              if (present.isEmpty()) {
                return Map.<UUID, ThreadActivityFact>of();
              }
              List<ThreadRuntimeStatus> statuses =
                  ExecutionActivity.readStatuses(tx, present, driverRegistry);
              Map<UUID, EntryCurrentState> byHead =
                  tx.entries()
                      .loadCurrentBatch(
                          present.stream().map(ThreadState::headEntryId).distinct().toList());
              Map<UUID, List<ThreadCommand>> queuedByThread = new HashMap<>();
              for (ThreadCommand command : tx.commands().listQueuedBatch(threadIds)) {
                queuedByThread
                    .computeIfAbsent(command.threadId(), k -> new ArrayList<>())
                    .add(command);
              }
              Map<UUID, ThreadActivityFact> result = new HashMap<>();
              for (int i = 0; i < present.size(); i++) {
                ThreadState thread = present.get(i);
                UUID id = thread.id();
                EntryCurrentState state = byHead.get(thread.headEntryId());
                List<ThreadCommand> queued = queuedByThread.getOrDefault(id, List.of());
                UUID controlId =
                    state == null
                        ? null
                        : turnControl(
                            state.openTurnStartEntry() == null
                                ? null
                                : state.openTurnStartEntry().payload(),
                            id);
                if (controlId == null
                    && state != null
                    && state.referencedTurnStartEntry() != null) {
                  controlId = turnControl(state.referencedTurnStartEntry().payload(), id);
                }
                Set<Long> sequences = new HashSet<>();
                for (ThreadCommand command : queued) {
                  sequences.add(command.sequence());
                  if (controlId == null
                      && command.payload() instanceof UserMessageCommandPayload user
                      && user.identity() != null) {
                    controlId = user.identity().turnId();
                  }
                }
                result.put(
                    id, new ThreadActivityFact(statuses.get(i), controlId, Set.copyOf(sequences)));
              }
              return Map.copyOf(result);
            });
    Set<UUID> busy = new HashSet<>();
    for (Entry entry : entries) {
      ThreadActivityFact fact = facts.get(entry.targetThreadId());
      if (fact == null) {
        continue;
      }
      boolean controlActive =
          fact.status() != ThreadRuntimeStatus.IDLE
              && (fact.controlId() == null || fact.controlId().equals(entry.targetControlId()));
      if (controlActive || fact.queuedSequences().contains(entry.targetSequence())) {
        busy.add(entry.targetControlId());
      }
    }
    return busy.size();
  }

  private static @Nullable UUID turnControl(@Nullable Object payload, UUID threadId) {
    return payload instanceof TurnStartPayload start
            && threadId.equals(start.ownerThreadId())
            && start.identity() != null
        ? start.identity().turnId()
        : null;
  }

  private void lockSourceControl(UUID sourceControlId) {
    jdbc.sql("select 1 from pg_advisory_xact_lock(hashtextextended(:key, 0))")
        .param("key", "chat-space-delegation:" + sourceControlId)
        .query(Integer.class)
        .single();
  }

  private UUID threadSessionId(UUID threadId) {
    return placements.threadControlRow(threadId).orElseThrow().sessionId();
  }

  private static Map<String, Object> receiptMap(
      UUID sessionId, UUID threadId, long sequence, UUID controlId, UUID key) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("sessionId", sessionId);
    result.put("threadId", threadId);
    result.put("commandSequence", sequence);
    result.put("controlId", controlId);
    result.put("key", key);
    return result;
  }

  private static Map<String, Object> waitMap(
      Entry owned, CommandProgress progress, boolean timedOut) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("threadId", owned.targetThreadId());
    result.put("sequence", owned.targetSequence());
    result.put("status", progress.state());
    result.put("controlId", owned.targetControlId());
    result.put("appliedEntryId", progress.appliedEntryId());
    result.put("timedOut", timedOut);
    return result;
  }

  private static void validateSessionCwd(WorkspaceMode mode, @Nullable String cwd) {
    if (mode == WorkspaceMode.MANAGED) {
      if (cwd != null) {
        throw DomainException.validation("cwd", "MANAGED sessions must not pass --cwd");
      }
      return;
    }
    boolean absolute = false;
    if (cwd != null && !cwd.isBlank()) {
      try {
        absolute =
            Path.of(cwd).isAbsolute()
                || DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS);
      } catch (InvalidPathException invalid) {
        absolute = false;
      }
    }
    if (!absolute) {
      throw DomainException.validation("cwd", "EXISTING sessions require an absolute --cwd");
    }
  }

  private static String requestHash(String operation, Object... fields) {
    List<Object> ordered = new ArrayList<>(fields.length + 1);
    ordered.add(operation);
    ordered.addAll(Arrays.asList(fields));
    return Sha256.hex(
        StrictJson.standard()
            .write(ordered, "delegation request")
            .getBytes(StandardCharsets.UTF_8));
  }

  private static List<HarnessUserMessageContentDTO> textContents(String text) {
    return List.of(new HarnessUserMessageContentDTO.TextDTO(text));
  }
}
