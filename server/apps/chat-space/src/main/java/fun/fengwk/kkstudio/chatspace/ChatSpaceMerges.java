package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatus;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatusDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.MergeThread;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.TurnEnd;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Previous;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Persists merge intent and both-Thread occupancy before host preparation, then reconciles
 * PREPARING and EXECUTING via affinity-free durable work. Host I/O never runs inside a database
 * transaction.
 */
@Service
public class ChatSpaceMerges {
  public static final String WORK_TYPE = ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE;
  static final int MAX_INSTRUCTIONS_CHARS = 8192;
  private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
  private static final Duration POLL_DELAY = Duration.ofSeconds(1);
  private static final Pattern STABLE_CODE = Pattern.compile("^[A-Z0-9]+(_[A-Z0-9]+)*$");
  private static final String COLUMNS =
      "id, space_id, session_id, actor_user_id, source_thread_id, target_thread_id, "
          + "source_head_entry_id, target_head_entry_id, source_commit, target_before, agent_id, "
          + "instructions, status, turn_id, command_sequence, target_after, reason, request_hash";

  private record MergeRow(
      UUID id,
      UUID spaceId,
      UUID sessionId,
      UUID actor,
      UUID sourceThreadId,
      UUID targetThreadId,
      UUID sourceHeadEntryId,
      UUID targetHeadEntryId,
      String sourceCommit,
      String targetBefore,
      UUID agentId,
      String instructions,
      ChatSpaceMergeStatus status,
      @Nullable UUID turnId,
      @Nullable Long commandSequence,
      @Nullable String targetAfter,
      @Nullable String reason,
      String requestHash) {}

  private record Outcome(ChatSpaceMergeStatus status, @Nullable String reason) {}

  private final JdbcClient jdbc;
  private final SpaceAccess access;
  private final HarnessTurnAuthorization authorization;
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final ObjectProvider<ThreadWorkspaces> workspaces;
  private final ObjectProvider<WorkspaceVersions> versions;
  private final ObjectProvider<EnvironmentHostQueries> hosts;
  private final ObjectProvider<WorkspaceMergeMaterials> materials;
  private final ObjectProvider<HarnessTurnSubmissionService> submissions;
  private final ChatSpaceThreadOperations operations;
  private final WorkspaceMergeRuntimeQuery threadQuery;
  private final DurableWorkStore work;
  private final TransactionTemplate writes;

