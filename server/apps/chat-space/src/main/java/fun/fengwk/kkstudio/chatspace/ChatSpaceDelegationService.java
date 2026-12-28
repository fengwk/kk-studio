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
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.CommandProgress;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper.TurnSubmission;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Authorized, idempotent, one-level cross-session delegation over existing business services. */
@Service
public class ChatSpaceDelegationService {
  public static final int MAX_DISPATCHES_PER_SOURCE = 8;
  public static final int MAX_CONCURRENT_TARGETS = 4;
  public static final long MAX_WAIT_SECONDS = 15;

  private static final long POLL_MILLIS = 200;

  public record SessionCreate(
      UUID key,
      UUID agentId,
      UUID environmentId,
      String title,
      String message,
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
  private final HarnessRuntime runtime;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final AgentAccessQuery agents;
  private final HarnessPlacementQuery placements;
  private final ChatSpaceDelegationLedger ledger;
  private final JdbcClient jdbc;
  private final TransactionTemplate writes;

  public ChatSpaceDelegationService(
      ChatSpaceSessionCreation sessionCreation,
      ObjectProvider<HarnessTurnSubmissionService> turnSubmissions,
      ObjectProvider<HarnessThreadService> threads,
      HarnessRuntime runtime,
      SpaceRelations relations,
      SpaceAccess access,
      AgentAccessQuery agents,
      HarnessPlacementQuery placements,
      ChatSpaceDelegationLedger ledger,
      JdbcClient jdbc,
      PlatformTransactionManager transactions) {
    this.sessionCreation = Objects.requireNonNull(sessionCreation);
    this.turnSubmissions = Objects.requireNonNull(turnSubmissions);
    this.threads = Objects.requireNonNull(threads);
    this.runtime = Objects.requireNonNull(runtime);
    this.relations = Objects.requireNonNull(relations);
    this.access = Objects.requireNonNull(access);
    this.agents = Objects.requireNonNull(agents);
    this.placements = Objects.requireNonNull(placements);
    this.ledger = Objects.requireNonNull(ledger);
    this.jdbc = Objects.requireNonNull(jdbc);
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  private record CreatedSession(UUID sessionId, UUID threadId) {}

  public Map<String, Object> sessionCreate(Execution execution, SessionCreate request) {
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              lockSource(execution.rootThread());
              verifySource(execution, true);
              checkLimits(execution, request.key());
              CreatedSession created = createSessionInMode(execution, request);
              CommandProgress progress =
                  placements
                      .commandByKey(created.threadId(), request.key())
                      .filter(item -> item.controlId() != null)
                      .orElseThrow(
                          () ->
                              DomainException.conflict(
                                  "DELEGATION_COMMAND_MISSING", "Accepted command is unavailable"));
              record(
                  execution,
                  request.key(),
                  created.threadId(),
                  progress.sequence(),
                  progress.controlId());
              Map<String, Object> result = new LinkedHashMap<>();
              result.put("sessionId", created.sessionId());
              result.put("threadId", created.threadId());
              result.put("commandSequence", progress.sequence());
              result.put("controlId", progress.controlId());
              result.put("key", request.key());
              return result;
            }));
  }

  private CreatedSession createSessionInMode(Execution execution, SessionCreate request) {
    if (request.cwd() == null || request.cwd().isEmpty()) {
      return createManaged(execution, request);
    }
    if (!access.canUseEnv(execution.actor(), request.environmentId(), execution.space())
        || !access.canUseAgent(execution.actor(), request.agentId(), execution.space())) {
      throw DomainException.notFound("session-assets", "Session assets are not available");
    }
    ChatSpaceSessionCreatedDTO created =
        sessionCreation.create(
            execution.actor(),
            execution.space(),
            request.key(),
            new ChatSpaceSessionCreateDTO(
                request.title(),
                null,
                request.environmentId(),
                request.cwd(),
                request.agentId(),
                textContents(request.message())));
    return new CreatedSession(created.sessionId(), created.threadId());
  }

  public Map<String, Object> threadBranch(Execution execution, Branch request) {
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              lockSource(execution.rootThread());
              verifySource(execution, true);
              ThreadState source = requirePublicThread(execution, request.threadId(), false);
              checkLimits(execution, request.key());
              if (!access.canUseAgent(execution.actor(), request.agentId(), execution.space())) {
                throw DomainException.notFound("agent", "Agent is not available in this space");
              }
              TurnReceipt receipt =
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
                          textContents(request.message())));
              record(
                  execution,
                  request.key(),
                  receipt.threadId(),
                  receipt.commandSequence(),
                  receipt.turnId());
              return receiptMap(
                  receipt.threadId(),
                  receipt.commandSequence(),
                  receipt.turnId(),
                  request.key(),
                  source.sessionId());
            }));
  }

  public Map<String, Object> threadSend(Execution execution, Send request) {
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              lockSource(execution.rootThread());
              verifySource(execution, true);
              ThreadState target = requirePublicThread(execution, request.threadId(), true);
              checkLimits(execution, request.key());
              if (request.agentId() != null
                  && !access.canUseAgent(execution.actor(), request.agentId(), execution.space())) {
                throw DomainException.notFound("agent", "Agent is not available in this space");
              }
              TurnReceipt receipt =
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
                              message(request.message())));
              record(
                  execution,
                  request.key(),
                  receipt.threadId(),
                  receipt.commandSequence(),
                  receipt.turnId());
              return receiptMap(
                  receipt.threadId(),
                  receipt.commandSequence(),
                  receipt.turnId(),
                  request.key(),
                  target.sessionId());
            }));
  }

  public Map<String, Object> threadStop(Execution execution, Stop request) {
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              verifySource(execution, false);
              ThreadState target = requirePublicThread(execution, request.threadId(), true);
              ledger
                  .findControl(
                      execution.rootThread(),
                      execution.actor(),
                      request.threadId(),
                      request.control())
                  .orElseThrow(
                      () ->
                          DomainException.forbidden(
                              "DISPATCH_NOT_OWNED", "Not a delegated control"));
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
            }));
  }

  /** Polls short autocommit reads without holding any transaction or database lock. */
  public Map<String, Object> threadWait(
      Execution execution, Wait request, BooleanSupplier authorized) {
    Entry owned =
        ledger
            .findCommand(
                execution.rootThread(), execution.actor(), request.threadId(), request.sequence())
            .filter(entry -> entry.spaceId().equals(execution.space()))
            .orElseThrow(
                () -> DomainException.forbidden("DISPATCH_NOT_OWNED", "Not a dispatched command"));
    long timeoutSeconds = Math.min(MAX_WAIT_SECONDS, Math.max(0L, request.timeoutSeconds()));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    while (true) {
      CommandProgress progress =
          placements
              .commandBySequence(owned.targetThreadId(), owned.targetSequence())
              .orElseThrow(() -> DomainException.notFound("command", "Command not found"));
      if (!"QUEUED".equals(progress.state())) {
        return waitMap(owned, progress, false);
      }
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0 || !authorized.getAsBoolean()) {
        return waitMap(owned, progress, remaining <= 0);
      }
      try {
        Thread.sleep(Math.min(POLL_MILLIS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining))));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return waitMap(owned, progress, false);
      }
    }
  }

  /**
   * Integration seam for the workspace-create slice's WorkspaceMode.MANAGED path. Until integrated,
   * MANAGED fails explicitly and never falls back to an EXISTING or source directory.
   */
  private CreatedSession createManaged(Execution execution, SessionCreate request) {
    throw DomainException.unavailable(
        "WORKSPACE_MANAGED_UNAVAILABLE", "MANAGED workspace creation is not integrated yet");
  }

  private void lockSource(UUID sourceThreadId) {
    jdbc.sql("select 1 from pg_advisory_xact_lock(hashtextextended(:key, 0))")
        .param("key", "chat-space-delegation:" + sourceThreadId)
        .query(Integer.class)
        .single();
  }

  private void verifySource(Execution execution, boolean dispatch) {
    UUID space = execution.space();
    UUID actor = execution.actor();
    if (relations.membership(space, actor).isEmpty() || (dispatch && !relations.isActive(space))) {
      throw DomainException.forbidden("SPACE_UNAVAILABLE", "Source space is not available");
    }
    ThreadState source = requirePublicThread(execution, execution.rootThread(), false);
    if (!source.sessionId().equals(execution.session()) || source.executionControl().isStopped()) {
      throw DomainException.forbidden("SOURCE_INVALID", "Source execution is not dispatchable");
    }
    TurnIdentity identity =
        runtime.getThreadStatuses(List.of(execution.rootThread())).stream()
            .findFirst()
            .map(ThreadStatus::activeTurn)
            .filter(turn -> turn.turnId().equals(execution.turnId()))
            .filter(turn -> turn.actorId().equals(actor) && turn.spaceId().equals(space))
            .filter(turn -> turn.delegationPath().isEmpty())
            .filter(turn -> !access.revoked(turn))
            .orElseThrow(
                () ->
                    DomainException.forbidden("SOURCE_INACTIVE", "Source execution is not active"));
    if (!placements.executionOwnedByRoot(
        execution.session(), execution.turnId(), execution.rootThread())) {
      throw DomainException.forbidden("SOURCE_NOT_ROOT", "Source execution is not a root turn");
    }
    if (ledger.isDelegatedTarget(execution.rootThread())) {
      throw DomainException.forbidden(
          "DELEGATION_DEPTH_EXCEEDED", "Delegated control targets cannot dispatch outward");
    }
    if (!agents.allowsDelegation(actor, identity.agent().agentId())) {
      throw DomainException.forbidden(
          "DELEGATION_NOT_ALLOWED", "Explicit owner delegation permission is required");
    }
  }

  private ThreadState requirePublicThread(Execution execution, UUID threadId, boolean forbidSelf) {
    if (forbidSelf && threadId.equals(execution.rootThread())) {
      throw DomainException.forbidden("SELF_DISPATCH_FORBIDDEN", "Cannot target the source Thread");
    }
    ThreadState thread =
        runtime.findThreadState(threadId).orElseThrow(() -> DomainException.notFound("thread"));
    if (thread.kind() != ThreadKind.USER
        || thread.parentThreadId() != null
        || !thread.id().equals(thread.rootThreadId())) {
      throw DomainException.forbidden("TARGET_NOT_PUBLIC", "Target is not a public root Thread");
    }
    relations
        .placement(thread.sessionId())
        .filter(placement -> placement.spaceId().equals(execution.space()))
        .orElseThrow(() -> DomainException.forbidden("TARGET_OUT_OF_SPACE", "Cross-space target"));
    return thread;
  }

  private void checkLimits(Execution execution, UUID commandKey) {
    if (ledger.findByKey(execution.rootThread(), commandKey).isPresent()) {
      return;
    }
    List<Entry> existing = ledger.listBySource(execution.rootThread());
    if (existing.size() >= MAX_DISPATCHES_PER_SOURCE) {
      throw DomainException.conflict(
          "DELEGATION_LIMIT_EXCEEDED", "Each source Thread may dispatch at most 8 items");
    }
    List<UUID> candidateIds = existing.stream().map(Entry::targetThreadId).distinct().toList();
    Map<UUID, UUID> activeByTarget = new LinkedHashMap<>();
    for (ThreadStatus status : runtime.getThreadStatuses(candidateIds)) {
      if (status.activeTurn() != null) {
        activeByTarget.put(status.thread().id(), status.activeTurn().turnId());
      }
    }
    long busyTargets =
        existing.stream()
            .filter(
                entry ->
                    Objects.equals(
                            activeByTarget.get(entry.targetThreadId()), entry.targetControlId())
                        || placements
                            .commandBySequence(entry.targetThreadId(), entry.targetSequence())
                            .map(progress -> "QUEUED".equals(progress.state()))
                            .orElse(false))
            .map(Entry::targetThreadId)
            .distinct()
            .count();
    if (busyTargets >= MAX_CONCURRENT_TARGETS) {
      throw DomainException.conflict(
          "DELEGATION_CONCURRENCY_EXCEEDED", "At most 4 delegated targets may run concurrently");
    }
  }

  private void record(
      Execution execution, UUID key, UUID targetThreadId, long sequence, UUID controlId) {
    Entry entry =
        new Entry(
            execution.rootThread(),
            key,
            execution.turnId(),
            execution.actor(),
            execution.space(),
            targetThreadId,
            sequence,
            controlId);
    ledger.insert(entry);
    Entry stored =
        ledger
            .findByKey(execution.rootThread(), key)
            .orElseThrow(
                () ->
                    DomainException.conflict("DELEGATION_RECORD_MISSING", "Record was not saved"));
    if (!stored.targetThreadId().equals(targetThreadId)
        || stored.targetSequence() != sequence
        || !stored.targetControlId().equals(controlId)) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Command key was already used for another target");
    }
  }

  private static Map<String, Object> receiptMap(
      UUID threadId, long sequence, UUID controlId, UUID key, UUID sessionId) {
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

  private static AgentMessage message(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private static List<HarnessUserMessageContentDTO> textContents(String text) {
    return List.of(new HarnessUserMessageContentDTO.TextDTO(text));
  }
}
