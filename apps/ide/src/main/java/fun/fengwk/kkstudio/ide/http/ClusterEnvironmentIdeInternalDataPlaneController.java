package fun.fengwk.kkstudio.ide.http;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.cluster.IdeInternalPaths;
import fun.fengwk.kkstudio.ide.gateway.IdeDataPaths;
import fun.fengwk.kkstudio.ide.gateway.IdeForwardedRequest;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayDataPlane;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalRequests;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 跨节点 IDE 数据面的内部 REST / WebSocket 入口。
 *
 * <p>单跳转发的 HTTP 请求与 WebSocket upgrade 均在此完成 HMAC 验证与 owner 核对后， 由 {@link IdeGatewayDataPlane} 交付给本地
 * Daemon 隧道。
 */
@RestController
@RequestMapping(IdeInternalPaths.INTERNAL_IDE_PREFIX + "/{environmentId}")
public class ClusterEnvironmentIdeInternalDataPlaneController {

  private final IdeGatewayDataPlane dataPlane;
  private final ClusterNodeRegistry clusterNodeRegistry;
  private final ClusterInternalAuthentication authentication;

  public ClusterEnvironmentIdeInternalDataPlaneController(
      IdeGatewayDataPlane dataPlane,
      ClusterNodeRegistry clusterNodeRegistry,
      ClusterInternalAuthentication authentication) {
    this.dataPlane = Objects.requireNonNull(dataPlane, "dataPlane");
    this.clusterNodeRegistry = Objects.requireNonNull(clusterNodeRegistry, "clusterNodeRegistry");
    this.authentication = Objects.requireNonNull(authentication, "authentication");
  }

  @RequestMapping("/data-http")
  public void dataHttp(
      @PathVariable UUID environmentId, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    forward(environmentId, request, response);
  }

  @GetMapping("/data-ws")
  public void dataWebSocket(
      @PathVariable UUID environmentId, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    forward(environmentId, request, response);
  }

  private void forward(UUID environmentId, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    // Servlet 参数读取会消费表单正文，只使用参与签名的原始 URL query。
    String rawQuery = request.getQueryString();
    EnvironmentId envId = authenticateAndAuthorize(request, environmentId, rawQuery);
    UUID viewId;
    UUID userId;
    String path;
    HttpServletRequest forwarded;
    try {
      Map<String, List<String>> query = IdeForwardedRequest.parseSignedQuery(rawQuery);
      viewId = Uuids.parseCanonical(requireSingle(query, "viewId"), "viewId");
      userId = Uuids.parseCanonical(requireSingle(query, "userId"), "userId");
      path = requireSingle(query, "path");
      if (query.size() != 3
          || !IdeDataPaths.isSafeViewPath(path)
          || URI.create(path).getRawFragment() != null) {
        throw new IllegalArgumentException("invalid IDE forwarding query");
      }
      forwarded = IdeForwardedRequest.of(request, path);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation("query", "invalid IDE forwarding query");
    }
    forwarded.setAttribute(IdeGatewayConstants.INTERNAL_USER_ID_ATTRIBUTE, userId);
    dataPlane.handleInternalDataPlane(envId, viewId, path, forwarded, response);
  }

  private static String requireSingle(Map<String, List<String>> query, String name) {
    List<String> values = query.get(name);
    if (values == null || values.size() != 1 || values.getFirst().isEmpty()) {
      throw new IllegalArgumentException("expected one IDE forwarding parameter: " + name);
    }
    return values.getFirst();
  }

  /** 认证与 owner 核对先于任何转发；失败不会进入数据面。 */
  private EnvironmentId authenticateAndAuthorize(
      HttpServletRequest request, UUID environmentId, String rawQuery) {
    authentication.verify(
        request.getMethod(),
        ClusterInternalRequests.canonicalPath(request.getRequestURI(), rawQuery),
        ClusterInternalRequests.authHeaders(request));
    EnvironmentId envId = EnvironmentId.of(environmentId);
    boolean local = clusterNodeRegistry.route(envId).filter(ClusterOwnerRoute::local).isPresent();
    if (!local) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE",
          "internal IDE data request does not match this node's READY owner route");
    }
    return envId;
  }
}
