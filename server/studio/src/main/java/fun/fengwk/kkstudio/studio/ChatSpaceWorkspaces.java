package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Status;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceRebuildPreviewDTO;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Workspace capability, current state, checkpoint lookup and guarded baseline rebuild. */
@Service
public class ChatSpaceWorkspaces {
  public static final String COMMIT_UNAVAILABLE = HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE;
  static final String HOST_OFFLINE = "ENVIRONMENT_OFFLINE";

  record Resolved(
      Long threadId, Long sessionId, Long environmentId, WorkspaceMode mode, String cwd) {}

  private final SpaceAccess access;
  private final ThreadWorkspaces workspaces;
  private final WorkspaceVersions versions;
  private final EnvironmentHostQueries hosts;
  private final HostWorkspace hostWorkspace;
  private final HarnessPlacementQuery harness;
  private final ThreadOperationAdmission admission;
  private final ChatSpaceThreadOperations threadOperations;
  private final TransactionTemplate transactions;
  private final TransactionTemplate executionChecks;
  private final SpaceRelations relations;
  private final ChatSpaceRebuildRecovery rebuildRecovery;
  // HarnessRuntime 依赖会话查询与 Shell 通道，延迟获取避免装配环。
  private final ObjectProvider<HarnessRuntime> runtimes;

  private final ChatSpaceRebuildConfirmations confirmations;
  private final IdGenerator ids;

  public ChatSpaceWorkspaces(
      SpaceAccess access,
      ThreadWorkspaces workspaces,
      WorkspaceVersions versions,
      EnvironmentHostQueries hosts,
      HostWorkspace hostWorkspace,
      HarnessPlacementQuery harness,
      ChatSpaceThreadOperations threadOperations,
      ThreadOperationAdmission admission,
      TransactionTemplate transactions,
      ObjectProvider<HarnessRuntime> runtimes,
      SpaceRelations relations,
      ChatSpaceRebuildRecovery rebuildRecovery,
      ChatSpaceRebuildConfirmations confirmations,
      IdGenerator ids) {
    this.confirmations = confirmations;
    this.ids = ids;
    this.access = access;
    this.workspaces = workspaces;
    this.versions = versions;
    this.hosts = hosts;
    this.hostWorkspace = hostWorkspace;
    this.harness = harness;
    this.admission = admission;
    this.threadOperations = threadOperations;
    this.transactions = transactions;
    this.executionChecks =
        ExecutionTransactions.snapshot(
            Objects.requireNonNull(transactions.getTransactionManager()));
    this.runtimes = runtimes;
    this.relations = relations;
    this.rebuildRecovery = rebuildRecovery;
  }

  /** Capability probe never leaks environments the caller cannot use in this space. */
  public ChatSpaceWorkspaceCapabilityDTO capability(Long actor, Long spaceId, Long environmentId) {
    requireCapabilityAccess(actor, spaceId, environmentId);
    HostStamp stamp = hosts.ready(EnvironmentId.of(environmentId)).orElse(null);
    boolean available = stamp != null && hostWorkspace.available(stamp);
    // Membership or environment share can be revoked while probing the host.
    requireCapabilityAccess(actor, spaceId, environmentId);
    return new ChatSpaceWorkspaceCapabilityDTO(available);
  }

  public ChatSpaceThreadWorkspaceDTO workspace(Long actor, Long spaceId, Long threadId) {
    Resolved target = requireVisible(actor, spaceId, threadId);
    ChatSpaceThreadWorkspaceDTO status = statusOf(target, actor, spaceId);
    requireVisible(actor, spaceId, threadId);
    return status;
  }

  /** Historical turn-end entry must lie on this Thread's canonical path before lookup. */
  public ChatSpaceWorkspaceCheckpointDTO checkpoint(
      Long actor, Long spaceId, Long threadId, Long turnEndEntryId) {
    Resolved target = requireVisible(actor, spaceId, threadId);
    if (!hasTurnEndsOnPath(target, turnEndEntryId)) {
      throw notFound();
    }
    return checkpointOf(target, turnEndEntryId);
  }

  /**
   * Rebuilds only an explicitly invalidated managed target. Occupies every public root in the
   * Session with one operationId, arms a one-time host ticket outside database locks, and releases
   * after success or pre-rebuild failure. An ambiguous REBUILD failure requires a host fence first.
   */
  public ChatSpaceThreadWorkspaceDTO rebuild(Long actor, Long spaceId, Long threadId, UUID token) {
    return rebuild(actor, spaceId, threadId, token, () -> {});
  }

