package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.BindingCommand;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.ChangeDirectory;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.CloseView;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.OpenView;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryRequestDTO;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryResponseDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.io.IOException;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.Objects;

/** Sends IDE metadata commands to the READY owner through one non-retrying node RPC. */
public class IdeClusterClient {

  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  private final NodeRpc rpc;

  public IdeClusterClient(NodeRpc rpc) {
    this.rpc = Objects.requireNonNull(rpc, "rpc");
  }

  public IdeRecoveryResponseDTO recovery(
      EnvironmentId id,
      ClusterOwnerRoute owner,
      IdeRecoveryRequestDTO request,
      StudioPrincipal principal) {
    return call(
        owner, IdeNodeRpc.RECOVERY, new IdeNodeRpc.Recovery(id.value(), request, principal));
  }

  public EnvironmentIdeViewDTO openView(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeOpenViewDTO request,
      StudioPrincipal principal,
      StudioSessionDigest studioSessionDigest,
      String studioOrigin,
      String ideOrigin) {
    Objects.requireNonNull(studioSessionDigest, "studioSessionDigest");
    Objects.requireNonNull(studioOrigin, "studioOrigin");
    Objects.requireNonNull(ideOrigin, "ideOrigin");
    return call(
        owner,
        IdeNodeRpc.OPEN_VIEW,
        new OpenView(
            environmentId.value(),
            viewId,
            new IdeOpenViewCommand(request, studioSessionDigest, studioOrigin, ideOrigin),
            principal));
  }

  public EnvironmentIdeViewDTO changeDirectory(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeChangeDirectoryDTO request,
      StudioPrincipal principal) {
    return call(
        owner,
        IdeNodeRpc.CHANGE_DIRECTORY,
        new ChangeDirectory(environmentId.value(), viewId, request, principal));
  }

  public void collapseMobile(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    call(
        owner,
        IdeNodeRpc.COLLAPSE_MOBILE,
        new BindingCommand(environmentId.value(), viewId, request, principal));
  }

  public void closeView(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeCloseViewDTO request,
      StudioPrincipal principal) {
    call(
        owner,
        IdeNodeRpc.CLOSE_VIEW,
        new CloseView(environmentId.value(), viewId, request, principal));
  }

  private <Q, R> R call(ClusterOwnerRoute owner, NodeRpc.Procedure<Q, R> procedure, Q request) {
    try {
      return rpc.call(owner.nodeInstanceId(), procedure, request, REQUEST_TIMEOUT);
    } catch (NodeRpc.Failure failure) {
      throw mapFailure(failure);
    } catch (NodeRpc.Unavailable failure) {
      for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
        if (cause instanceof WebSocketHandshakeException rejection
            && (rejection.getResponse().statusCode() == 403
                || rejection.getResponse().statusCode() == 401)) {
          throw DomainException.unavailable(
              "IDE_UNAUTHORIZED", "cluster IDE authentication failed", failure);
        }
      }
      String reason = failure.admitted() ? "IDE_OUTCOME_UNKNOWN" : "IDE_UNAVAILABLE";
      throw DomainException.unavailable(reason, "cluster IDE owner is unreachable", failure);
    } catch (IOException failure) {
      throw DomainException.unavailable(
          "IDE_OUTCOME_UNKNOWN", "cluster IDE owner is unreachable", failure);
    }
  }

  private static DomainException mapFailure(NodeRpc.Failure failure) {
    if (NodeRpc.REQUEST_TOO_LARGE.equals(failure.code())) {
      return DomainException.validation(
          "environment", "cluster IDE metadata request body is too large");
    }
    if (NodeRpc.RESPONSE_TOO_LARGE.equals(failure.code())) {
      return DomainException.unavailable(
          "IDE_UNAVAILABLE", "cluster IDE owner response exceeds the metadata limit");
    }
    if (NodeRpc.INVALID_RESPONSE.equals(failure.code())) {
      return DomainException.unavailable(
          "IDE_UNAVAILABLE", "cluster IDE owner returned an invalid response");
    }
    String[] parts = failure.code().split(":", -1);
    if (parts.length == 4 && "domain".equals(parts[0])) {
      String code = parts[1];
      String reason = parts[2].matches("[A-Z0-9]+(_[A-Z0-9]+)*") ? parts[2] : "";
      String resource = parts[3];
      String message = failure.getMessage();
      return switch (code) {
        case "VALIDATION" -> reason.isEmpty()
            ? DomainException.validation(resource.isEmpty() ? "environment" : resource, message)
            : DomainException.validationReason(reason, message);
        case "NOT_FOUND" -> reason.isEmpty()
            ? DomainException.notFound(resource.isEmpty() ? "environment" : resource, message)
            : resource.isEmpty()
                ? DomainException.notFoundReason(reason, message)
                : DomainException.notFound(resource, reason, message);
        case "CONFLICT" -> DomainException.conflict(
            reason.isEmpty() ? "IDE_CONFLICT" : reason, message);
        case "UNAVAILABLE" -> DomainException.unavailable(
            reason.isEmpty() ? "IDE_UNAVAILABLE" : reason, message);
        case "UPSTREAM_FAILED" -> DomainException.upstream(
            resource.isEmpty() ? "environment" : resource, message);
        case "UNAUTHORIZED" -> DomainException.unavailable("IDE_UNAUTHORIZED", message);
        default -> DomainException.unavailable("IDE_UNAVAILABLE", message);
      };
    }
    return DomainException.unavailable("IDE_UNAVAILABLE", "cluster IDE owner rejected the request");
  }
}
