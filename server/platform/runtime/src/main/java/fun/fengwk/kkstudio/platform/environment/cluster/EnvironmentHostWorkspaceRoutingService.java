package fun.fengwk.kkstudio.platform.environment.cluster;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Routes managed HostWorkspace calls to the exact READY Daemon owner outside database locks. */
public final class EnvironmentHostWorkspaceRoutingService implements HostWorkspace {

  private static final Duration AVAILABLE_RPC_TIMEOUT =
      EnvironmentHostWorkspaceAdapter.AVAILABLE_TIMEOUT.plusSeconds(3);
  private static final Duration QUERY_RPC_TIMEOUT =
      EnvironmentHostWorkspaceAdapter.QUERY_TIMEOUT.plusSeconds(3);
  private static final Duration WRITE_RPC_TIMEOUT =
      EnvironmentHostWorkspaceAdapter.WRITE_TIMEOUT.plusSeconds(3);
  private static final Set<String> PROBE_FALSE_REASONS =
      Set.of(
          EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
          EnvironmentHostQueries.HOST_PREPARATION_STALE,
          WORKSPACE_UNAVAILABLE,
          WORKSPACE_GIT_UNAVAILABLE);

  private final EnvironmentHostRoutes routes;
  private final EnvironmentHostWorkspaceAdapter local;
  private final NodeRpc rpc;

  public EnvironmentHostWorkspaceRoutingService(
      EnvironmentHostRoutes routes, EnvironmentHostWorkspaceAdapter local, NodeRpc rpc) {
    this.routes = routes;
    this.local = local;
    this.rpc = rpc;
  }

  @Override
  public boolean available(HostStamp host) {
    EnvironmentHostWorkspaceAdapter.requireStamp(host);
    try {
      return onOwner(
          host,
          route -> {
            if (route.local()) {
              return local.available(host);
            }
            Boolean value =
                call(
                    route,
                    EnvironmentNodeRpc.WORKSPACE_AVAILABLE,
                    new EnvironmentNodeRpc.WorkspaceHostRequest(
                        host.environmentId().value(), host.daemonInstanceId()),
                    AVAILABLE_RPC_TIMEOUT);
            return Boolean.TRUE.equals(value);
          });
    } catch (DomainException failure) {
      if (failure.reason() != null && PROBE_FALSE_REASONS.contains(failure.reason())) {
        return false;
      }
      throw failure;
    }
  }

