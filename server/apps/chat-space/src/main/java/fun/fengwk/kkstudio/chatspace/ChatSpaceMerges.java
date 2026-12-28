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
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.MergeCommand;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.MergeThread;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.PathBoundary;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Prepared;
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
 * Durable workspace merge admission and reconciliation. Occupancy and merge intent commit before
 * host I/O; every state transition, occupancy release and mailbox completion is fenced by the exact
 * WorkClaim row lock in the same short database transaction.
 */
@Service
public class ChatSpaceMerges {
  public static final String WORK_TYPE = ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE;
  static final int MAX_INSTRUCTIONS_CHARS = 8192;
  static final int MAX_PREPARE_ATTEMPTS = 3;
  private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
  private static final Duration POLL_DELAY = Duration.ofSeconds(1);
  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
  private static final Pattern STABLE_CODE = Pattern.compile("^[A-Z0-9]+(_[A-Z0-9]+)*$");
  private static final Pattern SHA_HEX = Pattern.compile("^(?:[0-9a-f]{40}|[0-9a-f]{64})$");
  private static final System.Logger LOGGER = System.getLogger(ChatSpaceMerges.class.getName());
  private static final String COLUMNS =
      "id, space_id, session_id, actor_user_id, source_thread_id, target_thread_id, "
          + "source_head_entry_id, target_head_entry_id, source_commit, target_before, target_after, "
          + "agent_id, instructions, status, control_id, prepare_attempt, reason, request_hash";

  private record MergeRow(
      UUID id,
      UUID spaceId,
      UUID sessionId,
      UUID actor,
      UUID sourceThreadId,
      UUID targetThreadId,
      UUID sourceHeadEntryId,
      UUID targetHeadEntryId,
      @Nullable String sourceCommit,
      @Nullable String targetBefore,
      @Nullable String targetAfter,
      UUID agentId,
      String instructions,
      ChatSpaceMergeStatus status,
      @Nullable UUID controlId,
      int prepareAttempt,
      @Nullable String reason,
      String requestHash) {}

  private record Outcome(ChatSpaceMergeStatus status, @Nullable String reason) {}

  /** Expected control-flow abort when the exact lease is no longer owned; never reaches workers. */
  private static final class LeaseLostException extends RuntimeException {}

