package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.AttachmentCommand;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.BindingCommand;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.ChangeDirectory;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.CloseView;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.ListWindows;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.OpenView;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.WindowList;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.io.IOException;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Sends IDE metadata commands to the READY owner through one non-retrying node RPC. */
public class IdeClusterClient {

  public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

  private final NodeRpc rpc;
  private final Duration requestTimeout;

  public IdeClusterClient(NodeRpc rpc) {
    this(rpc, DEFAULT_REQUEST_TIMEOUT);
  }

  public IdeClusterClient(NodeRpc rpc, Duration requestTimeout) {
    this.rpc = Objects.requireNonNull(rpc, "rpc");
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    if (requestTimeout.isZero() || requestTimeout.isNegative()) {
      throw new IllegalArgumentException("requestTimeout must be positive");
    }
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
            principal),
        true);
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
        new ChangeDirectory(environmentId.value(), viewId, request, principal),
        true);
  }

  public List<EnvironmentIdeManagedWindowDTO> listManagedWindows(
      EnvironmentId environmentId, ClusterOwnerRoute owner, StudioPrincipal principal) {
    WindowList result =
        call(
            owner,
            IdeNodeRpc.LIST_WINDOWS,
            new ListWindows(environmentId.value(), principal.userId()),
            true);
    if (result == null
        || result.windows() == null
        || result.windows().stream().anyMatch(Objects::isNull)) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "cluster IDE owner returned an invalid window list");
    }
    return List.copyOf(result.windows());
  }

  public void focusTerminal(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    call(
        owner,
        IdeNodeRpc.FOCUS_TERMINAL,
        new BindingCommand(environmentId.value(), viewId, request, principal),
        true);
  }

  public void openAttachment(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      String sessionId,
      String resourceId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    call(
        owner,
        IdeNodeRpc.OPEN_ATTACHMENT,
        new AttachmentCommand(
            environmentId.value(), viewId, sessionId, resourceId, request, principal),
        true);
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
        new BindingCommand(environmentId.value(), viewId, request, principal),
        true);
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
        new CloseView(environmentId.value(), viewId, request, principal),
        request.isDiscard());
  }

  private <Q, R> R call(
      ClusterOwnerRoute owner, NodeRpc.Procedure<Q, R> procedure, Q request, boolean mayExecute) {
    try {
      return rpc.call(owner.nodeInstanceId(), procedure, request, requestTimeout);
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
      String reason = mayExecute && failure.admitted() ? "IDE_OUTCOME_UNKNOWN" : "IDE_UNAVAILABLE";
      throw DomainException.unavailable(reason, "cluster IDE owner is unreachable", failure);
    } catch (IOException failure) {
      throw DomainException.unavailable(
          mayExecute ? "IDE_OUTCOME_UNKNOWN" : "IDE_UNAVAILABLE",
          "cluster IDE owner is unreachable",
          failure);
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
      String reason = parts[2].matches("[A-Z][A-Z0-9_]*") ? parts[2] : "";
      String resource = parts[3];
      String message = failure.getMessage();
      return switch (code) {
        case "VALIDATION" -> reason.isEmpty()
            ? DomainException.validation(resource.isEmpty() ? "environment" : resource, message)
            : DomainException.validationReason(reason, message);
        case "NOT_FOUND" -> DomainException.notFound(
            resource.isEmpty() ? "environment" : resource, message);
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