  public ChatSpaceWorkspaceRebuildPreviewDTO preview(Long actor, Long spaceId, Long threadId) {
    return preview(actor, spaceId, threadId, () -> {});
  }

  private void requireOwner(Long actor, Long spaceId) {
    if (relations.membership(spaceId, actor).orElseThrow(ChatSpaceWorkspaces::notFound)
        != SpaceRelations.Role.OWNER) {
      throw DomainException.forbidden(
          "OWNER_REQUIRED", "Workspace rebuild requires space ownership");
    }
  }

  record RebuildScope(
      Long actor, Long space, Resolved target, HostStamp stamp, String reason, List<Long> roots) {}

  private record Plan(Resolved target, HostStamp stamp, Target hostTarget, String reason) {}

  private Plan plan(Long actor, Long spaceId, Long threadId) {
    Resolved target = requireVisible(actor, spaceId, threadId);
    requireOwner(actor, spaceId);
    if (target.mode() != WorkspaceMode.MANAGED) {
      throw DomainException.conflict(
          "WORKSPACE_REBUILD_NOT_MANAGED", "Only managed workspaces can rebuild a baseline");
    }
    HostStamp stamp = requireCapableHost(target.environmentId());
    Target hostTarget = new Target(stamp, target.sessionId(), target.threadId());
    Status status = hostWorkspace.inspect(hostTarget);
    if (!invalidated(status)) {
      throw DomainException.conflict(
          "WORKSPACE_NOT_INVALIDATED", "Managed workspace history is still available");
    }

    if (!target.cwd().equals(status.directory())) {
      throw DomainException.conflict("WORKSPACE_PLACEMENT_CHANGED", "Workspace directory changed");
    }
    return new Plan(target, stamp, hostTarget, status.unavailableReason());
  }

  ChatSpaceWorkspaceRebuildPreviewDTO preview(
      Long actor, Long spaceId, Long threadId, Runnable authorize) {
    Plan plan = plan(actor, spaceId, threadId);
    return Objects.requireNonNull(
        transactions.execute(
            status -> {
              var scope = lockScope(actor, spaceId, plan, authorize);
              var target = scope.target();
              return new ChatSpaceWorkspaceRebuildPreviewDTO(
                  confirmations.issue(scope),
                  threadId,
                  target.sessionId(),
                  target.environmentId(),
                  target.cwd(),
                  scope.reason(),
                  scope.roots());
            }));
  }

  private RebuildScope lockScope(Long actor, Long spaceId, Plan plan, Runnable authorize) {
    Resolved target = plan.target();
    Long threadId = target.threadId();
    // Exclusive space + placement locks exclude branch creation before session locks.
    access.lockUse(
        actor,
        spaceId,
        List.of(new SpaceAccess.Asset(AssetKind.ENVIRONMENT, target.environmentId())),
        true);
    requireOwner(actor, spaceId);
    relations.lockPlacement(spaceId, target.sessionId()).orElseThrow(ChatSpaceWorkspaces::notFound);
    Resolved current = resolveOrNull(actor, spaceId, target.threadId());
    if (!target.equals(current)) {
      throw DomainException.conflict(
          "WORKSPACE_PLACEMENT_CHANGED", "Workspace placement changed; retry the request");
    }
    List<Long> sessionRoots = admission.requireFreeSession(target.sessionId());
    if (!sessionRoots.contains(threadId)) {
      throw notFound();
    }
    HarnessRuntime runtime = runtimes.getObject();
    for (Long root : sessionRoots) {
      if (versions.isPending(root) || !runtime.isTreeConverged(root)) {
        throw DomainException.conflict(
            "WORKSPACE_THREAD_BUSY", "Session has a non-idle public root");
      }
    }
    authorize.run();
    return new RebuildScope(
        actor,
        spaceId,
        target,
        plan.stamp(),
        plan.reason(),
        sessionRoots.stream().sorted().toList());
  }

