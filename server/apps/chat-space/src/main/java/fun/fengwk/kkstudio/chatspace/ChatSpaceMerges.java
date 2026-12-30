package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceMergeStore.Row;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatus;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.IdGenerator;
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
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.MergeCommand;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.MergeThread;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.PathBoundary;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.StopBoundary;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Prepared;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.nio.charset.StandardCharsets;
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
 * Durable workspace merge admission and reconciliation. All transitions, occupancy releases and
 * Work completions are fenced by the exact WorkClaim in canonical tree → session → thread → merge →
 * Work lock order; host I/O never runs inside a database transaction.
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

  private record Outcome(ChatSpaceMergeStatus status, @Nullable String reason) {}

  /** Expected control-flow abort when the exact lease is no longer owned. */
  private static final class LeaseLostException extends RuntimeException {}

  private final SpaceAccess access;
  private final HarnessTurnAuthorization authorization;
  private final HarnessRuntime runtime;
  private final ThreadWorkspaces workspaces;
  private final WorkspaceVersions versions;
  private final EnvironmentHostQueries hosts;
  private final HostWorkspace hostWorkspace;
  private final WorkspaceMergeMaterials materials;
  private final HarnessTurnSubmissionService submissions;
  private final ThreadOperationAdmission threadOperations;
  private final ChatSpaceThreadOperations operations;
  private final ChatSpaceMergeStore store;
  private final WorkspaceMergeRuntimeQuery threadQuery;
  private final DurableWorkStore work;
  private final TransactionTemplate writes;

  private final IdGenerator ids;

  public ChatSpaceMerges(
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      SpaceAccess access,
      HarnessTurnAuthorization authorization,
      HarnessRuntime runtime,
      ThreadWorkspaces workspaces,
      WorkspaceVersions versions,
      EnvironmentHostQueries hosts,
      HostWorkspace hostWorkspace,
      WorkspaceMergeMaterials materials,
      HarnessTurnSubmissionService submissions,
      ThreadOperationAdmission threadOperations,
      ChatSpaceThreadOperations operations,
      ChatSpaceMergeStore store,
      WorkspaceMergeRuntimeQuery threadQuery,
      IdGenerator ids) {
    this.ids = ids;
    this.access = Objects.requireNonNull(access, "access");
    this.authorization = Objects.requireNonNull(authorization, "authorization");
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.workspaces = Objects.requireNonNull(workspaces, "workspaces");
    this.versions = Objects.requireNonNull(versions, "versions");
    this.hosts = Objects.requireNonNull(hosts, "hosts");
    this.hostWorkspace = Objects.requireNonNull(hostWorkspace, "hostWorkspace");
    this.materials = Objects.requireNonNull(materials, "materials");
    this.submissions = Objects.requireNonNull(submissions, "submissions");
    this.threadOperations = Objects.requireNonNull(threadOperations, "threadOperations");
    this.operations = Objects.requireNonNull(operations, "operations");
    this.store = Objects.requireNonNull(store, "store");
    this.threadQuery = Objects.requireNonNull(threadQuery, "threadQuery");
    this.work =
        new DurableWorkStore(
            WORK_TYPE, Objects.requireNonNull(jdbc, "jdbc"), transactions, notifications);
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Idempotently admits a merge and returns PREPARING while durable work fixes snapshots. */
  public ChatSpaceMergeDTO start(
      Long actor, Long spaceId, Long targetThreadId, UUID key, ChatSpaceMergeCreateDTO request) {
    return start(actor, spaceId, targetThreadId, key, request, () -> {});
  }

  ChatSpaceMergeDTO start(
      Long actor,
      Long spaceId,
      Long targetThreadId,
      UUID key,
      ChatSpaceMergeCreateDTO request,
      Runnable authorize) {
    validateRequest(actor, spaceId, targetThreadId, key, request);
    Directory initialTarget = directory(targetThreadId);
    requireWorkspaceAccess(actor, spaceId, initialTarget);
    String requestHash = requestHash(actor, spaceId, targetThreadId, request);
    Optional<Row> replay = store.findByKey(spaceId, key);
    if (replay.isPresent()) {
      return toDto(requireReplay(replay.get(), actor, requestHash));
    }

    Directory initialSource = directory(request.sourceThreadId());
    requireWorkspaceAccess(actor, spaceId, initialSource);
    Long sessionId = initialTarget.sessionId();
    if (!sessionId.equals(initialSource.sessionId())) {
      throw unsupported();
    }
    Long agentId =
        runtime
            .findCurrentSettings(targetThreadId)
            .orElseThrow(() -> DomainException.notFound("thread"))
            .agentId();
    Long mergeId = ids.nextId();
    try {
      Row inserted =
          Objects.requireNonNull(
              writes.execute(
                  status -> {
                    Grant grant = authorization.lockStart(actor, targetThreadId, agentId, spaceId);
                    authorize.run();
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
                    threadOperations.lockOwnedThreads(
                        List.of(request.sourceThreadId(), targetThreadId));
                    Map<Long, MergeThread> threads =
                        byId(
                            threadQuery.findThreads(
                                List.of(request.sourceThreadId(), targetThreadId)));
                    requirePublicThread(
                        threads.get(request.sourceThreadId()),
                        sessionId,
                        request.sourceHeadEntryId());
                    requirePublicThread(
                        threads.get(targetThreadId), sessionId, request.targetHeadEntryId());
                    Long currentAgent =
                        runtime
                            .findCurrentSettings(targetThreadId)
                            .orElseThrow(() -> DomainException.notFound("thread"))
                            .agentId();
                    if (!agentId.equals(currentAgent)) {
                      throw DomainException.conflict(
                          "TURN_SELECTION_CHANGED", "Target Agent changed during merge admission");
                    }
                    Optional<Row> concurrentReplay = store.findByKey(spaceId, key);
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
                    Row row =
                        new Row(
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
                    store.insertPreparing(key, row);
                    work.request(mergeId);
                    return row;
                  }));
      return toDto(inserted);
    } catch (DuplicateKeyException duplicate) {
      Row existing = store.findByKey(spaceId, key).orElseThrow(ChatSpaceMerges::duplicateConflict);
      return toDto(requireReplay(existing, actor, requestHash));
    }
  }

  /** Returns latest active and latest ended merge for either side of a visible Thread. */
  public ChatSpaceMergeStateDTO status(Long actor, Long spaceId, Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    Directory directory = directory(threadId);
    requireWorkspaceAccess(actor, spaceId, directory);
    threadQuery.findThreads(List.of(threadId)).stream()
        .filter(MergeThread::isPublicRoot)
        .filter(candidate -> directory.sessionId().equals(candidate.sessionId()))
        .findFirst()
        .orElseThrow(() -> DomainException.notFound("thread"));
    return new ChatSpaceMergeStateDTO(
        store
            .findLatest(spaceId, directory.sessionId(), threadId, true)
            .map(ChatSpaceMerges::toDto)
            .orElse(null),
        store
            .findLatest(spaceId, directory.sessionId(), threadId, false)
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
    Long id = claim.targetId();
    Row current = store.findById(id).orElse(null);
    try {
      if (current == null || current.status().isTerminal()) {
        cleanTerminalMailbox(claim, current);
        return;
      }
      if (current.status() == ChatSpaceMergeStatus.PREPARING) {
        try {
          reconcilePreparing(current, claim);
        } catch (LeaseLostException lost) {
          throw lost;
        } catch (DomainException failure) {
          boolean temporary = failure.code() == DomainErrorCode.UNAVAILABLE;
          handlePreparationFailure(
              current, claim, temporary, stableCode(failure.reason(), failure.code().name()));
        } catch (RuntimeException failure) {
          logFault("preparation failed", id, failure);
          handlePreparationFailure(current, claim, true, "WORKSPACE_MERGE_PREPARE_FAILED");
        }
      } else {
        reconcileExecuting(current, claim);
      }
    } catch (LeaseLostException lost) {
      // Losing transactions rolled back; loser performs no release, write or retry.
      return;
    } catch (RuntimeException failure) {
      logFault("reconciliation deferred to lease recovery", id, failure);
    }
  }

  private void reconcilePreparing(Row initial, WorkClaim claim) {
    Row current = initial;
    if (current.sourceCommit() == null || current.targetBefore() == null) {
      Row checked = verifyPreparation(current, claim, false);
      if (checked.status() != ChatSpaceMergeStatus.PREPARING) {
        advanceMailboxOwned(claim, checked);
        return;
      }
      Directory target = requireDirectory(checked.targetThreadId(), checked.sessionId());
      HostStamp stamp = readyHost(target);
      if (!ownsLease(claim)) {
        throw new LeaseLostException();
      }
      String sourceCommit =
          requireSnapshotCommit(
              hostWorkspace.snapshot(
                  new HostWorkspace.Target(stamp, checked.sessionId(), checked.sourceThreadId()),
                  snapshotKey("source", checked.id())));
      hosts.requireCurrent(stamp);
      if (!ownsLease(claim)) {
        throw new LeaseLostException();
      }
      String targetCommit =
          requireSnapshotCommit(
              hostWorkspace.snapshot(
                  new HostWorkspace.Target(stamp, checked.sessionId(), checked.targetThreadId()),
                  snapshotKey("target", checked.id())));
      hosts.requireCurrent(stamp);
      current = persistSnapshotsOwned(claim, checked, sourceCommit, targetCommit);
      if (current.status() != ChatSpaceMergeStatus.PREPARING) {
        advanceMailboxOwned(claim, current);
        return;
      }
    }

    Row beforeMaterials = verifyPreparation(current, claim, true);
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
        materials.prepare(
            new TempExecutionTarget(
                beforeMaterials.actor(),
                beforeMaterials.spaceId(),
                beforeMaterials.sessionId(),
                beforeMaterials.targetThreadId(),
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
            store
                .previous(
                    beforeMaterials.sourceThreadId(),
                    beforeMaterials.targetThreadId(),
                    beforeMaterials.id())
                .orElse(null));
    hosts.requireCurrent(stamp);
    if (!ownsLease(claim)) {
      throw new LeaseLostException();
    }

    var message =
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(prepared.prompt())));
    submissions.submitWorkspaceMerge(
        beforeMaterials.actor(),
        beforeMaterials.targetThreadId(),
        commandKeyForMerge(beforeMaterials.id()),
        beforeMaterials.targetHeadEntryId(),
        beforeMaterials.agentId(),
        modelOverride(beforeMaterials),
        message,
        submission -> recordReceipt(claim, beforeMaterials, submission));
    Row after =
        store
            .findById(beforeMaterials.id())
            .orElseThrow(() -> new IllegalStateException("Merge row missing after dispatch"));
    advanceMailboxOwned(claim, after);
  }

  /**
   * Product locks → canonical Thread tree/session/row locks → merge row → Work row (last). No host
   * I/O occurs here; rechecks expected heads (any Entry kind), Agent, occupancy, version and idle.
   */
  private Row verifyPreparation(Row seed, WorkClaim claim, boolean requireCommits) {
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
              threadOperations.lockOwnedThreads(
                  List.of(seed.sourceThreadId(), seed.targetThreadId()));
              Row locked = store.lockById(seed.id()).orElseThrow(() -> new LeaseLostException());
              if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
                return locked;
              }
              checkLockedPreparationFacts(locked, requireCommits);
              lockOwnedWorkOrThrow(claim);
              work.renew(claim, LEASE_DURATION);
              return locked;
            }));
  }

  private void checkLockedPreparationFacts(Row locked, boolean requireCommits) {
    Map<Long, MergeThread> threads =
        byId(threadQuery.findThreads(List.of(locked.sourceThreadId(), locked.targetThreadId())));
    requirePublicThread(
        threads.get(locked.sourceThreadId()), locked.sessionId(), locked.sourceHeadEntryId());
    requirePublicThread(
        threads.get(locked.targetThreadId()), locked.sessionId(), locked.targetHeadEntryId());
    if (!store.hasOccupancy(locked.id(), locked.sourceThreadId(), locked.targetThreadId())) {
      throw DomainException.conflict(
          ChatSpaceThreadOperations.CONFLICT_REASON, "Merge no longer occupies both Threads");
    }
    access
        .visiblePlacement(locked.actor(), locked.sessionId())
        .filter(placement -> locked.spaceId().equals(placement.spaceId()))
        .orElseThrow(() -> DomainException.notFound("session"));
    Long selectedAgent =
        runtime
            .findCurrentSettings(locked.targetThreadId())
            .orElseThrow(() -> DomainException.notFound("thread"))
            .agentId();
    if (!locked.agentId().equals(selectedAgent)) {
      throw DomainException.conflict(
          "TURN_SELECTION_CHANGED", "Target Agent changed before merge step");
    }
    if (requireCommits && (locked.sourceCommit() == null || locked.targetBefore() == null)) {
      throw new IllegalStateException("Merge commits missing after snapshot persistence");
    }
    if (!isIdle(locked.sourceThreadId()) || !isIdle(locked.targetThreadId())) {
      throw DomainException.conflict(
          "WORKSPACE_THREAD_BUSY", "Source or target Thread is not idle");
    }
  }

  private Row persistSnapshotsOwned(
      WorkClaim claim, Row seed, String sourceCommit, String targetCommit) {
    return Objects.requireNonNull(
        writes.execute(
            tx -> {
              threadOperations.lockOwnedThreads(
                  List.of(seed.sourceThreadId(), seed.targetThreadId()));
              Row locked = store.lockById(seed.id()).orElseThrow(() -> new LeaseLostException());
              if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
                return locked;
              }
              checkLockedPreparationFacts(locked, false);
              if (locked.sourceCommit() != null || locked.targetBefore() != null) {
                if (!sourceCommit.equals(locked.sourceCommit())
                    || !targetCommit.equals(locked.targetBefore())) {
                  throw DomainException.conflict(
                      "WORKSPACE_COMMIT_UNAVAILABLE", "Merge snapshots differ from recorded facts");
                }
              } else {
                store.setSnapshots(locked.id(), sourceCommit, targetCommit);
              }
              lockOwnedWorkOrThrow(claim);
              return store.findById(locked.id()).orElseThrow();
            }));
  }

  /**
   * Runs inside HarnessTurnSubmissionService's acceptance transaction after product lockStart.
   * Locks canonical tree → session → thread via ThreadOperationAdmission before Runtime re-enters
   * its tree lock, then merge row and MERGE Work row last (disjoint from Runtime's THREAD Work
   * rows).
   */
  private void recordReceipt(WorkClaim claim, Row seed, Supplier<TurnReceipt> submission) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Merge acceptance callback requires an active transaction");
    }
    Grant grant =
        authorization.lockStart(
            seed.actor(), seed.targetThreadId(), seed.agentId(), seed.spaceId());
    if (!seed.spaceId().equals(grant.spaceId())) {
      throw unsupported();
    }
    threadOperations.lockOwnedThreads(List.of(seed.sourceThreadId(), seed.targetThreadId()));
    Row locked = store.lockById(seed.id()).orElseThrow(() -> new LeaseLostException());
    if (locked.status() == ChatSpaceMergeStatus.EXECUTING && locked.controlId() != null) {
      return;
    }
    if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
      throw DomainException.conflict("WORKSPACE_MERGE_NOT_ACTIVE", "Merge is no longer preparing");
    }
    checkLockedPreparationFacts(locked, true);
    lockOwnedWorkOrThrow(claim);
    work.renew(claim, LEASE_DURATION);

    TurnReceipt receipt = Objects.requireNonNull(submission.get(), "receipt");
    if (!locked.targetThreadId().equals(receipt.threadId())
        || !locked.sessionId().equals(receipt.sessionId())) {
      throw new IllegalStateException("Merge receipt target does not match merge thread");
    }
    if (store.markExecuting(locked.id(), receipt.controlId()) != 1) {
      throw new IllegalStateException("Merge receipt transition failed under row lock");
    }
  }

  /**
   * Checks idle/pending and target path while holding canonical Thread locks and merge row, then
   * releases occupancy and completes Work (Work row lock acquired last) atomically.
   */
  private void reconcileExecuting(Row seed, WorkClaim claim) {
    writes.executeWithoutResult(
        tx -> {
          threadOperations.lockOwnedThreads(List.of(seed.sourceThreadId(), seed.targetThreadId()));
          Row locked = store.lockById(seed.id()).orElse(null);
          if (locked == null || locked.status().isTerminal()) {
            operations.release(seed.id());
            lockOwnedWorkOrThrow(claim);
            work.complete(claim);
            return;
          }
          if (locked.status() != ChatSpaceMergeStatus.EXECUTING || locked.controlId() == null) {
            return;
          }
          MergeThread targetThread =
              threadQuery.findThreads(List.of(locked.targetThreadId())).stream()
                  .findFirst()
                  .orElse(null);
          boolean idle =
              targetThread != null
                  && isIdle(locked.sourceThreadId())
                  && isIdle(locked.targetThreadId());
          if (!idle) {
            lockOwnedWorkOrThrow(claim);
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
            StopBoundary stopBoundary =
                state.stopRequestId() == null
                    ? null
                    : threadQuery
                        .findStopBoundary(locked.targetThreadId(), state.stopRequestId())
                        .orElse(null);
            String reason =
                stopBoundary != null ? stableCode(stopBoundary.reason(), "USER_STOP") : "USER_STOP";
            // An unapplied merge and a direct STOP are proof the merge did not change the target.
            String targetAfter =
                stopBoundary != null
                        && "STOP".equals(stopBoundary.kind())
                        && locked.targetHeadEntryId().equals(stopBoundary.parentEntryId())
                        && targetThread.headEntryId().equals(stopBoundary.entryId())
                    ? locked.targetBefore()
                    : null;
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

  private void settleInTransaction(
      Row locked,
      WorkClaim claim,
      ChatSpaceMergeStatus status,
      @Nullable String targetAfter,
      @Nullable String reason) {
    String stableReason = status.isTerminal() ? outcomeReason(status, reason) : null;
    if (store.settleExecuting(locked.id(), status, targetAfter, stableReason) != 1) {
      throw new IllegalStateException("Merge completion transition lost locked row");
    }
    operations.release(locked.id());
    lockOwnedWorkOrThrow(claim);
    work.complete(claim);
  }

  private @Nullable String checkpointAfter(Row locked, @Nullable Long checkpointEntryId) {
    return checkpointEntryId == null
        ? null
        : versions.findCommit(locked.sessionId(), checkpointEntryId).orElse(null);
  }

  private void advanceMailboxOwned(WorkClaim claim, Row seed) {
    writes.executeWithoutResult(
        tx -> {
          threadOperations.lockOwnedThreads(List.of(seed.sourceThreadId(), seed.targetThreadId()));
          Row current = store.lockById(seed.id()).orElse(null);
          boolean complete = current == null || current.status().isTerminal();
          boolean executing = current != null && current.status() == ChatSpaceMergeStatus.EXECUTING;
          if (!complete && !executing) {
            return;
          }
          if (complete) {
            operations.release(seed.id());
          }
          lockOwnedWorkOrThrow(claim);
          if (complete) {
            work.complete(claim);
          } else {
            work.reschedule(claim, POLL_DELAY);
          }
        });
  }

  private void cleanTerminalMailbox(WorkClaim claim, @Nullable Row seed) {
    writes.executeWithoutResult(
        tx -> {
          if (seed != null) {
            threadOperations.lockOwnedThreads(
                List.of(seed.sourceThreadId(), seed.targetThreadId()));
          }
          operations.release(claim.targetId());
          lockOwnedWorkOrThrow(claim);
          work.complete(claim);
        });
  }

  private void handlePreparationFailure(
      Row seed, WorkClaim claim, boolean retryable, String failureReason) {
    writes.executeWithoutResult(
        tx -> {
          threadOperations.lockOwnedThreads(List.of(seed.sourceThreadId(), seed.targetThreadId()));
          Row locked = store.lockById(seed.id()).orElse(null);
          if (locked == null) {
            operations.release(seed.id());
            lockOwnedWorkOrThrow(claim);
            work.complete(claim);
            return;
          }
          if (locked.status() != ChatSpaceMergeStatus.PREPARING) {
            if (locked.status().isTerminal()) {
              operations.release(seed.id());
              lockOwnedWorkOrThrow(claim);
              work.complete(claim);
            }
            return;
          }
          int attempts = locked.prepareAttempt() + 1;
          String reason = stableCode(failureReason, "WORKSPACE_MERGE_PREPARE_FAILED");
          if (retryable && attempts < MAX_PREPARE_ATTEMPTS) {
            store.setPrepareAttempt(locked.id(), attempts);
            lockOwnedWorkOrThrow(claim);
            work.reschedule(claim, RETRY_DELAY);
            return;
          }
          if (store.failPreparing(locked.id(), reason) != 1) {
            throw new IllegalStateException("Merge failure transition lost locked row");
          }
          operations.release(locked.id());
          lockOwnedWorkOrThrow(claim);
          work.complete(claim);
        });
  }

  private void lockOwnedWorkOrThrow(WorkClaim claim) {
    if (work.lockClaimed(claim).isEmpty()) {
      throw new LeaseLostException();
    }
  }

  private boolean ownsLease(WorkClaim claim) {
    return Boolean.TRUE.equals(writes.execute(tx -> work.lockClaimed(claim).isPresent()));
  }

  private Row requireReplay(Row row, Long actor, String requestHash) {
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

  private Directory requireManagedDirectory(
      Long actor, Long spaceId, Long threadId, Long expectedSession) {
    Directory directory = directory(threadId);
    requireWorkspaceAccess(actor, spaceId, directory);
    if (!expectedSession.equals(directory.sessionId())
        || directory.mode() != WorkspaceMode.MANAGED) {
      throw unsupported();
    }
    return directory;
  }

  private void requireWorkspaceAccess(Long actor, Long spaceId, Directory directory) {
    var placement =
        access
            .visiblePlacement(actor, directory.sessionId())
            .filter(candidate -> spaceId.equals(candidate.spaceId()))
            .orElseThrow(() -> DomainException.notFound("thread"));
    if (!placement.environmentId().equals(directory.environmentId())
        || !access.canUseEnv(actor, directory.environmentId(), spaceId)) {
      throw DomainException.notFound("thread");
    }
  }

  private Directory requireDirectory(Long threadId, Long expectedSession) {
    Directory directory = directory(threadId);
    if (!expectedSession.equals(directory.sessionId())) {
      throw unsupported();
    }
    return directory;
  }

  private HostStamp readyHost(Directory target) {
    return hosts
        .ready(EnvironmentId.of(target.environmentId()))
        .filter(stamp -> stamp.environmentId().equals(EnvironmentId.of(target.environmentId())))
        .orElseThrow(
            () ->
                DomainException.unavailable(
                    "WORKSPACE_HOST_UNAVAILABLE", "Target Environment host is unavailable"));
  }

  private static String requireSnapshotCommit(String commit) {
    if (commit == null || !SHA_HEX.matcher(commit).matches()) {
      throw DomainException.conflict(
          "WORKSPACE_COMMIT_UNAVAILABLE", "Host snapshot did not return a valid commit");
    }
    return commit;
  }

  private @Nullable ExecutionSelection modelOverride(Row row) {
    return runtime
        .findCurrentSettings(row.targetThreadId())
        .filter(settings -> settings.agentId().equals(row.agentId()))
        .map(BranchSettings::execution)
        .orElse(null);
  }

  private static void requirePublicThread(
      @Nullable MergeThread thread, Long sessionId, Long expectedHead) {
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

  private boolean isIdle(Long threadId) {
    return runtime.isTreeConverged(threadId) && !versions.isPending(threadId);
  }

  private Directory directory(Long threadId) {
    return workspaces.find(threadId).orElseThrow(() -> DomainException.notFound("thread"));
  }

  private static Map<Long, MergeThread> byId(List<MergeThread> threads) {
    Map<Long, MergeThread> map = new HashMap<>();
    for (MergeThread thread : threads) {
      map.put(thread.id(), thread);
    }
    return map;
  }

  private static Outcome outcome(PathBoundary boundary, MergeThread targetThread) {
    if ("STOP".equals(boundary.kind())) {
      return new Outcome(ChatSpaceMergeStatus.STOPPED, stableCode(boundary.reason(), "USER_STOP"));
    }
    TurnEndOutcome turnOutcome = TurnEndOutcome.valueOf(Objects.requireNonNull(boundary.outcome()));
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

  private static void logFault(String event, Long mergeId, @Nullable RuntimeException failure) {
    String suffix = failure == null ? "" : ", type=" + failure.getClass().getName();
    LOGGER.log(System.Logger.Level.WARNING, "workspace merge " + event + " id=" + mergeId + suffix);
  }

  static UUID commandKeyForMerge(Long mergeId) {
    return UUID.nameUUIDFromBytes(
        ("workspace-merge-turn:" + mergeId).getBytes(StandardCharsets.UTF_8));
  }

  private static UUID snapshotKey(String side, Long mergeId) {
    return UUID.nameUUIDFromBytes(
        ("workspace-merge-snapshot:" + side + ":" + mergeId).getBytes(StandardCharsets.UTF_8));
  }

  private static String requestHash(
      Long actor, Long spaceId, Long targetThreadId, ChatSpaceMergeCreateDTO request) {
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
      Long actor,
      Long spaceId,
      Long targetThreadId,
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
    if (targetThreadId <= 0
        || request.sourceThreadId() == null
        || request.sourceThreadId() <= 0
        || request.sourceHeadEntryId() == null
        || request.sourceHeadEntryId() <= 0
        || request.targetHeadEntryId() == null
        || request.targetHeadEntryId() <= 0) {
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

  private static ChatSpaceMergeDTO toDto(Row row) {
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
        ChatSpaceThreadOperations.CONFLICT_REASON, "Concurrent merge changed Thread occupancy");
  }
}
