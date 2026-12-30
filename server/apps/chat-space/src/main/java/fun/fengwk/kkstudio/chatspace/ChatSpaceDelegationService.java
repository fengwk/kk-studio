package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceDelegationLedger.Entry;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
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
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper.TurnSubmission;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Authorized, idempotent, one-level cross-session delegation over existing business services. */
@Service
public class ChatSpaceDelegationService {
  public static final int MAX_DISPATCHES_PER_CONTROL = 8;
  public static final int MAX_CONCURRENT_CONTROLS = 4;
  public static final long MAX_WAIT_SECONDS = 15;

  private static final long POLL_MILLIS = 200;

  public record SessionCreate(
      UUID key,
      Long agentId,
      Long environmentId,
      String title,
      @Nullable Long parent,
      WorkspaceMode workspaceMode,
      @Nullable String cwd) {}

  public record SessionFork(
      UUID key,
      Long threadId,
      Long entry,
      Long environmentId,
      String title,
      @Nullable Long parent,
      WorkspaceMode workspaceMode,
      @Nullable String cwd) {}

  public record Branch(UUID key, Long threadId, String title, String message, Long entry) {}

  public record Send(
      UUID key,
      Long threadId,
      String message,
      @Nullable Long head,
      @Nullable Long agentId,
      @Nullable Long control,
      @Nullable String model,
      List<Long> attachments) {}

  public record Stop(UUID key, Long threadId, Long control) {}

  public record Wait(Long threadId, UUID key, long timeoutSeconds) {}

  private record DispatchPreflight(
      Long requestedThreadId,
      boolean branch,
      Long sessionId,
      Long agentId,
      @Nullable Entry prior) {}

  private final ChatSpaceForks forks;