  @Override
  public Checkout prepare(Target target) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    return onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            return local.prepare(checked);
          }
          return EnvironmentHostWorkspaceAdapter.checkedCheckout(
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_PREPARE,
                  targetRequest(checked),
                  WRITE_RPC_TIMEOUT));
        });
  }

  @Override
  public Checkout fork(Target target, String commit) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    String checkedCommit = EnvironmentHostWorkspaceAdapter.requireCommit(commit);
    return onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            return local.fork(checked, checkedCommit);
          }
          return EnvironmentHostWorkspaceAdapter.checkedCheckout(
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_FORK,
                  new EnvironmentNodeRpc.WorkspaceForkRequest(
                      checked.host().environmentId().value(),
                      checked.host().daemonInstanceId(),
                      checked.sessionId(),
                      checked.threadId(),
                      checkedCommit),
                  WRITE_RPC_TIMEOUT));
        });
  }

  @Override
  public Status inspect(Target target) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    return onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            return local.inspect(checked);
          }
          return EnvironmentHostWorkspaceAdapter.checkedStatus(
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_INSPECT,
                  targetRequest(checked),
                  QUERY_RPC_TIMEOUT));
        });
  }

  @Override
  public String snapshot(Target target, UUID operationId) {
    return snapshot(target, operationId, false);
  }

  @Override
  public String captureReadOnly(Target target, UUID operationId) {
    return snapshot(target, operationId, true);
  }

  private String snapshot(Target target, UUID operationId, boolean readOnly) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    UUID checkedOperation = EnvironmentHostWorkspaceAdapter.requireUuid(operationId);
    return onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            return readOnly
                ? local.captureReadOnly(checked, checkedOperation)
                : local.snapshot(checked, checkedOperation);
          }
          EnvironmentNodeRpc.WorkspaceCommitResponse response =
              call(
                  route,
                  readOnly
                      ? EnvironmentNodeRpc.WORKSPACE_CAPTURE_READ_ONLY
                      : EnvironmentNodeRpc.WORKSPACE_SNAPSHOT,
                  new EnvironmentNodeRpc.WorkspaceSnapshotRequest(
                      checked.host().environmentId().value(),
                      checked.host().daemonInstanceId(),
                      checked.sessionId(),
                      checked.threadId(),
                      checkedOperation),
                  WRITE_RPC_TIMEOUT);
          return EnvironmentHostWorkspaceAdapter.requiredCommit(response);
        });
  }

  @Override
  public UUID armRebuild(Target target) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    return onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            return EnvironmentHostWorkspaceAdapter.checkedTicket(local.armRebuild(checked));
          }
          return EnvironmentHostWorkspaceAdapter.checkedTicket(
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_ARM_REBUILD,
                  targetRequest(checked),
                  WRITE_RPC_TIMEOUT));
        });
  }

  @Override
  public String rebuild(Target target, UUID ticket) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    UUID checkedTicket = EnvironmentHostWorkspaceAdapter.requireUuid(ticket);
    return onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            return local.rebuild(checked, checkedTicket);
          }
          EnvironmentNodeRpc.WorkspaceCommitResponse response =
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_REBUILD,
                  new EnvironmentNodeRpc.WorkspaceRebuildRequest(
                      checked.host().environmentId().value(),
                      checked.host().daemonInstanceId(),
                      checked.sessionId(),
                      checked.threadId(),
                      checkedTicket),
                  WRITE_RPC_TIMEOUT);
          return EnvironmentHostWorkspaceAdapter.requiredCommit(response);
        });
  }

  @Override
  public void fenceRebuild(Target target) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            local.fenceRebuild(checked);
            return Boolean.TRUE;
          }
          Boolean response =
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_FENCE_REBUILD,
                  targetRequest(checked),
                  WRITE_RPC_TIMEOUT);
          EnvironmentHostWorkspaceAdapter.checkedFence(response);
          return Boolean.TRUE;
        });
  }

  @Override
  public void deleteManaged(Target target, boolean lastSession) {
    Target checked = EnvironmentHostWorkspaceAdapter.requireTarget(target);
    onOwner(
        checked.host(),
        route -> {
          if (route.local()) {
            local.deleteManaged(checked, lastSession);
            return Boolean.TRUE;
          }
          Boolean response =
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_DELETE_MANAGED,
                  new EnvironmentNodeRpc.WorkspaceDeleteRequest(
                      checked.host().environmentId().value(),
                      checked.host().daemonInstanceId(),
                      checked.sessionId(),
                      checked.threadId(),
                      lastSession),
                  WRITE_RPC_TIMEOUT);
          EnvironmentHostWorkspaceAdapter.checkedFence(response);
          return Boolean.TRUE;
        });
  }

  @Override
  public String mergeBase(HostStamp host, Long sessionId, String source, String target) {
    EnvironmentHostWorkspaceAdapter.requireStamp(host);
    Long checkedSession = EnvironmentHostWorkspaceAdapter.requireId(sessionId);
    String checkedSource = EnvironmentHostWorkspaceAdapter.requireCommit(source);
    String checkedTarget = EnvironmentHostWorkspaceAdapter.requireCommit(target);
    return onOwner(
        host,
        route -> {
          if (route.local()) {
            return local.mergeBase(host, checkedSession, checkedSource, checkedTarget);
          }
          EnvironmentNodeRpc.WorkspaceMergeBaseResponse response =
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_MERGE_BASE,
                  new EnvironmentNodeRpc.WorkspaceMergeBaseRequest(
                      host.environmentId().value(),
                      host.daemonInstanceId(),
                      checkedSession,
                      checkedSource,
                      checkedTarget),
                  QUERY_RPC_TIMEOUT);
          return EnvironmentHostWorkspaceAdapter.checkedMergeBase(response);
        });
  }

  @Override
  public List<Change> diff(HostStamp host, Long sessionId, String from, String to) {
    EnvironmentHostWorkspaceAdapter.requireStamp(host);
    Long checkedSession = EnvironmentHostWorkspaceAdapter.requireId(sessionId);
    String checkedFrom = EnvironmentHostWorkspaceAdapter.requireCommit(from);
    String checkedTo = EnvironmentHostWorkspaceAdapter.requireCommit(to);
    return onOwner(
        host,
        route -> {
          if (route.local()) {
            return local.diff(host, checkedSession, checkedFrom, checkedTo);
          }
          EnvironmentNodeRpc.WorkspaceChangesResponse response =
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_DIFF,
                  new EnvironmentNodeRpc.WorkspaceDiffRequest(
                      host.environmentId().value(),
                      host.daemonInstanceId(),
                      checkedSession,
                      checkedFrom,
                      checkedTo),
                  QUERY_RPC_TIMEOUT);
          return EnvironmentHostWorkspaceAdapter.checkedChanges(
              response == null ? null : response.changes());
        });
  }

  @Override
  public byte[] read(HostStamp host, Long sessionId, String commit, String path, int maxBytes) {
    EnvironmentHostWorkspaceAdapter.requireStamp(host);
    Long checkedSession = EnvironmentHostWorkspaceAdapter.requireId(sessionId);
    String checkedCommit = EnvironmentHostWorkspaceAdapter.requireCommit(commit);
    EnvironmentHostWorkspaceAdapter.requireRead(path, maxBytes);
    return onOwner(
        host,
        route -> {
          if (route.local()) {
            return local.read(host, checkedSession, checkedCommit, path, maxBytes);
          }
          EnvironmentNodeRpc.WorkspaceReadResponse response =
              call(
                  route,
                  EnvironmentNodeRpc.WORKSPACE_READ,
                  new EnvironmentNodeRpc.WorkspaceReadRequest(
                      host.environmentId().value(),
                      host.daemonInstanceId(),
                      checkedSession,
                      checkedCommit,
                      path,
                      maxBytes),
                  QUERY_RPC_TIMEOUT);
          return EnvironmentHostWorkspaceAdapter.checkedRead(
              response == null ? null : response.data(), maxBytes);
        });
  }

  private static EnvironmentNodeRpc.WorkspaceTargetRequest targetRequest(Target target) {
    return new EnvironmentNodeRpc.WorkspaceTargetRequest(
        target.host().environmentId().value(),
        target.host().daemonInstanceId(),
        target.sessionId(),
        target.threadId());
  }

  private <T> T onOwner(HostStamp stamp, WorkspaceQuery<T> query) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Host workspace calls must run outside a transaction scope");
    }
    ClusterOwnerRoute route = routes.route(stamp);
    T value = query.apply(route);
    if (route.local()) {
      routes.requireLocal(stamp);
    } else {
      routes.requireCurrent(stamp);
    }
    return value;
  }

  private <Q, R> R call(
      ClusterOwnerRoute route, NodeRpc.Procedure<Q, R> procedure, Q request, Duration timeout) {
    try {
      return rpc.call(route.nodeInstanceId(), procedure, request, timeout);
    } catch (NodeRpc.Failure failure) {
      throw EnvironmentHostWorkspaceAdapter.errorForCode(failure.code());
    } catch (IOException failure) {
      throw EnvironmentHostQueries.unavailable("Host workspace owner is unavailable", failure);
    }
  }

  @FunctionalInterface
  private interface WorkspaceQuery<T> {
    T apply(ClusterOwnerRoute route);
  }
}