  public ChatSpaceMerges(
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      SpaceAccess access,
      HarnessTurnAuthorization authorization,
      NotificationBus notifications,
      ObjectProvider<HarnessRuntime> runtimes,
      ObjectProvider<ThreadWorkspaces> workspaces,
      ObjectProvider<WorkspaceVersions> versions,
      ObjectProvider<EnvironmentHostQueries> hosts,
      ObjectProvider<WorkspaceMergeMaterials> materials,
      ObjectProvider<HarnessTurnSubmissionService> submissions,
      ChatSpaceThreadOperations operations) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.access = Objects.requireNonNull(access, "access");
    this.authorization = Objects.requireNonNull(authorization, "authorization");
    this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
    this.workspaces = Objects.requireNonNull(workspaces, "workspaces");
    this.versions = Objects.requireNonNull(versions, "versions");
    this.hosts = Objects.requireNonNull(hosts, "hosts");
    this.materials = Objects.requireNonNull(materials, "materials");
    this.submissions = Objects.requireNonNull(submissions, "submissions");
    this.operations = Objects.requireNonNull(operations, "operations");
    this.threadQuery = new WorkspaceMergeRuntimeQuery(jdbc);
    this.work = new DurableWorkStore(WORK_TYPE, jdbc, transactions, notifications);
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Idempotently admits a merge and returns PREPARING while durable work drives preparation. */
  public ChatSpaceMergeDTO start(
      UUID actor, UUID spaceId, UUID targetThreadId, UUID key, ChatSpaceMergeCreateDTO request) {
    validateRequest(actor, spaceId, targetThreadId, key, request);
    String requestHash = requestHash(actor, spaceId, targetThreadId, request);
    Optional<MergeRow> replay = findByKey(spaceId, key);
    if (replay.isPresent()) {
      return toDto(requireReplay(replay.get(), actor, requestHash));
    }

    Directory initialTarget = directory(targetThreadId);
    Directory initialSource = directory(request.sourceThreadId());
    UUID sessionId = initialTarget.sessionId();
    if (!sessionId.equals(initialSource.sessionId())
        || request.sourceThreadId().equals(targetThreadId)) {
      throw unsupported();
    }
    BranchSettings branch =
        runtimes
            .getObject()
            .findCurrentSettings(targetThreadId)
            .orElseThrow(() -> DomainException.notFound("thread"));
    UUID agentId = branch.agentId();
    UUID mergeId = UUID.randomUUID();
    try {
      MergeRow inserted =
          Objects.requireNonNull(
              writes.execute(
                  status -> {
                    Grant grant = authorization.lockStart(actor, targetThreadId, agentId, spaceId);
                    if (!spaceId.equals(grant.spaceId())) {
                      throw unsupported();
                    }
                    Directory target =
                        requireManagedDirectory(actor, spaceId, targetThreadId, sessionId);
                    Directory source =
                        requireManagedDirectory(
                            actor, spaceId, request.sourceThreadId(), sessionId);
                    if (!target.equals(initialTarget) || !source.equals(initialSource)) {
                      throw DomainException.conflict(
                          "WORKSPACE_PLACEMENT_CHANGED", "Workspace placement changed");
                    }
                    Map<UUID, MergeThread> threads =
                        byId(
                            threadQuery.lockThreads(
                                List.of(request.sourceThreadId(), targetThreadId)));
                    requirePublicThread(
                        threads.get(request.sourceThreadId()),
                        sessionId,
                        request.sourceHeadEntryId());
                    requirePublicThread(
                        threads.get(targetThreadId), sessionId, request.targetHeadEntryId());
                    Optional<MergeRow> concurrentReplay = findByKey(spaceId, key);
                    if (concurrentReplay.isPresent()) {
                      return requireReplay(concurrentReplay.get(), actor, requestHash);
                    }
                    operations.requireFree(request.sourceThreadId());
                    operations.requireFree(targetThreadId);
                    if (!isIdle(request.sourceThreadId()) || !isIdle(targetThreadId)) {
                      throw DomainException.conflict(
                          "WORKSPACE_THREAD_BUSY", "Source or target Thread is not idle");
                    }
                    WorkspaceVersions versionReader = versions.getObject();
                    String sourceCommit =
                        versionReader
                            .findCommit(sessionId, request.sourceHeadEntryId())
                            .filter(value -> !value.isBlank())
                            .orElseThrow(ChatSpaceMerges::commitUnavailable);
                    String targetBefore =
                        versionReader
                            .findCommit(sessionId, request.targetHeadEntryId())
                            .filter(value -> !value.isBlank())
                            .orElseThrow(ChatSpaceMerges::commitUnavailable);

                    operations.acquire(
                        actor,
                        spaceId,
                        mergeId,
                        ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE,
                        List.of(request.sourceThreadId(), targetThreadId));
                    jdbc.sql(
                            """
                            insert into chat_space_merge
                              (id, space_id, session_id, actor_user_id, idempotency_key, request_hash,
                               source_thread_id, target_thread_id, source_head_entry_id,
                               target_head_entry_id, source_commit, target_before, agent_id,
                               instructions, status)
                            values (:id, :space, :session, :actor, :key, :hash, :source, :target,
                                    :sourceHead, :targetHead, :sourceCommit, :targetBefore, :agent,
                                    :instructions, 'PREPARING')
                            """)
                        .param("id", mergeId)
                        .param("space", spaceId)
                        .param("session", sessionId)
                        .param("actor", actor)
                        .param("key", key)
                        .param("hash", requestHash)
                        .param("source", request.sourceThreadId())
                        .param("target", targetThreadId)
                        .param("sourceHead", request.sourceHeadEntryId())
                        .param("targetHead", request.targetHeadEntryId())
                        .param("sourceCommit", sourceCommit)
                        .param("targetBefore", targetBefore)
                        .param("agent", agentId)
                        .param("instructions", request.instructions())
                        .update();
                    work.request(mergeId);
                    return new MergeRow(
                        mergeId,
                        spaceId,
                        sessionId,
                        actor,
                        request.sourceThreadId(),
                        targetThreadId,
                        request.sourceHeadEntryId(),
                        request.targetHeadEntryId(),
                        sourceCommit,
                        targetBefore,
                        agentId,
                        request.instructions(),
                        ChatSpaceMergeStatus.PREPARING,
                        null,
                        null,
                        null,
                        null,
                        requestHash);
                  }));
      return toDto(inserted);
    } catch (DuplicateKeyException duplicate) {
      MergeRow existing = findByKey(spaceId, key).orElseThrow(ChatSpaceMerges::duplicateConflict);
      return toDto(requireReplay(existing, actor, requestHash));
    }
  }