  private final JdbcClient jdbc;
  private final SpaceAccess access;
  private final HarnessTurnAuthorization authorization;
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final ObjectProvider<ThreadWorkspaces> workspaces;
  private final ObjectProvider<WorkspaceVersions> versions;
  private final ObjectProvider<EnvironmentHostQueries> hosts;
  private final ObjectProvider<HostWorkspace> hostWorkspaces;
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
      ObjectProvider<HostWorkspace> hostWorkspaces,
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
    this.hostWorkspaces = Objects.requireNonNull(hostWorkspaces, "hostWorkspaces");
    this.materials = Objects.requireNonNull(materials, "materials");
    this.submissions = Objects.requireNonNull(submissions, "submissions");
    this.operations = Objects.requireNonNull(operations, "operations");
    this.threadQuery = new WorkspaceMergeRuntimeQuery(jdbc);
    this.work = new DurableWorkStore(WORK_TYPE, jdbc, transactions, notifications);
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Idempotently admits a merge and returns PREPARING while durable work fixes snapshots. */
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
    UUID agentId =
        runtimes
            .getObject()
            .findCurrentSettings(targetThreadId)
            .orElseThrow(() -> DomainException.notFound("thread"))
            .agentId();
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
                    BranchSettings currentAgent =
                        runtimes
                            .getObject()
                            .findCurrentSettings(targetThreadId)
                            .orElseThrow(() -> DomainException.notFound("thread"));
                    if (!agentId.equals(currentAgent.agentId())) {
                      throw DomainException.conflict(
                          "TURN_SELECTION_CHANGED", "Target Agent changed during merge admission");
                    }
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
                               target_head_entry_id, agent_id, instructions, status)
                            values (:id, :space, :session, :actor, :key, :hash, :source, :target,
                                    :sourceHead, :targetHead, :agent, :instructions, 'PREPARING')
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
                        null,
                        null,
                        null,
                        agentId,
                        request.instructions(),
                        ChatSpaceMergeStatus.PREPARING,
                        null,
                        0,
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
    threadQuery.findThreads(List.of(threadId)).stream()
        .filter(MergeThread::isPublicRoot)
        .filter(candidate -> directory.sessionId().equals(candidate.sessionId()))
        .findFirst()
        .orElseThrow(() -> DomainException.notFound("thread"));
    return new ChatSpaceMergeStatusDTO(
        queryOne(
                "and status in ('PREPARING', 'EXECUTING')",
                spaceId,
                directory.sessionId(),
                threadId)
            .map(ChatSpaceMerges::toDto)
            .orElse(null),
        queryOne(
                "and status in ('COMPLETED', 'STOPPED', 'FAILED')",
                spaceId,
                directory.sessionId(),
                threadId)
            .map(ChatSpaceMerges::toDto)
            .orElse(null));
  }

  public Optional<WorkClaim> claim() {
    return work.claimNext(UUID.randomUUID(), LEASE_DURATION);
  }

  /** Hands back an unstarted claim through the WorkClaim-fenced release contract. */
  public void release(WorkClaim claim) {
    work.releasePreservingDue(claim);
  }

  /** Reconciles one claimed merge; only the exact live lease owner may write or release. */
  public void dispatch(WorkClaim claim) {
    UUID id = claim.targetId();
    MergeRow current = findRow(id).orElse(null);
    if (current == null || current.status().isTerminal()) {
      finishOrCleanMailbox(claim, id, true);
      return;
    }
    if (current.status() == ChatSpaceMergeStatus.PREPARING) {
      try {
        reconcilePreparing(current, claim);
      } catch (LeaseLostException lost) {
        // A newer lease owner reconciles; this worker performs no writes, dispatch or release.
        return;
      } catch (DomainException failure) {
        boolean temporary = failure.code() == DomainErrorCode.UNAVAILABLE;
        handlePreparationFailure(
            current, claim, temporary, stableCode(failure.reason(), failure.code().name()));
      } catch (RuntimeException failure) {
        logFault("preparation failed", id, failure);
        handlePreparationFailure(current, claim, true, "WORKSPACE_MERGE_PREPARE_FAILED");
      }
    } else {
      try {
        reconcileExecuting(current, claim);
      } catch (LeaseLostException lost) {
        return;
      } catch (RuntimeException failure) {
        logFault("completion reconciliation deferred to lease recovery", id, failure);
        // Existing durable_work lease expiry owns temporary/unknown failure redelivery.
      }
    }
  }

  private void reconcilePreparing(MergeRow initial, WorkClaim claim) {
    MergeRow current = initial;
    if (current.sourceCommit() == null || current.targetBefore() == null) {
      MergeRow checked = verifyPreparation(current, claim, false);
      if (checked.status() != ChatSpaceMergeStatus.PREPARING) {
        advanceMailboxOwned(claim, checked);
        return;
      }
      Directory target = requireDirectory(checked.targetThreadId(), checked.sessionId());
      HostStamp stamp = readyHost(target);
      HostWorkspace hostWorkspace = hostWorkspaces.getObject();
      if (!ownsLease(claim)) {
        throw new LeaseLostException();
      }
      String sourceCommit =
          requireSnapshotCommit(
              hostWorkspace.snapshot(
                  new HostWorkspace.Target(stamp, checked.sessionId(), checked.sourceThreadId()),
                  snapshotKey("source", checked.id())));
      hostWorkspacesReadyCheck(stamp);
      if (!ownsLease(claim)) {
        throw new LeaseLostException();
      }
      String targetCommit =
          requireSnapshotCommit(
              hostWorkspace.snapshot(
                  new HostWorkspace.Target(stamp, checked.sessionId(), checked.targetThreadId()),
                  snapshotKey("target", checked.id())));
      hostWorkspacesReadyCheck(stamp);
      MergeRow persisted = persistSnapshotsOwned(claim, checked, sourceCommit, targetCommit);
      if (persisted.status() != ChatSpaceMergeStatus.PREPARING) {
        advanceMailboxOwned(claim, persisted);
        return;
      }
      current = persisted;
    }

    // Mandatory authorization/occupancy/head/idle gate immediately before reading materials.
    MergeRow beforeMaterials = verifyPreparation(current, claim, true);
    if (beforeMaterials.status() != ChatSpaceMergeStatus.PREPARING) {
      advanceMailboxOwned(claim, beforeMaterials);
      return;
    }
    Directory target =
        requireDirectory(beforeMaterials.targetThreadId(), beforeMaterials.sessionId());
    HostStamp stamp = readyHost(target);
    if (!ownsLease(claim)) {
      throw new LeaseLostException();
    }
    String sourceCommit = Objects.requireNonNull(beforeMaterials.sourceCommit(), "sourceCommit");
    String targetBefore = Objects.requireNonNull(beforeMaterials.targetBefore(), "targetBefore");
    Prepared prepared =
        materials
            .getObject()
            .prepare(
                new TempExecutionTarget(
                    beforeMaterials.actor(),
                    beforeMaterials.spaceId(),
                    beforeMaterials.sessionId(),
                    target.environmentId(),
                    target.cwd()),
                stamp,
                beforeMaterials.sourceThreadId(),
                beforeMaterials.sourceHeadEntryId(),
                sourceCommit,
                beforeMaterials.targetThreadId(),
                beforeMaterials.targetHeadEntryId(),
                targetBefore,
                beforeMaterials.instructions(),
                previous(beforeMaterials));
    hostWorkspacesReadyCheck(stamp);
    if (!ownsLease(claim)) {
      throw new LeaseLostException();
    }

    var message =
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(prepared.prompt())));
    submissions
        .getObject()
        .submitWorkspaceMerge(
            beforeMaterials.actor(),
            beforeMaterials.targetThreadId(),
            commandKeyForMerge(beforeMaterials.id()),
            beforeMaterials.targetHeadEntryId(),
            beforeMaterials.agentId(),
            modelOverride(beforeMaterials),
            message,
            submission -> recordReceipt(claim, beforeMaterials.id(), submission));
    MergeRow after = findRow(beforeMaterials.id()).orElse(null);
    if (after == null) {
      throw new IllegalStateException("Merge row missing after accepted dispatch");
    }
    advanceMailboxOwned(claim, after);
  }

  /**
   * Locks product authorization first, then Thread rows, Work row and merge row. No host I/O occurs
   * in this transaction; it rechecks heads (any Entry kind), selected Agent, occupancy and
   * idle/pending.
   */
  private MergeRow verifyPreparation(MergeRow seed, WorkClaim claim, boolean requireCommits) {
    return Objects.requireNonNull(
        writes.execute(
            tx -> {
              Grant grant =
                  authorization.lockStart(
                      seed.actor(), seed.targetThreadId(), seed.agentId(), seed.spaceId());
              if (!seed.spaceId().equals(grant.spaceId())) {
                throw unsupported();
              }
              requireManagedDirectory(
                  seed.actor(), seed.spaceId(), seed.sourceThreadId(), seed.sessionId());
              requireManagedDirectory(
                  seed.actor(), seed.spaceId(), seed.targetThreadId(), seed.sessionId());
              List<MergeThread> threads =
                  threadQuery.lockThreads(List.of(seed.sourceThreadId(), seed.targetThreadId()));
              var ownedWork = work.lockClaimed(claim);
              if (ownedWork.isEmpty()) {
                throw new LeaseLostException();
              }
              work.renew(claim, LEASE_DURATION);
              MergeRow locked = lockRow(seed.id()).orElseThrow(() -> new LeaseLostException());
              if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
                return locked;
              }
              Map<UUID, MergeThread> byId = byId(threads);
              requirePublicThread(
                  byId.get(locked.sourceThreadId()),
                  locked.sessionId(),
                  locked.sourceHeadEntryId());
              requirePublicThread(
                  byId.get(locked.targetThreadId()),
                  locked.sessionId(),
                  locked.targetHeadEntryId());
              if (!hasMergeOccupancy(locked)) {
                throw DomainException.conflict(
                    "THREAD_OPERATION_CONFLICT", "Merge no longer occupies both Threads");
              }
              access
                  .visiblePlacement(locked.actor(), locked.sessionId())
                  .filter(placement -> locked.spaceId().equals(placement.spaceId()))
                  .orElseThrow(() -> DomainException.notFound("session"));
              UUID selectedAgent =
                  runtimes
                      .getObject()
                      .findCurrentSettings(locked.targetThreadId())
                      .orElseThrow(() -> DomainException.notFound("thread"))
                      .agentId();
              if (!locked.agentId().equals(selectedAgent)) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Target Agent changed before merge step");
              }
              if (requireCommits
                  && (locked.sourceCommit() == null || locked.targetBefore() == null)) {
                throw new IllegalStateException("Merge commits not persisted after snapshot");
              }
              if (!isIdle(locked.sourceThreadId()) || !isIdle(locked.targetThreadId())) {
                throw DomainException.conflict(
                    "WORKSPACE_THREAD_BUSY", "Source or target Thread is not idle");
              }
              return locked;
            }));
  }

  private MergeRow persistSnapshotsOwned(
      WorkClaim claim, MergeRow seed, String sourceCommit, String targetCommit) {
    return Objects.requireNonNull(
        writes.execute(
            tx -> {
              threadQuery.lockThreads(List.of(seed.sourceThreadId(), seed.targetThreadId()));
              if (work.lockClaimed(claim).isEmpty()) {
                throw new LeaseLostException();
              }
              MergeRow locked = lockRow(seed.id()).orElseThrow(() -> new LeaseLostException());
              if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
                return locked;
              }
              if (!hasMergeOccupancy(locked)) {
                throw DomainException.conflict(
                    "THREAD_OPERATION_CONFLICT",
                    "Merge lost Thread occupancy before snapshot commit");
              }
              Map<UUID, MergeThread> threads =
                  byId(
                      threadQuery.findThreads(
                          List.of(locked.sourceThreadId(), locked.targetThreadId())));
              requirePublicThread(
                  threads.get(locked.sourceThreadId()),
                  locked.sessionId(),
                  locked.sourceHeadEntryId());
              requirePublicThread(
                  threads.get(locked.targetThreadId()),
                  locked.sessionId(),
                  locked.targetHeadEntryId());
              if (locked.sourceCommit() != null || locked.targetBefore() != null) {
                if (!sourceCommit.equals(locked.sourceCommit())
                    || !targetCommit.equals(locked.targetBefore())) {
                  throw DomainException.conflict(
                      "WORKSPACE_COMMIT_UNAVAILABLE", "Merge snapshots differ from recorded facts");
                }
                return locked;
              }
              jdbc.sql(
                      """
                      update chat_space_merge
                      set source_commit = :sourceCommit, target_before = :targetBefore,
                          updated_at = current_timestamp
                      where id = :id and status = 'PREPARING'
                      """)
                  .param("sourceCommit", sourceCommit)
                  .param("targetBefore", targetCommit)
                  .param("id", locked.id())
                  .update();
              return findRow(locked.id()).orElseThrow();
            }));
  }

  /**
   * Runs inside HarnessTurnSubmissionService's acceptance transaction. Work row lock is held
   * through commit so lease expiry or another claim cannot interleave between the check and
   * TurnAdmission.
   */
  private void recordReceipt(WorkClaim claim, UUID mergeId, Supplier<TurnReceipt> submission) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Merge acceptance callback requires an active transaction");
    }
    MergeRow seed = findRow(mergeId).orElseThrow(() -> new LeaseLostException());
    Grant grant =
        authorization.lockStart(
            seed.actor(), seed.targetThreadId(), seed.agentId(), seed.spaceId());
    if (!seed.spaceId().equals(grant.spaceId())) {
      throw unsupported();
    }
    List<MergeThread> threads =
        threadQuery.lockThreads(List.of(seed.sourceThreadId(), seed.targetThreadId()));
    var ownedWork = work.lockClaimed(claim);
    if (ownedWork.isEmpty()) {
      throw new LeaseLostException();
    }
    work.renew(claim, LEASE_DURATION);
    MergeRow locked = lockRow(mergeId).orElseThrow(() -> new LeaseLostException());
    if (locked.status() == ChatSpaceMergeStatus.EXECUTING && locked.controlId() != null) {
      return;
    }
    if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
      throw DomainException.conflict("WORKSPACE_MERGE_NOT_ACTIVE", "Merge is no longer preparing");
    }
    Map<UUID, MergeThread> byId = byId(threads);
    requirePublicThread(
        byId.get(locked.sourceThreadId()), locked.sessionId(), locked.sourceHeadEntryId());
    requirePublicThread(
        byId.get(locked.targetThreadId()), locked.sessionId(), locked.targetHeadEntryId());
    if (!hasMergeOccupancy(locked)
        || locked.sourceCommit() == null
        || locked.targetBefore() == null) {
      throw DomainException.conflict(
          "THREAD_OPERATION_CONFLICT", "Merge snapshots or occupancy changed before dispatch");
    }
    access
        .visiblePlacement(locked.actor(), locked.sessionId())
        .filter(placement -> locked.spaceId().equals(placement.spaceId()))
        .orElseThrow(() -> DomainException.notFound("session"));
    if (!isIdle(locked.sourceThreadId()) || !isIdle(locked.targetThreadId())) {
      throw DomainException.conflict("WORKSPACE_THREAD_BUSY", "Thread became busy before dispatch");
    }
    UUID selectedAgent =
        runtimes
            .getObject()
            .findCurrentSettings(locked.targetThreadId())
            .orElseThrow(() -> DomainException.notFound("thread"))
            .agentId();
    if (!locked.agentId().equals(selectedAgent)) {
      throw DomainException.conflict(
          "TURN_SELECTION_CHANGED", "Target Agent changed before dispatch");
    }

    TurnReceipt receipt = Objects.requireNonNull(submission.get(), "receipt");
    if (!locked.targetThreadId().equals(receipt.threadId())
        || !locked.sessionId().equals(receipt.sessionId())) {
      throw new IllegalStateException("Merge receipt target does not match merge thread");
    }
    int updated =
        jdbc.sql(
                """
                update chat_space_merge
                set status = 'EXECUTING', control_id = :control, updated_at = current_timestamp
                where id = :id and status = 'PREPARING'
                """)
            .param("control", receipt.turnId())
            .param("id", locked.id())
            .update();
    if (updated != 1) {
      throw new IllegalStateException("Merge receipt transition failed under row lock");
    }
  }

  /**
   * Checks idle/pending, both Thread locks and the target path in one transaction, then settles
   * merge, occupancy and Work atomically under the WorkClaim lock. Never settles an earlier T1 over
   * later work.
   */
  private void reconcileExecuting(MergeRow seed, WorkClaim claim) {
    writes.executeWithoutResult(
        tx -> {
          Map<UUID, MergeThread> threads =
              byId(
                  threadQuery.lockThreadsForShare(
                      List.of(seed.sourceThreadId(), seed.targetThreadId())));
          if (work.lockClaimed(claim).isEmpty()) {
            return;
          }
          MergeRow locked = lockRow(seed.id()).orElse(null);
          if (locked == null) {
            operations.release(seed.id());
            work.complete(claim);
            return;
          }
          if (locked.status().isTerminal()) {
            operations.release(seed.id());
            work.complete(claim);
            return;
          }
          if (locked.status() != ChatSpaceMergeStatus.EXECUTING || locked.controlId() == null) {
            return;
          }
          MergeThread targetThread = threads.get(locked.targetThreadId());
          boolean idle =
              targetThread != null
                  && isIdle(locked.sourceThreadId())
                  && isIdle(locked.targetThreadId());
          if (!idle) {
            work.reschedule(claim, POLL_DELAY);
            return;
          }

          Optional<MergeCommand> command =
              threadQuery.findCommand(locked.targetThreadId(), commandKeyForMerge(locked.id()));
          if (command.isEmpty()) {
            logFault("accepted merge command missing", locked.id(), null);
            settleInTransaction(
                locked,
                claim,
                ChatSpaceMergeStatus.FAILED,
                null,
                "WORKSPACE_MERGE_COMMAND_MISSING");
            return;
          }
          MergeCommand state = command.get();
          if (state.cancelled() && !state.applied()) {
            PathBoundary stopBoundary =
                state.stopRequestId() == null
                    ? null
                    : threadQuery
                        .findStopBoundary(locked.targetThreadId(), state.stopRequestId())
                        .orElse(null);
            String reason =
                stopBoundary != null ? stableCode(stopBoundary.reason(), "USER_STOP") : "USER_STOP";
            String targetAfter =
                checkpointAfter(
                    locked, stopBoundary == null ? null : stopBoundary.checkpointEntryId());
            settleInTransaction(locked, claim, ChatSpaceMergeStatus.STOPPED, targetAfter, reason);
            return;
          }
          if (!state.applied() || state.appliedEntryId() == null) {
            logFault("merge command idle but unapplied", locked.id(), null);
            settleInTransaction(
                locked,
                claim,
                ChatSpaceMergeStatus.FAILED,
                null,
                "WORKSPACE_MERGE_COMMAND_NOT_APPLIED");
            return;
          }
          if (!threadQuery.isOnTargetPath(locked.targetThreadId(), state.appliedEntryId())) {
            logFault("merge start not on target current path", locked.id(), null);
            settleInTransaction(
                locked, claim, ChatSpaceMergeStatus.FAILED, null, "WORKSPACE_MERGE_PATH_CHANGED");
            return;
          }

          PathBoundary boundary =
              threadQuery
                  .findLatestControlBoundary(locked.targetThreadId(), locked.controlId())
                  .orElse(null);
          if (boundary == null) {
            logFault("merge terminal boundary missing on idle thread", locked.id(), null);
            settleInTransaction(
                locked,
                claim,
                ChatSpaceMergeStatus.FAILED,
                null,
                "WORKSPACE_MERGE_BOUNDARY_MISSING");
            return;
          }
          Outcome outcome = outcome(boundary, targetThread);
          String targetAfter = checkpointAfter(locked, boundary.checkpointEntryId());
          settleInTransaction(locked, claim, outcome.status(), targetAfter, outcome.reason());
        });
  }

  private String checkpointAfter(MergeRow locked, @Nullable UUID checkpointEntryId) {
    if (checkpointEntryId == null) {
      return locked.targetBefore();
    }
    return versions
        .getObject()
        .findSnapshot(locked.sessionId(), checkpointEntryId)
        .map(WorkspaceVersions.Snapshot::commitId)
        .orElse(null);
  }

  private void settleInTransaction(
      MergeRow locked,
      WorkClaim claim,
      ChatSpaceMergeStatus status,
      @Nullable String targetAfter,
      @Nullable String reason) {
    String stableReason = status.isTerminal() ? outcomeReason(status, reason) : null;
    int updated =
        jdbc.sql(
                """
                update chat_space_merge
                set status = :status, target_after = :targetAfter, reason = :reason,
                    updated_at = current_timestamp
                where id = :id and status = 'EXECUTING'
                """)
            .param("status", status.name())
            .param("targetAfter", targetAfter)
            .param("reason", stableReason)
            .param("id", locked.id())
            .update();
    if (updated != 1) {
      throw new IllegalStateException("Merge completion transition lost locked row");
    }
    operations.release(locked.id());
    work.complete(claim);
  }

  private void advanceMailboxOwned(WorkClaim claim, MergeRow locked) {
    writes.executeWithoutResult(
        tx -> {
          if (work.lockClaimed(claim).isEmpty()) {
            return;
          }
          MergeRow current = lockRow(locked.id()).orElse(null);
          if (current == null || current.status().isTerminal()) {
            operations.release(locked.id());
            work.complete(claim);
          } else if (current.status() == ChatSpaceMergeStatus.EXECUTING) {
            work.reschedule(claim, POLL_DELAY);
          }
        });
  }

  private void finishOrCleanMailbox(WorkClaim claim, UUID mergeId, boolean releaseOccupancy) {
    writes.executeWithoutResult(
        tx -> {
          if (work.lockClaimed(claim).isEmpty()) {
            return;
          }
          if (releaseOccupancy) {
            operations.release(mergeId);
          }
          work.complete(claim);
        });
  }

  private void handlePreparationFailure(
      MergeRow seed, WorkClaim claim, boolean retryable, String failureReason) {
    writes.executeWithoutResult(
        tx -> {
          threadQuery.lockThreadsForShare(List.of(seed.sourceThreadId(), seed.targetThreadId()));
          if (work.lockClaimed(claim).isEmpty()) {
            return;
          }
          MergeRow locked = lockRow(seed.id()).orElse(null);
          if (locked == null) {
            operations.release(seed.id());
            work.complete(claim);
            return;
          }
          if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
            if (locked.status().isTerminal()) {
              operations.release(seed.id());
              work.complete(claim);
            }
            return;
          }
          int attempts = locked.prepareAttempt() + 1;
          String reason = stableCode(failureReason, "WORKSPACE_MERGE_PREPARE_FAILED");
          if (retryable && attempts < MAX_PREPARE_ATTEMPTS) {
            jdbc.sql(
                    """
                    update chat_space_merge set prepare_attempt = :attempt, updated_at = current_timestamp
                    where id = :id and status = 'PREPARING'
                    """)
                .param("attempt", attempts)
                .param("id", locked.id())
                .update();
            work.reschedule(claim, RETRY_DELAY);
            return;
          }
          jdbc.sql(
                  """
                  update chat_space_merge
                  set status = 'FAILED', reason = :reason, updated_at = current_timestamp
                  where id = :id and status = 'PREPARING'
                  """)
              .param("reason", reason)
              .param("id", locked.id())
              .update();
          operations.release(locked.id());
          work.complete(claim);
        });
  }

  private boolean ownsLease(WorkClaim claim) {
    return Boolean.TRUE.equals(writes.execute(tx -> work.lockClaimed(claim).isPresent()));
  }

  private boolean hasMergeOccupancy(MergeRow row) {
    long total =
        jdbc.sql("select count(*) from chat_space_thread_operation where operation_id = :operation")
            .param("operation", row.id())
            .query(Long.class)
            .single();
    long matching =
        jdbc.sql(
                """
                select count(*) from chat_space_thread_operation
                where operation_id = :operation and kind = :kind
                  and (thread_id = :source or thread_id = :target)
                """)
            .param("operation", row.id())
            .param("kind", ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE)
            .param("source", row.sourceThreadId())
            .param("target", row.targetThreadId())
            .query(Long.class)
            .single();
    return total == 2 && matching == 2;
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

  private Optional<MergeRow> queryOne(
      String predicate, UUID spaceId, UUID sessionId, UUID threadId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space_merge where space_id = :space and session_id = :session"
                + " and (source_thread_id = :thread or target_thread_id = :thread) "
                + predicate
                + " order by created_at desc, id desc limit 1")
        .param("space", spaceId)
        .param("session", sessionId)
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
              and source_commit is not null and target_before is not null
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
    Directory directory = requireDirectory(threadId, expectedSession);
    if (directory.mode() != WorkspaceMode.MANAGED) {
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

  private Directory requireDirectory(UUID threadId, UUID expectedSession) {
    Directory directory = directory(threadId);
    if (!expectedSession.equals(directory.sessionId())) {
      throw unsupported();
    }
    return directory;
  }

  private HostStamp readyHost(Directory target) {
    return hosts
        .getObject()
        .ready(EnvironmentId.of(target.environmentId()))
        .filter(stamp -> stamp.environmentId().equals(EnvironmentId.of(target.environmentId())))
        .orElseThrow(
            () ->
                DomainException.unavailable(
                    "WORKSPACE_HOST_UNAVAILABLE", "Target Environment host is unavailable"));
  }

  private void hostWorkspacesReadyCheck(HostStamp stamp) {
    hosts.getObject().requireCurrent(stamp);
  }

  private static String requireSnapshotCommit(String commit) {
    if (commit == null || !SHA_HEX.matcher(commit).matches()) {
      throw DomainException.conflict(
          "WORKSPACE_COMMIT_UNAVAILABLE", "Host snapshot did not return a valid commit");
    }
    return commit;
  }

  private @Nullable ExecutionSelection modelOverride(MergeRow row) {
    return runtimes
        .getObject()
        .findCurrentSettings(row.targetThreadId())
        .filter(settings -> settings.agentId().equals(row.agentId()))
        .map(BranchSettings::execution)
        .orElse(null);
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

  private static Outcome outcome(PathBoundary boundary, MergeThread targetThread) {
    if ("STOP".equals(boundary.kind())) {
      return new Outcome(ChatSpaceMergeStatus.STOPPED, stableCode(boundary.reason(), "USER_STOP"));
    }
    TurnEndOutcome turnOutcome = TurnEndOutcome.valueOf(boundary.outcome());
    return switch (turnOutcome) {
      case COMPLETED -> targetThread.executionControl().isStopped()
          ? new Outcome(ChatSpaceMergeStatus.STOPPED, "USER_STOP")
          : new Outcome(ChatSpaceMergeStatus.COMPLETED, null);
      case STOPPED -> new Outcome(
          ChatSpaceMergeStatus.STOPPED, stableCode(boundary.reason(), "USER_STOP"));
      case CANCELLED -> new Outcome(
          ChatSpaceMergeStatus.FAILED, stableCode(boundary.reason(), "CANCELLED"));
      case FAILED -> new Outcome(
          ChatSpaceMergeStatus.FAILED, stableCode(boundary.reason(), "TURN_FAILED"));
    };
  }

  private static String outcomeReason(ChatSpaceMergeStatus status, @Nullable String reason) {
    return switch (status) {
      case COMPLETED -> null;
      case STOPPED -> stableCode(reason, "USER_STOP");
      case FAILED -> stableCode(reason, "WORKSPACE_MERGE_PREPARE_FAILED");
      default -> throw new IllegalArgumentException("Merge status is not terminal");
    };
  }

  private static String stableCode(@Nullable String value, String fallback) {
    return value != null && value.length() <= 128 && STABLE_CODE.matcher(value).matches()
        ? value
        : fallback;
  }

  private static void logFault(String event, UUID mergeId, @Nullable RuntimeException failure) {
    String suffix = failure == null ? "" : ", type=" + failure.getClass().getName();
    LOGGER.log(System.Logger.Level.WARNING, "workspace merge " + event + " id=" + mergeId + suffix);
  }

  static UUID commandKeyForMerge(UUID mergeId) {
    return UUID.nameUUIDFromBytes(
        ("workspace-merge-turn:" + mergeId).getBytes(StandardCharsets.UTF_8));
  }

  private static UUID snapshotKey(String side, UUID mergeId) {
    return UUID.nameUUIDFromBytes(
        ("workspace-merge-snapshot:" + side + ":" + mergeId).getBytes(StandardCharsets.UTF_8));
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
        rs.getString("target_after"),
        rs.getObject("agent_id", UUID.class),
        rs.getString("instructions"),
        ChatSpaceMergeStatus.valueOf(rs.getString("status")),
        rs.getObject("control_id", UUID.class),
        rs.getInt("prepare_attempt"),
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

  private static DomainException duplicateConflict() {
    return DomainException.conflict(
        "THREAD_OPERATION_CONFLICT", "Concurrent merge changed Thread occupancy");
  }
}
