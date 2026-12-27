package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Status;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Workspace capability, current state, checkpoint lookup and guarded baseline rebuild. */
@Service
public class ChatSpaceWorkspaces {
  public static final String COMMIT_UNAVAILABLE = "WORKSPACE_COMMIT_UNAVAILABLE";
  static final String EXISTING_UNMANAGED = "EXISTING_WORKSPACE_UNMANAGED";
  static final String HOST_OFFLINE = "ENVIRONMENT_OFFLINE";
  static final String CAPABILITY_UNAVAILABLE = "WORKSPACE_CAPABILITY_UNAVAILABLE";
  private static final String OPERATION_KIND = "WORKSPACE_REBUILD";

  record Resolved(
      UUID threadId, UUID sessionId, UUID environmentId, WorkspaceMode mode, String cwd) {}

  private final SpaceAccess access;
  private final ThreadWorkspaces workspaces;
  private final WorkspaceVersions versions;
  private final EnvironmentHostQueries hosts;
  private final HostWorkspace hostWorkspace;
  private final HarnessPlacementQuery harness;
  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;
  // HarnessRuntime 依赖会话查询与 Shell 通道，延迟获取避免装配环。
  private final ObjectProvider<HarnessRuntime> runtimes;

  public ChatSpaceWorkspaces(
      SpaceAccess access,
      ThreadWorkspaces workspaces,
      WorkspaceVersions versions,
      EnvironmentHostQueries hosts,
      HostWorkspace hostWorkspace,
      HarnessPlacementQuery harness,
      JdbcClient jdbc,
      TransactionTemplate transactions,
      ObjectProvider<HarnessRuntime> runtimes) {
    this.access = access;
    this.workspaces = workspaces;
    this.versions = versions;
    this.hosts = hosts;
    this.hostWorkspace = hostWorkspace;
    this.harness = harness;
    this.jdbc = jdbc;
    this.transactions = transactions;
    this.runtimes = runtimes;
  }

  /** Capability probe never leaks environments the caller cannot use in this space. */
  public ChatSpaceWorkspaceCapabilityDTO capability(
      UUID actor, UUID spaceId, UUID environmentId) {
    if (!access.canUseEnv(actor, environmentId, spaceId)) {
      throw notFound();
    }
    HostStamp stamp = hosts.ready(EnvironmentId.of(environmentId)).orElse(null);
    return new ChatSpaceWorkspaceCapabilityDTO(
        stamp != null && hostWorkspace.available(stamp));
  }

  public ChatSpaceThreadWorkspaceDTO workspace(UUID actor, UUID spaceId, UUID threadId) {
    return statusOf(requireVisible(actor, spaceId, threadId));
  }

  /** Historical turn-end entry must lie on this Thread's canonical path before lookup. */
  public ChatSpaceWorkspaceCheckpointDTO checkpoint(
      UUID actor, UUID spaceId, UUID threadId, UUID turnEndEntryId) {
    Resolved target = requireVisible(actor, spaceId, threadId);
    if (!hasTurnEndsOnPath(target, turnEndEntryId)) {
      throw notFound();
    }
    return checkpointOf(target, turnEndEntryId);
  }

  /**
   * Rebuilds only an invalidated managed target. Persistent occupancy is committed before any
   * Git I/O and released afterwards so no database row or transaction lock spans host calls.
   */
  public ChatSpaceThreadWorkspaceDTO rebuild(UUID actor, UUID spaceId, UUID threadId) {
    Resolved target = requireVisible(actor, spaceId, threadId);
    if (target.mode() != WorkspaceMode.MANAGED) {
      throw DomainException.conflict(
          "WORKSPACE_REBUILD_NOT_MANAGED", "Only managed workspaces can rebuild a baseline");
    }
    HostStamp stamp = requireCapableHost(target.environmentId());
    Target hostTarget = new Target(stamp, target.sessionId(), target.threadId());
    if (!invalidated(hostWorkspace.inspect(hostTarget))) {
      throw DomainException.conflict(
          "WORKSPACE_NOT_INVALIDATED", "Managed workspace history is still available");
    }

    UUID operationId = UUID.randomUUID();
    transactions.execute(
        status -> {
          acquire(actor, spaceId, target, operationId);
          return null;
        });
    try {
      if (!invalidated(hostWorkspace.inspect(hostTarget))) {
        throw DomainException.conflict(
            "WORKSPACE_NOT_INVALIDATED", "Managed workspace history is still available");
      }
      if (!runtimes.getObject().isTreeConverged(threadId)) {
        throw DomainException.conflict("WORKSPACE_THREAD_BUSY", "Thread is not idle");
      }
      String commit = hostWorkspace.rebuild(hostTarget);
      if (commit == null || commit.isBlank()) {
        throw DomainException.unavailable(
            "WORKSPACE_REBUILD_FAILED", "Workspace rebuild produced no baseline commit");
      }
      hosts.requireCurrent(stamp);
      // Recheck live membership and asset grants before returning workspace state after host I/O.
      requireVisible(actor, spaceId, threadId);
      return new ChatSpaceThreadWorkspaceDTO(
          WorkspaceMode.MANAGED, target.cwd(), commit, null);
    } catch (DomainException failure) {
      throw failure;
    } catch (RuntimeException failure) {
      throw DomainException.unavailable(
          "WORKSPACE_REBUILD_FAILED", "Workspace rebuild failed", failure);
    } finally {
      transactions.executeWithoutResult(
          status ->
              jdbc.sql(
                      "delete from chat_space_thread_operation"
                          + " where operation_id = :operation and kind = 'WORKSPACE_REBUILD'")
                  .param("operation", operationId)
                  .update());
    }
  }

