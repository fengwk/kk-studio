package fun.fengwk.kkstudio.platform.environment.cluster;

import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.io.IOException;
import java.util.UUID;

/** Validates and serves internal HostWorkspace RPCs only on the current local READY owner. */
final class EnvironmentHostWorkspaceRpcHandler {

  private final EnvironmentHostRoutes hostRoutes;
  private final EnvironmentHostWorkspaceAdapter workspace;

  EnvironmentHostWorkspaceRpcHandler(
      NodeRpc rpc, EnvironmentHostRoutes hostRoutes, EnvironmentHostWorkspaceAdapter workspace) {
    this.hostRoutes = hostRoutes;
    this.workspace = workspace;
    rpc.register(EnvironmentNodeRpc.WORKSPACE_AVAILABLE, (peer, request) -> available(request));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_PREPARE, (peer, request) -> prepare(request));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_FORK, (peer, request) -> fork(request));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_INSPECT, (peer, request) -> inspect(request));
    rpc.register(
        EnvironmentNodeRpc.WORKSPACE_SNAPSHOT, (peer, request) -> snapshot(request, false));
    rpc.register(
        EnvironmentNodeRpc.WORKSPACE_CAPTURE_READ_ONLY, (peer, request) -> snapshot(request, true));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_ARM_REBUILD, (peer, request) -> armRebuild(request));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_REBUILD, (peer, request) -> rebuild(request));
    rpc.register(
        EnvironmentNodeRpc.WORKSPACE_FENCE_REBUILD, (peer, request) -> fenceRebuild(request));
    rpc.register(
        EnvironmentNodeRpc.WORKSPACE_DELETE_MANAGED, (peer, request) -> deleteManaged(request));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_MERGE_BASE, (peer, request) -> mergeBase(request));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_DIFF, (peer, request) -> diff(request));
    rpc.register(EnvironmentNodeRpc.WORKSPACE_READ, (peer, request) -> read(request));
  }

  Boolean available(EnvironmentNodeRpc.WorkspaceHostRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          boolean result = workspace.available(stamp);
          hostRoutes.requireLocal(stamp);
          return result;
        });
  }

  HostWorkspace.Checkout prepare(EnvironmentNodeRpc.WorkspaceTargetRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          HostWorkspace.Checkout result =
              workspace.prepare(
                  new HostWorkspace.Target(stamp, request.sessionId(), request.threadId()));
          hostRoutes.requireLocal(stamp);
          return result;
        });
  }

  HostWorkspace.Checkout fork(EnvironmentNodeRpc.WorkspaceForkRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          HostWorkspace.Checkout result =
              workspace.fork(
                  new HostWorkspace.Target(stamp, request.sessionId(), request.threadId()),
                  request.commit());
          hostRoutes.requireLocal(stamp);
          return result;
        });
  }

  HostWorkspace.Status inspect(EnvironmentNodeRpc.WorkspaceTargetRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          HostWorkspace.Status result =
              workspace.inspect(
                  new HostWorkspace.Target(stamp, request.sessionId(), request.threadId()));
          hostRoutes.requireLocal(stamp);
          return result;
        });
  }

  EnvironmentNodeRpc.WorkspaceCommitResponse snapshot(
      EnvironmentNodeRpc.WorkspaceSnapshotRequest request, boolean readOnly) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          var target = new HostWorkspace.Target(stamp, request.sessionId(), request.threadId());
          String commit =
              readOnly
                  ? workspace.captureReadOnly(target, request.operationId())
                  : workspace.snapshot(target, request.operationId());
          hostRoutes.requireLocal(stamp);
          return new EnvironmentNodeRpc.WorkspaceCommitResponse(commit);
        });
  }

  EnvironmentNodeRpc.WorkspaceTicketResponse armRebuild(
      EnvironmentNodeRpc.WorkspaceTargetRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          UUID ticket =
              workspace.armRebuild(
                  new HostWorkspace.Target(stamp, request.sessionId(), request.threadId()));
          hostRoutes.requireLocal(stamp);
          return new EnvironmentNodeRpc.WorkspaceTicketResponse(
              EnvironmentHostWorkspaceAdapter.checkedTicket(ticket));
        });
  }

  EnvironmentNodeRpc.WorkspaceCommitResponse rebuild(
      EnvironmentNodeRpc.WorkspaceRebuildRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          UUID ticket = EnvironmentHostWorkspaceAdapter.requireUuid(request.ticket());
          String commit =
              workspace.rebuild(
                  new HostWorkspace.Target(stamp, request.sessionId(), request.threadId()), ticket);
          hostRoutes.requireLocal(stamp);
          return new EnvironmentNodeRpc.WorkspaceCommitResponse(commit);
        });
  }

  Boolean fenceRebuild(EnvironmentNodeRpc.WorkspaceTargetRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          workspace.fenceRebuild(
              new HostWorkspace.Target(stamp, request.sessionId(), request.threadId()));
          hostRoutes.requireLocal(stamp);
          return Boolean.TRUE;
        });
  }

  Boolean deleteManaged(EnvironmentNodeRpc.WorkspaceDeleteRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          requireRequest(request.lastSession());
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          workspace.deleteManaged(
              new HostWorkspace.Target(stamp, request.sessionId(), request.threadId()),
              request.lastSession());
          hostRoutes.requireLocal(stamp);
          return Boolean.TRUE;
        });
  }

  EnvironmentNodeRpc.WorkspaceMergeBaseResponse mergeBase(
      EnvironmentNodeRpc.WorkspaceMergeBaseRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          String commit =
              workspace.mergeBase(stamp, request.sessionId(), request.source(), request.target());
          hostRoutes.requireLocal(stamp);
          return new EnvironmentNodeRpc.WorkspaceMergeBaseResponse(
              commit == null
                  ? JsonNodeFactory.instance.nullNode()
                  : JsonNodeFactory.instance.textNode(commit));
        });
  }

  EnvironmentNodeRpc.WorkspaceChangesResponse diff(EnvironmentNodeRpc.WorkspaceDiffRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          var changes = workspace.diff(stamp, request.sessionId(), request.from(), request.to());
          hostRoutes.requireLocal(stamp);
          return new EnvironmentNodeRpc.WorkspaceChangesResponse(changes);
        });
  }

  EnvironmentNodeRpc.WorkspaceReadResponse read(EnvironmentNodeRpc.WorkspaceReadRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          byte[] bytes =
              workspace.read(
                  stamp, request.sessionId(), request.commit(), request.path(), request.maxBytes());
          hostRoutes.requireLocal(stamp);
          return new EnvironmentNodeRpc.WorkspaceReadResponse(bytes);
        });
  }

  private HostStamp requireHost(Long environmentId, UUID daemonInstanceId) {
    if (environmentId == null || environmentId <= 0 || daemonInstanceId == null) {
      throw DomainException.validation("request", "Environment and Daemon IDs are required");
    }
    var stamp = new HostStamp(EnvironmentId.of(environmentId), daemonInstanceId);
    hostRoutes.requireLocal(stamp);
    return stamp;
  }

  private static void requireRequest(Object request) {
    if (request == null) {
      throw DomainException.validation("request", "Internal workspace RPC request is required");
    }
  }

  private static <T> T execute(Handler<T> handler) throws IOException {
    try {
      return handler.get();
    } catch (DomainException failure) {
      String code = failure.reason() == null ? failure.code().code() : failure.reason();
      throw new NodeRpc.Failure(code, failure.getMessage());
    }
  }

  @FunctionalInterface
  private interface Handler<T> {
    T get();
  }
}