  private final ChatSpaceSessionCreation sessionCreation;
  private final ObjectProvider<HarnessTurnSubmissionService> turnSubmissions;
  private final ObjectProvider<HarnessThreadService> threads;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final HarnessTurnAuthorization authorization;
  private final AgentAccessQuery agents;
  private final HarnessPlacementQuery placements;
  private final ChatSpaceDelegationLedger ledger;
  private final HarnessRuntime runtime;
  private final TransactionTemplate reads;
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
      PlatformTransactionManager transactions,
      HarnessRuntime runtime,
      ChatSpaceForks forks,
      HarnessTurnAuthorization authorization) {
    this.forks = Objects.requireNonNull(forks);
    this.sessionCreation = Objects.requireNonNull(sessionCreation);
    this.turnSubmissions = Objects.requireNonNull(turnSubmissions);
    this.threads = Objects.requireNonNull(threads);
    this.relations = Objects.requireNonNull(relations);
    this.access = Objects.requireNonNull(access);
    this.authorization = Objects.requireNonNull(authorization);
    this.agents = Objects.requireNonNull(agents);
    this.placements = Objects.requireNonNull(placements);
    this.ledger = Objects.requireNonNull(ledger);
    this.runtime = Objects.requireNonNull(runtime);
    this.reads = new TransactionTemplate(transactions);
    this.reads.setReadOnly(true);
    this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    // The execution handle lookup requires its own repeatable-read snapshot during admission.
    this.reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.checks = new TransactionTemplate(transactions);
    this.checks.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> sessionCreate(
      Execution execution, SessionCreate request, BooleanSupplier authorized) {
    if (request.workspaceMode() == null) {
      throw DomainException.validation("workspaceMode", "Explicit workspaceMode is required");
    }
    validateSessionCwd(request.workspaceMode(), request.cwd());
    reads.executeWithoutResult(
        status -> {
          requireAuthorized(authorized);
          verifySourceControl(execution);
        });
    var created =
        sessionCreation.create(
            execution.actor(),
            execution.space(),
            request.key(),
            new ChatSpaceSessionCreateDTO(
                request.title(),
                request.parent(),
                request.environmentId(),
                request.cwd(),
                request.workspaceMode(),
                request.agentId(),
                null),
            ignored -> {
              ledger.lockSourceControl(execution.controlId());
              recheckHandle(authorized);
              verifySourceControl(execution);
            },
            null);
    return createdMap(created.sessionId(), created.threadId(), request.key());
  }

  public Map<String, Object> sessionFork(
      Execution execution, SessionFork request, BooleanSupplier authorized) {
    validateSessionCwd(request.workspaceMode(), request.cwd());
    var source =
        Objects.requireNonNull(
            reads.execute(
                status -> {
                  requireAuthorized(authorized);
                  verifySourceControl(execution);
                  return requirePublicTarget(execution, request.threadId(), false);
                }));
    var created =
        forks.create(
            execution.actor(),
            execution.space(),
            request.key(),
            new ChatSpaceForks.Request(
                source.sessionId(),
                source.id(),
                request.entry(),
                request.title(),
                request.environmentId(),
                request.cwd(),
                request.workspaceMode(),
                request.parent()),
            () -> {
              recheckHandle(authorized);
              verifySourceControl(execution);
              var current = requirePublicTarget(execution, request.threadId(), false);
              if (!current.sessionId().equals(source.sessionId())) {
                throw DomainException.notFound("thread");
              }
            });
    return createdMap(created.sessionId(), created.threadId(), request.key());
  }

  private static Map<String, Object> createdMap(Long session, Long thread, UUID key) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("sessionId", session.toString());
    result.put("threadId", thread.toString());
    result.put("threadName", "main");
    result.put("key", key);
    return result;
  }

  public Map<String, Object> threadBranch(
      Execution execution, Branch request, BooleanSupplier authorized) {
    var preflight =
        preflightDispatch(execution, request.key(), request.threadId(), true, authorized);
    Long agent = preflight.agentId();
    String hash =
        requestHash(
            "thread.branch",
            request.key(),
            request.threadId(),
            agent,
            request.title(),
            request.entry(),
            request.message());

    BiConsumer<Consumer<Long>, Consumer<Long>> action =
        (before, after) ->
            sessionCreation.branch(
                execution.actor(),
                execution.space(),
                request.threadId(),
                request.key(),
                new ChatSpaceBranchCreateDTO(
                    request.title(),
                    null,
                    request.entry(),
                    agent,
                    textContents(request.message()),
                    false),
                threadId ->
                    reads.executeWithoutResult(
                        status -> {
                          requireAuthorized(authorized);
                          verifyDispatchScope(execution, preflight);
                          if (ledger.findByKey(execution.controlId(), request.key()).isPresent()) {
                            throw DomainException.conflict(
                                "IDEMPOTENCY_KEY_REUSED", "Dispatch key already exists");
                          }
                          verifyNewDispatch(execution.controlId(), request.key(), threadId);
                        }),
                before,
                after);
    return runDispatch(execution, request.key(), hash, true, preflight, action, authorized);
  }

  public Map<String, Object> threadSend(
      Execution execution, Send request, BooleanSupplier authorized) {
    var preflight =
        preflightDispatch(execution, request.key(), request.threadId(), false, authorized);
    String hash =
        requestHash(
            "thread.send",
            request.key(),
            request.threadId(),
            request.head(),
            request.agentId(),
            request.control(),
            request.message(),
            request.model(),
            request.attachments());
    List<HarnessUserMessageContentDTO> contents = new ArrayList<>(textContents(request.message()));
    for (Long upload : request.attachments()) {
      contents.add(new HarnessUserMessageContentDTO.AttachmentDTO(upload.toString(), null));
    }
    String model = request.model();
    HarnessModelOverrideDTO override =
        model == null
            ? null
            : model.matches("[0-9]+")
                ? new HarnessModelOverrideDTO.BuiltinDTO(model, null)
                : new HarnessModelOverrideDTO.LocalDTO(model, null);
    TurnSubmission submission =
        HarnessRuntimeRequestMapper.toTurnSubmission(
            request.threadId().toString(),
            request.key().toString(),
            new HarnessTurnSubmissionDTO(
                Objects.toString(request.head(), null),
                Objects.toString(request.agentId(), null),
                override,
                Objects.toString(request.control(), null),
                contents));
    boolean startsControl = request.control() == null;
    BiConsumer<Consumer<Long>, Consumer<Long>> action =
        (before, after) ->
            turnSubmissions
                .getObject()
                .submit(
                    execution.actor(),
                    submission,
                    () -> before.accept(request.threadId()),
                    () -> after.accept(request.threadId()));

    return runDispatch(
        execution, request.key(), hash, startsControl, preflight, action, authorized);
  }

  public Map<String, Object> threadStop(Execution execution, Stop request) {
    ThreadControlRow target =
        Objects.requireNonNull(
            checks.execute(
                status -> {
                  access.lockUse(execution.actor(), execution.space(), List.of(), false);
                  verifySourceControl(execution);
                  return requirePublicTarget(execution, request.threadId(), true);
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
    result.put("threadId", Objects.toString(request.threadId(), null));
    result.put("controlId", Objects.toString(request.control(), null));
    result.put("status", stopped.getStatus().name());
    result.put("key", request.key());
    return result;
  }

  public Map<String, Object> threadWait(
      Execution execution, Wait request, BooleanSupplier authorized) {
    Entry owned =
        ledger
            .findByKey(execution.controlId(), request.key())
            .filter(
                entry ->
                    entry.actorId().equals(execution.actor())
                        && entry.targetThreadId().equals(request.threadId()))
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

  private DispatchPreflight preflightDispatch(
      Execution execution,
      UUID key,
      Long requestedThreadId,
      boolean branch,
      BooleanSupplier authorized) {
    return Objects.requireNonNull(
        reads.execute(
            status -> {
              requireAuthorized(authorized);
              Long agent = verifySourceControl(execution);
              var target = requirePublicTarget(execution, requestedThreadId, !branch);
              Entry prior = ledger.findByKey(execution.controlId(), key).orElse(null);
              if (prior == null) {
                // A new branch has no published target yet. Check the requested source scope now;
                // admission checks the actual thread ID supplied by the creation reservation.
                verifyNewDispatch(execution.controlId(), key, branch ? null : requestedThreadId);
              }
              return new DispatchPreflight(
                  requestedThreadId, branch, target.sessionId(), agent, prior);
            }));
  }

  private Map<String, Object> runDispatch(
      Execution execution,
      UUID key,
      String requestHash,
      boolean startsControl,
      DispatchPreflight preflight,
      BiConsumer<Consumer<Long>, Consumer<Long>> action,
      BooleanSupplier authorized) {
    Entry prior = preflight.prior();
    if (prior != null) {
      return replayDispatch(execution, requestHash, preflight, prior, authorized);
    }
    AtomicReference<Entry> recorded = new AtomicReference<>();
    Consumer<Long> before =
        targetThreadId -> {
          // The business service holds its product locks; serialize source quota and key checks.
          ledger.lockSourceControl(execution.controlId());
          recheckHandle(authorized);
          verifyDispatchScope(execution, preflight);
          if (ledger.findByKey(execution.controlId(), key).isPresent()) {
            throw DomainException.conflict("IDEMPOTENCY_KEY_REUSED", "Dispatch key already exists");
          }
          verifyNewDispatch(execution.controlId(), key, targetThreadId);
        };
    Consumer<Long> after =
        targetThreadId -> {
          verifyAcceptedTarget(execution, preflight, targetThreadId);
          CommandProgress progress =
              placements
                  .commandByKey(targetThreadId, CommandKeyKind.EXTERNAL, key)
                  .filter(item -> item.controlId() != null)
                  .orElseThrow(
                      () ->
                          DomainException.conflict(
                              "DELEGATION_COMMAND_MISSING", "Accepted command is unavailable"));
          Entry entry =
              new Entry(
                  execution.controlId(),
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
    try {
      action.accept(before, after);
    } catch (DomainException failure) {
      if (failure.code() != DomainErrorCode.CONFLICT
          || !("IDEMPOTENCY_KEY_REUSED".equals(failure.reason())
              || "CREATION_IN_PROGRESS".equals(failure.reason()))) {
        throw failure;
      }
      Entry concurrent = ledger.findByKey(execution.controlId(), key).orElse(null);
      if (concurrent == null) {
        throw failure;
      }
      return replayDispatch(execution, requestHash, preflight, concurrent, authorized);
    }
    Entry entry = recorded.get();
    if (entry == null) {
      Entry concurrent = ledger.findByKey(execution.controlId(), key).orElse(null);
      if (concurrent != null) {
        return replayDispatch(execution, requestHash, preflight, concurrent, authorized);
      }

      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Key belongs to an existing command outside this delegation");
    }
    return receiptMap(preflight.sessionId(), entry);
  }

  private Map<String, Object> replayDispatch(
      Execution execution,
      String requestHash,
      DispatchPreflight preflight,
      Entry prior,
      BooleanSupplier authorized) {
    if (!prior.requestHash().equals(requestHash)
        || !prior.actorId().equals(execution.actor())
        || !prior.spaceId().equals(execution.space())
        || !execution.rootThread().equals(prior.sourceThreadId())) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Key was used by a different delegation request or actor");
    }
    return Objects.requireNonNull(
        checks.execute(
            status -> {
              if (preflight.branch()) {
                authorization.lockStart(
                    execution.actor(),
                    preflight.requestedThreadId(),
                    preflight.agentId(),
                    execution.space());
              } else {
                access.lockUse(execution.actor(), execution.space(), List.of(), false);
              }
              recheckHandle(authorized);
              verifyDispatchScope(execution, preflight);
              verifyAcceptedTarget(execution, preflight, prior.targetThreadId());
              return receiptMap(preflight.sessionId(), prior);
            }));
  }

  private void verifyDispatchScope(Execution execution, DispatchPreflight preflight) {
    if (!preflight.agentId().equals(verifySourceControl(execution))) {
      throw DomainException.forbidden("SOURCE_INVALID", "Source Agent changed");
    }
    var requested =
        requirePublicTarget(execution, preflight.requestedThreadId(), !preflight.branch());
    if (!preflight.sessionId().equals(requested.sessionId())) {
      throw DomainException.forbidden("TARGET_OUT_OF_SPACE", "Target scope changed");
    }
  }

  private void verifyAcceptedTarget(
      Execution execution, DispatchPreflight preflight, Long threadId) {
    var accepted = requirePublicTarget(execution, threadId, true);
    if (!preflight.sessionId().equals(accepted.sessionId())
        || preflight.branch() == preflight.requestedThreadId().equals(threadId)) {
      throw DomainException.forbidden(
          "TARGET_OUT_OF_SPACE", "Accepted target is outside the request scope");
    }
  }

  private void verifyNewDispatch(Long sourceControlId, UUID key, @Nullable Long targetThreadId) {
    if (ledger.isDelegatedTargetControl(sourceControlId)) {
      throw DomainException.forbidden(
          "DELEGATION_DEPTH_EXCEEDED", "Delegated control targets cannot dispatch outward");
    }
    if (targetThreadId != null
        && placements.commandByKey(targetThreadId, CommandKeyKind.EXTERNAL, key).isPresent()) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Target command key already exists outside this dispatch");
    }
    List<Entry> existing = ledger.listBySourceControl(sourceControlId);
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

  private Long verifySourceControl(Execution execution) {
    Long space = execution.space();
    Long actor = execution.actor();
    if (relations.membership(space, actor).isEmpty() || !relations.isActive(space)) {
      throw DomainException.forbidden("SPACE_UNAVAILABLE", "Source space is not available");
    }
    ThreadControlRow source =
        publicRoot(placements.threadControlRow(execution.rootThread()).orElse(null));
    if (!source.sessionId().equals(execution.session())
        || !source.sessionId().equals(execution.rootSession())
        || "STOPPED".equals(source.executionControl())) {
      throw DomainException.forbidden("SOURCE_INVALID", "Source execution is not dispatchable");
    }
    relations
        .placement(source.sessionId())
        .filter(p -> p.spaceId().equals(space) && p.environmentId().equals(execution.environment()))
        .orElseThrow(() -> DomainException.forbidden("SOURCE_INVALID", "Source placement changed"));
    OpenTurnRow open =
        placements
            .openTurnRow(execution.rootThread())
            .filter(turn -> turn.controlId().equals(execution.controlId()))
            .filter(turn -> turn.ownerThreadId().equals(execution.rootThread()))
            .filter(turn -> turn.actorId().equals(actor))
            .filter(turn -> execution.agent() == null || turn.agentId().equals(execution.agent()))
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
      Execution execution, Long targetThreadId, boolean forbidSelf) {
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

  private void recheckHandle(BooleanSupplier authorized) {
    reads.executeWithoutResult(status -> requireAuthorized(authorized));
  }

  private static void requireAuthorized(BooleanSupplier authorized) {
    if (!authorized.getAsBoolean()) {
      throw DomainException.forbidden(
          "SOURCE_EXECUTION_ENDED", "Source execution handle is no longer authorized");
    }
  }

  private void checkWaitAccess(Execution execution, Entry owned, BooleanSupplier authorized) {
    requireAuthorized(authorized);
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

  private long busyControlCount(List<Entry> entries) {
    if (entries.isEmpty()) {
      return 0;
    }
    var busy =
        runtime.busyControlIds(entries.stream().map(Entry::targetThreadId).distinct().toList());
    return entries.stream().map(Entry::targetControlId).distinct().filter(busy::contains).count();
  }

  private static Map<String, Object> receiptMap(Long sessionId, Entry entry) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("sessionId", sessionId.toString());
    result.put("threadId", entry.targetThreadId().toString());
    result.put("commandSequence", entry.targetSequence());
    result.put("controlId", entry.targetControlId().toString());
    result.put("key", entry.commandKey());
    return result;
  }

  private static Map<String, Object> waitMap(
      Entry owned, CommandProgress progress, boolean timedOut) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("threadId", Objects.toString(owned.targetThreadId(), null));
    result.put("key", owned.commandKey());
    result.put("status", progress.state());
    result.put("controlId", Objects.toString(owned.targetControlId(), null));
    result.put("appliedEntryId", Objects.toString(progress.appliedEntryId(), null));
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
    if (cwd == null
        || !cwd.equals(cwd.strip())
        || (!DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.LINUX)
            && !DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS))) {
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