  private void acquire(
      UUID actor, UUID spaceId, Resolved target, UUID operationId) {
    // Lock membership (and reject archived spaces or revoked env grants) before inserting occupancy.
    access.lockUse(
        actor,
        spaceId,
        List.of(new SpaceAccess.Asset(AssetKind.ENVIRONMENT, target.environmentId())),
        false);
    Resolved current = resolveOrNull(actor, spaceId, target.threadId());
    if (!target.equals(current)) {
      throw DomainException.conflict(
          "WORKSPACE_PLACEMENT_CHANGED", "Workspace placement changed; retry the request");
    }
    if (!runtimes.getObject().isTreeConverged(target.threadId())) {
      throw DomainException.conflict("WORKSPACE_THREAD_BUSY", "Thread is not idle");
    }
    try {
      jdbc.sql(
              """
              insert into chat_space_thread_operation
                (thread_id, operation_id, space_id, kind, actor_user_id)
              values (:thread, :operation, :space, 'WORKSPACE_REBUILD', :actor)
              """)
          .param("thread", target.threadId())
          .param("operation", operationId)
          .param("space", spaceId)
          .param("actor", actor)
          .update();
    } catch (DuplicateKeyException occupied) {
      throw DomainException.conflict(
          "WORKSPACE_OPERATION_CONFLICT", "Thread is occupied by another workspace operation");
    }
  }

  ChatSpaceThreadWorkspaceDTO statusOf(Resolved target) {
    if (target.mode() != WorkspaceMode.MANAGED) {
      return new ChatSpaceThreadWorkspaceDTO(
          target.mode(), target.cwd(), null, EXISTING_UNMANAGED);
    }
    HostStamp stamp = hosts.ready(EnvironmentId.of(target.environmentId())).orElse(null);
    if (stamp == null) {
      return new ChatSpaceThreadWorkspaceDTO(target.mode(), target.cwd(), null, HOST_OFFLINE);
    }
    if (!hostWorkspace.available(stamp)) {
      return new ChatSpaceThreadWorkspaceDTO(
          target.mode(), target.cwd(), null, CAPABILITY_UNAVAILABLE);
    }
    Status status = hostWorkspace.inspect(new Target(stamp, target.sessionId(), target.threadId()));
    return new ChatSpaceThreadWorkspaceDTO(
        target.mode(), target.cwd(), status.commit(), status.unavailableReason());
  }

  ChatSpaceWorkspaceCheckpointDTO checkpointOf(Resolved target, UUID entryId) {
    return checkpointOfCommit(commitFor(target, entryId));
  }

  private static ChatSpaceWorkspaceCheckpointDTO checkpointOfCommit(Optional<String> commit) {
    return commit
        .map(value -> new ChatSpaceWorkspaceCheckpointDTO(value, null))
        .orElseGet(
            () -> new ChatSpaceWorkspaceCheckpointDTO(null, COMMIT_UNAVAILABLE));
  }

  Optional<String> commitFor(Resolved target, UUID entryId) {
    return versions.findCommit(target.sessionId(), entryId).filter(value -> !value.isBlank());
  }

  HostStamp readyHost(Resolved target) {
    return hosts.ready(EnvironmentId.of(target.environmentId())).orElse(null);
  }

  List<HostWorkspace.Change> diffCommits(
      Resolved target, String fromCommit, String toCommit) {
    HostStamp stamp = readyHost(target);
    if (stamp == null) {
      throw DomainException.unavailable(HOST_OFFLINE, "Environment is offline");
    }
    return hostWorkspace.diff(stamp, target.sessionId(), fromCommit, toCommit);
  }

  Resolved findForExecution(Execution execution, UUID threadId) {
    return resolveOrNull(execution.actor(), execution.space(), threadId);
  }

  /** Re-reads the live execution identity to bound explicit delegation to one layer. */
  boolean validExecutionScope(Execution execution, @Nullable UUID executionId) {
    if (executionId == null) {
      return false;
    }
    var active = runtimes.getObject().findActiveExecution(executionId).orElse(null);
    if (active == null) {
      return false;
    }
    var turn = active.turn();
    return turn.actorId().equals(execution.actor())
        && turn.spaceId().equals(execution.space())
        && turn.delegationPath().size() <= 1
        && !access.revoked(turn);
  }

  boolean hasTurnEndsOnPath(Resolved target, UUID... entryIds) {
    var history = runtimes.getObject().getThreadHistory(target.threadId());
    if (!history.thread().sessionId().equals(target.sessionId())) {
      return false;
    }
    Set<UUID> remaining = new HashSet<>();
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

  private HostStamp requireCapableHost(UUID environmentId) {
    HostStamp stamp =
        hosts.ready(EnvironmentId.of(environmentId))
            .orElseThrow(
                () ->
                    DomainException.unavailable(HOST_OFFLINE, "Environment is offline"));
    if (!hostWorkspace.available(stamp)) {
      throw DomainException.unavailable(
          CAPABILITY_UNAVAILABLE, "Managed workspace Git capability is unavailable");
    }
    return stamp;
  }

  private static boolean invalidated(@Nullable Status status) {
    return status == null || status.commit() == null || status.unavailableReason() != null;
  }

  private Resolved requireVisible(UUID actor, UUID spaceId, UUID threadId) {
    Resolved target = resolveOrNull(actor, spaceId, threadId);
    if (target == null) {
      throw notFound();
    }
    return target;
  }

  /** Null covers non-members, wrong space, revoked env grants and non-public roots identically. */
  private @Nullable Resolved resolveOrNull(UUID actor, UUID spaceId, UUID threadId) {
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

  private boolean isPublicRoot(UUID threadId, UUID sessionId) {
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