  ChatSpaceThreadWorkspaceDTO rebuild(
      Long actor, Long spaceId, Long threadId, UUID token, Runnable authorize) {
    Plan plan = plan(actor, spaceId, threadId);
    Resolved target = plan.target();
    HostStamp stamp = plan.stamp();
    Target hostTarget = plan.hostTarget();
    Long operationId = ids.nextId();
    List<Long> roots =
        Objects.requireNonNull(
            transactions.execute(
                status -> {
                  RebuildScope scope = lockScope(actor, spaceId, plan, authorize);
                  confirmations.consume(scope, token);
                  List<Long> sessionRoots = scope.roots();
                  rebuildRecovery.register(threadId);
                  threadOperations.acquire(
                      actor,
                      spaceId,
                      operationId,
                      ChatSpaceThreadOperations.KIND_WORKSPACE_REBUILD,
                      sessionRoots);
                  return sessionRoots;
                }));

    boolean rebuildCalled = false;
    boolean rebuildSucceeded = false;
    String commit;
    try {
      UUID ticket = hostWorkspace.armRebuild(hostTarget);
      transactions.executeWithoutResult(
          status -> {
            access.lockUse(
                actor,
                spaceId,
                List.of(new SpaceAccess.Asset(AssetKind.ENVIRONMENT, target.environmentId())),
                false);
            requireOwner(actor, spaceId);
            relations
                .lockPlacement(spaceId, target.sessionId())
                .orElseThrow(ChatSpaceWorkspaces::notFound);
            Resolved current = requireVisible(actor, spaceId, threadId);
            if (!target.equals(current)) {
              throw DomainException.conflict(
                  "WORKSPACE_PLACEMENT_CHANGED", "Workspace placement changed; retry the request");
            }
            authorize.run();
            hosts.requireCurrent(stamp);
            if (threadOperations.countOwned(operationId) != roots.size()) {
              throw DomainException.conflict(
                  ChatSpaceThreadOperations.CONFLICT_REASON,
                  "Rebuild operation ownership was fenced");
            }
          });

      rebuildCalled = true;
      commit = hostWorkspace.rebuild(hostTarget, ticket);
      if (commit == null || commit.isBlank()) {
        throw DomainException.unavailable(
            HostWorkspace.WORKSPACE_UNAVAILABLE, "Workspace rebuild produced no baseline commit");
      }
      rebuildSucceeded = true;
      hosts.requireCurrent(stamp);
      requireVisible(actor, spaceId, threadId);
    } catch (RuntimeException failure) {
      boolean release = rebuildSucceeded || !rebuildCalled;
      if (!release) {
        try {
          hostWorkspace.fenceRebuild(hostTarget);
          release = true;
        } catch (RuntimeException fenceFailure) {
          failure.addSuppressed(fenceFailure);
          release = false;
        }
      }
      if (release) {
        rebuildRecovery.releaseOwned(threadId, operationId);
      }
      // Once the host was called, even a failed final recheck cannot prove nothing changed.
      if (!rebuildCalled && failure instanceof DomainException domainFailure) {
        throw domainFailure;
      }
      throw DomainException.unavailable(
          HostWorkspace.WORKSPACE_UNAVAILABLE, "Workspace rebuild failed", failure);
    }
    // Outside the rebuild try/catch: a release failure must not trigger a second release or fence.
    rebuildRecovery.releaseOwned(threadId, operationId);
    return new ChatSpaceThreadWorkspaceDTO(
        WorkspaceMode.MANAGED, target.cwd(), commit, null, false);
  }

  ChatSpaceThreadWorkspaceDTO statusOf(Resolved target, Long actor, Long spaceId) {
    if (target.mode() != WorkspaceMode.MANAGED) {
      return new ChatSpaceThreadWorkspaceDTO(
          target.mode(), target.cwd(), null, WorkspaceVersions.REASON_EXISTING_WORKSPACE, false);
    }
    HostStamp stamp = hosts.ready(EnvironmentId.of(target.environmentId())).orElse(null);
    if (stamp == null) {
      return new ChatSpaceThreadWorkspaceDTO(
          target.mode(), target.cwd(), null, HOST_OFFLINE, false);
    }
    if (!hostWorkspace.available(stamp)) {
      return new ChatSpaceThreadWorkspaceDTO(
          target.mode(), target.cwd(), null, HostWorkspace.WORKSPACE_GIT_UNAVAILABLE, false);
    }
    Status status = hostWorkspace.inspect(new Target(stamp, target.sessionId(), target.threadId()));
    return new ChatSpaceThreadWorkspaceDTO(
        target.mode(),
        target.cwd(),
        status.commit(),
        status.unavailableReason(),
        invalidated(status)
            && relations.membership(spaceId, actor).orElse(null) == SpaceRelations.Role.OWNER);
  }