  /** Returns latest active and latest ended merge for either side of a visible Thread. */
  public ChatSpaceMergeStatusDTO status(UUID actor, UUID spaceId, UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    Directory directory = directory(threadId);
    access
        .visiblePlacement(actor, directory.sessionId())
        .filter(placement -> spaceId.equals(placement.spaceId()))
        .orElseThrow(() -> DomainException.notFound("thread"));
    MergeThread thread =
        threadQuery.findThreads(List.of(threadId)).stream()
            .filter(MergeThread::isPublicRoot)
            .filter(candidate -> directory.sessionId().equals(candidate.sessionId()))
            .findFirst()
            .orElseThrow(() -> DomainException.notFound("thread"));
    if (!thread.sessionId().equals(directory.sessionId())) {
      throw DomainException.notFound("thread");
    }
    return new ChatSpaceMergeStatusDTO(
        queryOne(
                "and status in ('PREPARING', 'EXECUTING') order by created_at desc, id desc limit 1",
                spaceId,
                threadId)
            .map(ChatSpaceMerges::toDto)
            .orElse(null),
        queryOne(
                "and status in ('COMPLETED', 'STOPPED', 'FAILED') order by created_at desc, id desc limit 1",
                spaceId,
                threadId)
            .map(ChatSpaceMerges::toDto)
            .orElse(null));
  }

  public Optional<WorkClaim> claim() {
    return work.claimNext(UUID.randomUUID(), LEASE_DURATION);
  }

  public void release(WorkClaim claim) {
    work.releasePreservingDue(claim);
  }

  /** Reconciles one claimed merge; safe across nodes, crashes and repeated delivery. */
  public void dispatch(WorkClaim claim) {
    UUID id = claim.targetId();
    MergeRow current = findRow(id).orElse(null);
    if (current == null || current.status().isTerminal()) {
      work.delete(id);
      return;
    }
    try {
      if (current.status() == ChatSpaceMergeStatus.PREPARING) {
        reconcilePreparing(current, claim);
      } else {
        reconcileExecuting(current, claim);
      }
    } catch (RuntimeException failure) {
      try {
        rescheduleSafe(claim, POLL_DELAY);
      } catch (RuntimeException stillUnavailable) {
        // Database time-based lease expiry remains the fallback wake-up signal.
      }
    }
  }

