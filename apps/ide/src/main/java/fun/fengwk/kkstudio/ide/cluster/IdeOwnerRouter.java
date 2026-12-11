package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.view.IdeUuids;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * IDE owner 路由：按当前 owner 快照决定本地交付还是单跳内部转发。
 *
 * <p>本地 owner 直接调用同一 JVM 的 {@link IdeViewService}；远端 owner 最多一次认证 HTTP 转发到目标的内部 REST，绝不自动重放。
 * 浏览器请求可以落在第三节点，claim 前的事件节点核对在 owner 完成。
 */
public final class IdeOwnerRouter {

  private final ClusterNodeRegistry registry;
  private final IdeClusterClient client;
  private final IdeViewService local;

  public IdeOwnerRouter(
      ClusterNodeRegistry registry, IdeClusterClient client, IdeViewService local) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.client = Objects.requireNonNull(client, "client");
    this.local = Objects.requireNonNull(local, "local");
  }

  public EnvironmentIdeViewDTO openView(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeOpenViewDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(request, "request");
    String parsedViewId = parseViewId(viewId);
    return openView(environmentId, viewId, request, principal, null, null, null);
  }

  public EnvironmentIdeViewDTO openView(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeOpenViewDTO request,
      StudioPrincipal principal,
      String studioSessionProof,
      String studioOrigin,
      String ideOrigin) {
    Objects.requireNonNull(request, "request");
    String parsedViewId = parseViewId(viewId);
    return route(
        environmentId,
        () ->
            local.openView(
                environmentId,
                parsedViewId,
                request,
                principal,
                studioSessionProof,
                studioOrigin,
                ideOrigin),
        owner ->
            client.openView(
                environmentId,
                owner,
                parsedViewId,
                request,
                principal,
                studioSessionProof,
                studioOrigin,
                ideOrigin));
  }

  public EnvironmentIdeViewDTO changeDirectory(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeChangeDirectoryDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(request, "request");
    String parsedViewId = parseViewId(viewId);
    return route(
        environmentId,
        () -> local.changeDirectory(environmentId, parsedViewId, request, principal),
        owner -> client.changeDirectory(environmentId, owner, parsedViewId, request, principal));
  }

  public void focusTerminal(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(request, "request");
    String parsedViewId = parseViewId(viewId);
    routeAction(
        environmentId,
        () -> local.focusTerminal(environmentId, parsedViewId, request, principal),
        owner -> client.focusTerminal(environmentId, owner, parsedViewId, request, principal));
  }

  public void openAttachment(
      EnvironmentId environmentId,
      String viewId,
      String sessionId,
      String resourceId,
      StudioPrincipal principal,
      EnvironmentIdeViewBindingDTO request) {
    Objects.requireNonNull(request, "request");
    String parsedViewId = parseViewId(viewId);
    String parsedSessionId = IdeUuids.requireInput(sessionId, "sessionId").toString();
    String parsedResourceId = IdeUuids.requireInput(resourceId, "resourceId").toString();
    routeAction(
        environmentId,
        () ->
            local.openAttachment(
                environmentId, parsedViewId, parsedSessionId, parsedResourceId, principal, request),
        owner ->
            client.openAttachment(
                environmentId,
                owner,
                parsedViewId,
                parsedSessionId,
                parsedResourceId,
                request,
                principal));
  }

  public void collapseMobile(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(request, "request");
    String parsedViewId = parseViewId(viewId);
    routeAction(
        environmentId,
        () -> local.collapseMobile(environmentId, parsedViewId, request, principal),
        owner -> client.collapseMobile(environmentId, owner, parsedViewId, request, principal));
  }

  public void closeView(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeCloseViewDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(request, "request");
    String parsedViewId = parseViewId(viewId);
    routeAction(
        environmentId,
        () -> local.closeView(environmentId, parsedViewId, request, principal),
        owner -> client.closeView(environmentId, owner, parsedViewId, request, principal));
  }

  public List<EnvironmentIdeManagedWindowDTO> listManagedWindows(
      EnvironmentId environmentId, StudioPrincipal principal) {
    return route(
        environmentId,
        () -> local.listManagedWindows(environmentId, principal.userId()),
        owner -> client.listManagedWindows(environmentId, owner, principal));
  }

  private <T> T route(
      EnvironmentId environmentId,
      Supplier<T> localCall,
      Function<ClusterOwnerRoute, T> remoteCall) {
    Objects.requireNonNull(environmentId, "environmentId");
    ClusterOwnerRoute owner =
        registry
            .route(environmentId)
            .orElseThrow(
                () ->
                    DomainException.unavailable(
                        "DAEMON_NOT_READY", "environment IDE owner route is unavailable"));
    return owner.local() ? localCall.get() : remoteCall.apply(owner);
  }

  private void routeAction(
      EnvironmentId environmentId, Runnable localCall, Consumer<ClusterOwnerRoute> remoteCall) {
    route(
        environmentId,
        () -> {
          localCall.run();
          return null;
        },
        owner -> {
          remoteCall.accept(owner);
          return null;
        });
  }

  private static String parseViewId(String viewId) {
    return IdeUuids.requireInput(viewId, "viewId").toString();
  }
}