  ChatSpaceWorkspaceCheckpointDTO checkpointOf(Resolved target, Long entryId) {
    return versions
        .findSnapshot(target.sessionId(), entryId)
        .filter(snapshot -> !snapshot.pending())
        .map(
            snapshot ->
                new ChatSpaceWorkspaceCheckpointDTO(snapshot.commitId(), snapshot.missingReason()))
        .orElseGet(() -> new ChatSpaceWorkspaceCheckpointDTO(null, COMMIT_UNAVAILABLE));
  }

  Optional<String> commitFor(Resolved target, Long entryId) {
    return versions.findCommit(target.sessionId(), entryId).filter(value -> !value.isBlank());
  }

  HostStamp readyHost(Resolved target) {
    return hosts.ready(EnvironmentId.of(target.environmentId())).orElse(null);
  }

  List<HostWorkspace.Change> diffCommits(Resolved target, String fromCommit, String toCommit) {
    HostStamp stamp = readyHost(target);
    if (stamp == null) {
      throw DomainException.unavailable(HOST_OFFLINE, "Environment is offline");
    }
    return hostWorkspace.diff(stamp, target.sessionId(), fromCommit, toCommit);
  }

  /**
   * Re-reads live execution identity and revocations. Internal subagents at any delegation depth
   * are served; access.revoked still verifies every explicit delegation edge and share grant along
   * the chain.
   */
  boolean validExecutionScope(Execution execution, @Nullable Long executionId) {
    return validExecutionScope(execution, executionId, false);
  }

  private boolean validExecutionScope(
      Execution execution, @Nullable Long executionId, boolean publicOnly) {
    if (executionId == null) {
      return false;
    }
    // Compare and rebuild invoke this callback while holding target locks. The source execution
    // and its current grants must be read together, outside that READ COMMITTED transaction.
    return Boolean.TRUE.equals(
        executionChecks.execute(
            status -> {
              var active = runtimes.getObject().findActiveExecution(executionId).orElse(null);
              if (active == null) {
                return false;
              }
              var turn = active.turn();
              if (publicOnly
                  && (!turn.delegationPath().isEmpty()
                      || !active.rootThreadId().equals(execution.rootThread())
                      || !active.sessionId().equals(execution.rootSession())
                      || !active.environmentId().value().equals(execution.environment()))) {
                return false;
              }
              return turn.controlId().equals(execution.controlId())
                  && turn.actorId().equals(execution.actor())
                  && turn.spaceId().equals(execution.space())
                  && !access.revoked(turn);
            }));
  }

  record ComparisonCut(Resolved source, HostStamp host, Long targetHead) {}

  // Short admission snapshots bracket host I/O. The running target need not be idle.
  ComparisonCut comparisonCut(ExecutionRequest input, WorkspaceOperationArgs.Compare request) {
    Execution execution = input.execution();
    Long actor = execution.actor();
    Long space = execution.space();
    Long session = execution.rootSession();
    Long targetId = execution.rootThread();
    if (session == null
        || !session.equals(execution.session())
        || targetId == null
        || !input.authorized().getAsBoolean()) {
      throw DomainException.forbidden("EXECUTION_FORBIDDEN", "Expected an active public execution");
    }
    return Objects.requireNonNull(
        transactions.execute(
            status -> {
              access.lockUse(
                  actor,
                  space,
                  List.of(new SpaceAccess.Asset(AssetKind.ENVIRONMENT, execution.environment())),
                  false);
              relations.lockPlacement(space, session).orElseThrow(ChatSpaceWorkspaces::notFound);
              var source = requireVisible(actor, space, request.source());
              var target = requireVisible(actor, space, targetId);
              if (source.threadId().equals(targetId)
                  || source.mode() != WorkspaceMode.MANAGED
                  || target.mode() != WorkspaceMode.MANAGED
                  || !session.equals(source.sessionId())
                  || !session.equals(target.sessionId())
                  || !execution.environment().equals(target.environmentId())
                  || !execution.environment().equals(source.environmentId())
                  || !execution.cwd().equals(target.cwd())) {
                throw DomainException.conflict(
                    "WORKSPACE_COMPARE_UNSUPPORTED",
                    "Expected two managed branches in the current Session");
              }
              admission.lockOwnedThreads(List.of(source.threadId(), targetId));
              threadOperations.requireFree(source.threadId());
              threadOperations.requireFree(targetId);
              var runtime = runtimes.getObject();
              var sourceState =
                  runtime
                      .findThreadState(source.threadId())
                      .orElseThrow(ChatSpaceWorkspaces::notFound);
              if (!request.head().equals(sourceState.headEntryId())) {
                throw DomainException.conflict(
                    "TURN_HEAD_CHANGED", "Source head no longer matches");
              }
              if (versions.isPending(source.threadId())
                  || !runtime.isTreeConverged(source.threadId())) {
                throw DomainException.conflict(
                    "WORKSPACE_THREAD_BUSY", "Source workspace is not stable");
              }
              var targetHead =
                  runtime
                      .findThreadState(targetId)
                      .orElseThrow(ChatSpaceWorkspaces::notFound)
                      .headEntryId();
              if (targetHead == null
                  || !validExecutionScope(execution, input.executionId(), true)) {
                throw DomainException.forbidden(
                    "EXECUTION_FORBIDDEN", "Execution is no longer authorized");
              }
              HostStamp stamp =
                  hosts
                      .ready(EnvironmentId.of(target.environmentId()))
                      .orElseThrow(
                          () ->
                              DomainException.unavailable(HOST_OFFLINE, "Environment is offline"));
              return new ComparisonCut(source, stamp, targetHead);
            }));
  }