  private void reconcilePreparing(MergeRow row, WorkClaim claim) {
    try {
      Directory target = directory(row.targetThreadId());
      if (!row.sessionId().equals(target.sessionId()) || target.mode() != WorkspaceMode.MANAGED) {
        throw DomainException.conflict(
            "WORKSPACE_PLACEMENT_CHANGED", "Target workspace placement changed");
      }
      EnvironmentHostQueries hostQueries = hosts.getObject();
      HostStamp stamp =
          hostQueries
              .ready(EnvironmentId.of(target.environmentId()))
              .orElseThrow(
                  () ->
                      DomainException.unavailable(
                          "WORKSPACE_HOST_UNAVAILABLE", "Target Environment host is unavailable"));
      WorkspaceMergeMaterials.Prepared prepared =
          materials
              .getObject()
              .prepare(
                  new TempExecutionTarget(
                      row.actor(),
                      row.spaceId(),
                      row.sessionId(),
                      target.environmentId(),
                      target.cwd()),
                  stamp,
                  row.sourceThreadId(),
                  row.sourceHeadEntryId(),
                  row.sourceCommit(),
                  row.targetThreadId(),
                  row.targetHeadEntryId(),
                  row.targetBefore(),
                  row.instructions(),
                  previous(row));
      hostQueries.requireCurrent(stamp);
      MergeRow stillPreparing = findRow(row.id()).orElse(null);
      if (stillPreparing == null || stillPreparing.status() != ChatSpaceMergeStatus.PREPARING) {
        if (stillPreparing == null || stillPreparing.status().isTerminal()) {
          work.delete(row.id());
        } else {
          rescheduleSafe(claim, POLL_DELAY);
        }
        return;
      }
      ExecutionSelection override = modelOverride(row);
      UUID commandKey =
          UUID.nameUUIDFromBytes(
              ("workspace-merge-turn:" + row.id()).getBytes(StandardCharsets.UTF_8));
      var message =
          new AgentMessage(
              AgentMessageRole.USER, List.of(new TextMessageContent(prepared.prompt())));
      submissions
          .getObject()
          .submitWorkspaceMerge(
              row.actor(),
              row.targetThreadId(),
              commandKey,
              row.targetHeadEntryId(),
              row.agentId(),
              override,
              message,
              submission -> recordReceipt(row.id(), submission));
      MergeRow after = findRow(row.id()).orElse(null);
      if (after == null || after.status().isTerminal()) {
        work.delete(row.id());
      } else {
        rescheduleSafe(claim, POLL_DELAY);
      }
    } catch (RuntimeException failure) {
      ChatSpaceMergeStatus status = markPreparationFailure(row.id(), stableReason(failure));
      if (status == ChatSpaceMergeStatus.EXECUTING) {
        rescheduleSafe(claim, POLL_DELAY);
      } else {
        work.delete(row.id());
      }
    }
  }

  private @Nullable ExecutionSelection modelOverride(MergeRow row) {
    return runtimes
        .getObject()
        .findCurrentSettings(row.targetThreadId())
        .filter(settings -> settings.agentId().equals(row.agentId()))
        .map(BranchSettings::execution)
        .orElse(null);
  }