  boolean hasTurnEndsOnPath(Resolved target, Long... entryIds) {
    var history = runtimes.getObject().getThreadHistory(target.threadId());
    if (!history.thread().sessionId().equals(target.sessionId())) {
      return false;
    }
    Set<Long> remaining = new HashSet<>();
    Arrays.stream(entryIds).forEach(remaining::add);
    for (Entry entry : history.path().entries()) {
      if (remaining.contains(entry.id())
          && entry.sessionId().equals(target.sessionId())
          && entry.payload().type() == EntryType.TURN_END) {
        remaining.remove(entry.id());
      }
    }
    return remaining.isEmpty();
  }

  private void requireCapabilityAccess(Long actor, Long spaceId, Long environmentId) {
    if (!access.isMember(actor, spaceId) || !access.canUseEnv(actor, environmentId, spaceId)) {
      throw notFound();
    }
  }

  private HostStamp requireCapableHost(Long environmentId) {
    HostStamp stamp =
        hosts
            .ready(EnvironmentId.of(environmentId))
            .orElseThrow(() -> DomainException.unavailable(HOST_OFFLINE, "Environment is offline"));
    if (!hostWorkspace.available(stamp)) {
      throw DomainException.unavailable(
          HostWorkspace.WORKSPACE_GIT_UNAVAILABLE,
          "Git is unavailable on the selected Environment");
    }
    return stamp;
  }

  private static boolean invalidated(@Nullable Status status) {
    return status != null
        && (status.commit() == null || status.commit().isBlank())
        && status.unavailableReason() != null
        && HostWorkspace.SAFE_REBUILD_REASONS.contains(status.unavailableReason());
  }

  Resolved requireVisible(Long actor, Long spaceId, Long threadId) {
    Resolved target = resolveOrNull(actor, spaceId, threadId);
    if (target == null) {
      throw notFound();
    }
    return target;
  }

  /** Null covers non-members, wrong space, revoked env grants and non-public roots identically. */
  private @Nullable Resolved resolveOrNull(Long actor, Long spaceId, Long threadId) {
    Directory directory = workspaces.find(threadId).orElse(null);
    if (directory == null) {
      return null;
    }
    var placement = access.visiblePlacement(actor, directory.sessionId()).orElse(null);
    if (placement == null
        || !spaceId.equals(placement.spaceId())
        || !placement.environmentId().equals(directory.environmentId())
        || !access.canUseEnv(actor, directory.environmentId(), spaceId)
        || !isPublicRoot(threadId, directory.sessionId())) {
      return null;
    }
    return new Resolved(
        threadId,
        directory.sessionId(),
        directory.environmentId(),
        directory.mode(),
        directory.cwd());
  }

  private boolean isPublicRoot(Long threadId, Long sessionId) {
    return harness.threadRoots(List.of(threadId)).stream()
        .anyMatch(
            root ->
                root.threadId().equals(threadId)
                    && root.threadId().equals(root.rootId())
                    && root.kind() == ThreadKind.USER
                    && root.sessionId().equals(sessionId));
  }

  private static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }
}