  /** Runs inside HarnessTurnSubmissionService's acceptance transaction. */
  private TurnReceipt recordReceipt(UUID mergeId, Supplier<TurnReceipt> submission) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Merge receipt callback requires an active transaction");
    }
    MergeRow locked = lockRow(mergeId).orElseThrow(() -> DomainException.notFound("merge"));
    if (locked.status() == ChatSpaceMergeStatus.EXECUTING
        && locked.turnId() != null
        && locked.commandSequence() != null) {
      return new TurnReceipt(
          locked.sessionId(), locked.targetThreadId(), locked.commandSequence(), locked.turnId());
    }
    if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
      throw DomainException.conflict("WORKSPACE_MERGE_NOT_ACTIVE", "Merge is no longer active");
    }
    access
        .visiblePlacement(locked.actor(), locked.sessionId())
        .filter(placement -> locked.spaceId().equals(placement.spaceId()))
        .orElseThrow(() -> DomainException.notFound("session"));
    long operationRows =
        jdbc.sql("select count(*) from chat_space_thread_operation where operation_id = :operation")
            .param("operation", mergeId)
            .query(Long.class)
            .single();
    long matchingRows =
        jdbc.sql(
                """
                select count(*) from chat_space_thread_operation
                where operation_id = :operation and kind = :kind
                  and (thread_id = :source or thread_id = :target)
                """)
            .param("operation", mergeId)
            .param("kind", ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE)
            .param("source", locked.sourceThreadId())
            .param("target", locked.targetThreadId())
            .query(Long.class)
            .single();
    if (operationRows != 2 || matchingRows != 2) {
      throw DomainException.conflict(
          "WORKSPACE_OPERATION_CONFLICT", "Merge no longer owns both Threads");
    }

    TurnReceipt receipt = Objects.requireNonNull(submission.get(), "receipt");
    int updated =
        jdbc.sql(
                """
                update chat_space_merge
                set status = 'EXECUTING', turn_id = :turn, command_sequence = :sequence,
                    updated_at = current_timestamp
                where id = :id and status = 'PREPARING'
                """)
            .param("turn", receipt.turnId())
            .param("sequence", receipt.commandSequence())
            .param("id", mergeId)
            .update();
    if (updated != 1) {
      throw new IllegalStateException("Merge receipt update lost its locked row");
    }
    return receipt;
  }

  private void reconcileExecuting(MergeRow row, WorkClaim claim) {
    WorkspaceVersions versionReader = versions.getObject();
    if (row.turnId() == null || row.commandSequence() == null) {
      throw new IllegalStateException("EXECUTING merge lacks its dispatch receipt");
    }
    Optional<TurnEnd> end = threadQuery.findTurnEnd(row.targetThreadId(), row.turnId());
    if (end.isEmpty()) {
      if (threadQuery.isCommandCancelled(row.targetThreadId(), row.commandSequence())
          && isIdleForCompletion(row)) {
        String after =
            threadQuery.findThreads(List.of(row.targetThreadId())).stream()
                .findFirst()
                .flatMap(head -> versionReader.findCommit(row.sessionId(), head.headEntryId()))
                .orElse(null);
        finishExecuting(
            row.id(), new Outcome(ChatSpaceMergeStatus.STOPPED, "TARGET_STOPPED"), after);
      } else {
        rescheduleSafe(claim, POLL_DELAY);
      }
      return;
    }

    TurnEnd fact = end.get();
    Optional<String> commit = versionReader.findCommit(row.sessionId(), fact.entryId());
    boolean checkpointResolved =
        commit.isPresent()
            || versionReader.findMissingReason(row.sessionId(), fact.entryId()).isPresent();
    if (!checkpointResolved || !isIdleForCompletion(row)) {
      rescheduleSafe(claim, POLL_DELAY);
      return;
    }
    finishExecuting(row.id(), outcome(fact), commit.orElse(null));
  }

  private boolean isIdleForCompletion(MergeRow row) {
    return isIdle(row.sourceThreadId()) && isIdle(row.targetThreadId());
  }

  private void finishExecuting(UUID mergeId, Outcome outcome, @Nullable String targetAfter) {
    writes.executeWithoutResult(
        status -> {
          MergeRow locked = lockRow(mergeId).orElse(null);
          if (locked == null || locked.status() != ChatSpaceMergeStatus.EXECUTING) {
            return;
          }
          jdbc.sql(
                  """
                  update chat_space_merge
                  set status = :status, target_after = :targetAfter, reason = :reason,
                      updated_at = current_timestamp
                  where id = :id
                  """)
              .param("status", outcome.status().name())
              .param("targetAfter", targetAfter)
              .param("reason", outcome.reason())
              .param("id", mergeId)
              .update();
          operations.release(mergeId);
        });
    work.delete(mergeId);
  }

  @Nullable
  private ChatSpaceMergeStatus markPreparationFailure(UUID mergeId, String reason) {
    ChatSpaceMergeStatus status =
        writes.execute(
            tx -> {
              MergeRow locked = lockRow(mergeId).orElse(null);
              if (locked == null) {
                return null;
              }
              if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
                return locked.status();
              }
              jdbc.sql(
                      """
                      update chat_space_merge
                      set status = 'FAILED', reason = :reason, updated_at = current_timestamp
                      where id = :id
                      """)
                  .param("reason", stableCode(reason, "WORKSPACE_MERGE_PREPARE_FAILED"))
                  .param("id", mergeId)
                  .update();
              operations.release(mergeId);
              return ChatSpaceMergeStatus.FAILED;
            });
    return status;
  }

  private Optional<MergeRow> findByKey(UUID spaceId, UUID key) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_merge where space_id = :space and idempotency_key = :key")
        .param("space", spaceId)
        .param("key", key)
        .query(ChatSpaceMerges::map)
        .optional();
  }

  private Optional<MergeRow> findRow(UUID id) {
    return jdbc.sql("select " + COLUMNS + " from chat_space_merge where id = :id")
        .param("id", id)
        .query(ChatSpaceMerges::map)
        .optional();
  }

  private Optional<MergeRow> lockRow(UUID id) {
    return jdbc.sql("select " + COLUMNS + " from chat_space_merge where id = :id for update")
        .param("id", id)
        .query(ChatSpaceMerges::map)
        .optional();
  }

  private Optional<MergeRow> queryOne(String predicate, UUID spaceId, UUID threadId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_merge where space_id = :space"
                + " and (source_thread_id = :thread or target_thread_id = :thread) "
                + predicate)
        .param("space", spaceId)
        .param("thread", threadId)
        .query(ChatSpaceMerges::map)
        .optional();
  }

  private MergeRow requireReplay(MergeRow row, UUID actor, String requestHash) {
    if (!row.actor().equals(actor) || !row.requestHash().equals(requestHash)) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Idempotency key was already used for another request");
    }
    access
        .visiblePlacement(actor, row.sessionId())
        .filter(placement -> row.spaceId().equals(placement.spaceId()))
        .orElseThrow(() -> DomainException.notFound("thread"));
    return row;
  }

  private Previous previous(MergeRow row) {
    return jdbc.sql(
            """
            select source_commit, target_before, target_after, status from chat_space_merge
            where source_thread_id = :source and target_thread_id = :target and id <> :id
              and status in ('COMPLETED', 'STOPPED', 'FAILED')
            order by created_at desc, id desc limit 1
            """)
        .param("source", row.sourceThreadId())
        .param("target", row.targetThreadId())
        .param("id", row.id())
        .query(
            (rs, index) ->
                new Previous(
                    rs.getString("source_commit"),
                    rs.getString("target_before"),
                    rs.getString("target_after"),
                    rs.getString("status")))
        .optional()
        .orElse(null);
  }

  private Directory requireManagedDirectory(
      UUID actor, UUID spaceId, UUID threadId, UUID expectedSession) {
    Directory directory = directory(threadId);
    if (!expectedSession.equals(directory.sessionId())
        || directory.mode() != WorkspaceMode.MANAGED) {
      throw unsupported();
    }
    var placement =
        access
            .visiblePlacement(actor, directory.sessionId())
            .filter(candidate -> spaceId.equals(candidate.spaceId()))
            .orElseThrow(() -> DomainException.notFound("session"));
    if (!placement.environmentId().equals(directory.environmentId())
        || !access.canUseEnv(actor, directory.environmentId(), spaceId)) {
      throw DomainException.notFound("thread");
    }
    return directory;
  }

  private static void requirePublicThread(
      @Nullable MergeThread thread, UUID sessionId, UUID expectedHead) {
    if (thread == null) {
      throw DomainException.notFound("thread");
    }
    if (!thread.isPublicRoot() || !sessionId.equals(thread.sessionId())) {
      throw unsupported();
    }
    if (!expectedHead.equals(thread.headEntryId())) {
      throw DomainException.conflict("TURN_HEAD_CHANGED", "Thread history head no longer matches");
    }
  }

  private boolean isIdle(UUID threadId) {
    return runtimes.getObject().isTreeConverged(threadId)
        && !versions.getObject().isPending(threadId);
  }

  private Directory directory(UUID threadId) {
    return workspaces
        .getObject()
        .find(threadId)
        .orElseThrow(() -> DomainException.notFound("thread"));
  }

  private static Map<UUID, MergeThread> byId(List<MergeThread> threads) {
    Map<UUID, MergeThread> map = new HashMap<>();
    for (MergeThread thread : threads) {
      map.put(thread.id(), thread);
    }
    return map;
  }

  private void rescheduleSafe(WorkClaim claim, Duration delay) {
    try {
      work.reschedule(claim, delay);
    } catch (IllegalArgumentException lostLease) {
      work.request(claim.targetId(), delay, null);
    }
  }

  private static Outcome outcome(TurnEnd end) {
    String reason = stableCode(end.reason(), null);
    return switch (end.outcome()) {
      case COMPLETED -> new Outcome(ChatSpaceMergeStatus.COMPLETED, null);
      case STOPPED, CANCELLED -> new Outcome(
          ChatSpaceMergeStatus.STOPPED, reason == null ? "TARGET_STOPPED" : reason);
      case FAILED -> new Outcome(
          ChatSpaceMergeStatus.FAILED, reason == null ? "TURN_FAILED" : reason);
    };
  }

  private static String stableReason(Throwable failure) {
    if (failure instanceof DomainException domain) {
      String reason = domain.reason() == null ? domain.code().name() : domain.reason();
      return stableCode(reason, "WORKSPACE_MERGE_PREPARE_FAILED");
    }
    return "WORKSPACE_MERGE_PREPARE_FAILED";
  }

  private static String stableCode(@Nullable String value, @Nullable String fallback) {
    return value != null && value.length() <= 128 && STABLE_CODE.matcher(value).matches()
        ? value
        : fallback;
  }

  private static String requestHash(
      UUID actor, UUID spaceId, UUID targetThreadId, ChatSpaceMergeCreateDTO request) {
    String canonical =
        actor
            + "\n"
            + spaceId
            + "\n"
            + targetThreadId
            + "\n"
            + request.sourceThreadId()
            + "\n"
            + request.sourceHeadEntryId()
            + "\n"
            + request.targetHeadEntryId()
            + "\n"
            + request.instructions();
    return Sha256.hex(canonical.getBytes(StandardCharsets.UTF_8));
  }

  private static void validateRequest(
      UUID actor,
      UUID spaceId,
      UUID targetThreadId,
      UUID key,
      @Nullable ChatSpaceMergeCreateDTO request) {
    if (actor == null
        || spaceId == null
        || targetThreadId == null
        || key == null
        || request == null) {
      throw DomainException.validationReason(
          "INVALID_ARGUMENT", "Merge request fields are required");
    }
    if (request.sourceThreadId() == null
        || request.sourceHeadEntryId() == null
        || request.targetHeadEntryId() == null) {
      throw DomainException.validationReason(
          "INVALID_ARGUMENT", "Source thread and both expected heads are required");
    }
    if (request.sourceThreadId().equals(targetThreadId)) {
      throw DomainException.validation("sourceThreadId", "Source and target must differ");
    }
    String instructions = request.instructions();
    if (instructions == null
        || instructions.isBlank()
        || instructions.length() > MAX_INSTRUCTIONS_CHARS) {
      throw DomainException.validation(
          "instructions", "instructions must be non-blank and at most 8192 UTF-16 characters");
    }
  }

  private static MergeRow map(ResultSet rs, int row) throws SQLException {
    return new MergeRow(
        rs.getObject("id", UUID.class),
        rs.getObject("space_id", UUID.class),
        rs.getObject("session_id", UUID.class),
        rs.getObject("actor_user_id", UUID.class),
        rs.getObject("source_thread_id", UUID.class),
        rs.getObject("target_thread_id", UUID.class),
        rs.getObject("source_head_entry_id", UUID.class),
        rs.getObject("target_head_entry_id", UUID.class),
        rs.getString("source_commit"),
        rs.getString("target_before"),
        rs.getObject("agent_id", UUID.class),
        rs.getString("instructions"),
        ChatSpaceMergeStatus.valueOf(rs.getString("status")),
        rs.getObject("turn_id", UUID.class),
        rs.getObject("command_sequence", Long.class),
        rs.getString("target_after"),
        rs.getString("reason"),
        rs.getString("request_hash"));
  }

  private static ChatSpaceMergeDTO toDto(MergeRow row) {
    return new ChatSpaceMergeDTO(
        row.id(),
        row.sourceThreadId(),
        row.targetThreadId(),
        row.status(),
        row.sourceCommit(),
        row.targetBefore(),
        row.targetAfter(),
        row.reason());
  }

  private static DomainException unsupported() {
    return DomainException.conflict(
        "WORKSPACE_MERGE_UNSUPPORTED", "Merge requires two public roots in one managed Session");
  }

  private static DomainException commitUnavailable() {
    return DomainException.conflict(
        "WORKSPACE_COMMIT_UNAVAILABLE", "Fixed workspace checkpoint commit is unavailable");
  }

  private static DomainException duplicateConflict() {
    return DomainException.conflict(
        "WORKSPACE_OPERATION_CONFLICT", "Concurrent merge changed Thread occupancy");
  }
}
