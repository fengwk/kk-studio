package fun.fengwk.kkstudio.ide.gateway;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioOriginPolicy;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamHeader;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * IDE 数据面网关核心：负责同源校验、路由调度、本地隧道交付与远程单跳转发。
 *
 * <p>owner 节点直接通过 {@link EnvironmentIdeStream} 交付流量给 Daemon；非 owner 节点透传至 owner。
 */
@Slf4j
@Component
public class IdeGatewayDataPlane {

  private final ClusterNodeRegistry clusterNodeRegistry;
  private final EnvironmentIdeStreams environmentIdeStreams;
  private final IdeDataViewAuthorizer viewAuthorizer;
  private final IdeBrowserSessionHandler browserSessionHandler;
  private final IdeRemoteDataPlaneForwarder remoteForwarder;
  private final IdeStudioSessionMonitor sessionMonitor;
  private final IdeStreamAuthorization streamAuthorization;

  public IdeGatewayDataPlane(
      ClusterNodeRegistry clusterNodeRegistry,
      EnvironmentIdeStreams environmentIdeStreams,
      IdeDataViewAuthorizer viewAuthorizer,
      IdeBrowserSessionHandler browserSessionHandler,
      IdeRemoteDataPlaneForwarder remoteForwarder,
      IdeStudioSessionMonitor sessionMonitor,
      IdeStreamAuthorization streamAuthorization) {
    this.clusterNodeRegistry = Objects.requireNonNull(clusterNodeRegistry, "clusterNodeRegistry");
    this.environmentIdeStreams =
        Objects.requireNonNull(environmentIdeStreams, "environmentIdeStreams");
    this.viewAuthorizer = Objects.requireNonNull(viewAuthorizer, "viewAuthorizer");
    this.browserSessionHandler =
        Objects.requireNonNull(browserSessionHandler, "browserSessionHandler");
    this.remoteForwarder = Objects.requireNonNull(remoteForwarder, "remoteForwarder");
    this.sessionMonitor = Objects.requireNonNull(sessionMonitor, "sessionMonitor");
    this.streamAuthorization = Objects.requireNonNull(streamAuthorization, "streamAuthorization");
  }

  /**
   * 处理来自浏览器的 IDE 入口流量。
   *
   * @param rawPathAndQuery view 根路径后的相对路径（含 query），以 {@code /} 开头
   */
  public void handleBrowserTraffic(
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(viewId, "viewId");
    Objects.requireNonNull(rawPathAndQuery, "rawPathAndQuery");

    if (isExactEndpoint(rawPathAndQuery, IdeGatewayConstants.BOOTSTRAP_ENDPOINT)) {
      handleBootstrap(environmentId, viewId, rawPathAndQuery, request, response);
      return;
    }
    if (isExactEndpoint(rawPathAndQuery, IdeGatewayConstants.SESSION_ENDPOINT)) {
      handleSession(environmentId, viewId, rawPathAndQuery, request, response);
      return;
    }

    boolean isWs = StudioOriginPolicy.isWebSocketUpgrade(request);
    if (isWs
        ? !StudioOriginPolicy.webSocketHandshakeAllowed(request)
        : !StudioOriginPolicy.httpRequestAllowed(request)) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_FORBIDDEN);
      return;
    }
    if (!IdeDataPaths.isSafeViewPath(rawPathAndQuery)) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_REQUEST);
      return;
    }

    Object principalAttribute = request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE);
    if (!(principalAttribute instanceof StudioPrincipal principal)) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }

    Optional<ClusterOwnerRoute> route = clusterNodeRegistry.route(environmentId);
    if (route.isEmpty()) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      return;
    }

    if (isWs) {
      request.setAttribute(
          IdeStudioSessionMonitor.LISTENER_ATTRIBUTE,
          sessionMonitor.listener(StudioBrowserSession.token(request), principal.userId()));
    }
    if (!route.get().local()) {
      if (isWs) {
        remoteForwarder.forwardWebSocket(
            request, response, route.get(), environmentId, viewId, rawPathAndQuery);
      } else {
        remoteForwarder.forwardDataHttp(
            request, response, route.get(), environmentId, viewId, rawPathAndQuery);
      }
      return;
    }

    Optional<IdeDataViewAuthorizer.IdeDataViewAccess> access =
        viewAuthorizer.authorize(environmentId, viewId, request.getHeader("Cookie"));
    if (access.isEmpty()) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    if (!viewAuthorizer.belongsToUser(
        environmentId, viewId, request.getHeader("Cookie"), principal.userId())) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_FORBIDDEN);
      return;
    }

    executeLocal(
        environmentId,
        viewId,
        rawPathAndQuery,
        request,
        response,
        access.get(),
        principal.userId());
  }

  /** 处理 owner 内部数据面请求（已校验 HMAC，来源为同集群其它节点）。 */
  public void handleInternalDataPlane(
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(viewId, "viewId");
    Objects.requireNonNull(rawPathAndQuery, "rawPathAndQuery");

    if (isExactEndpoint(rawPathAndQuery, IdeGatewayConstants.BOOTSTRAP_ENDPOINT)) {
      browserSessionHandler.handleBootstrap(environmentId, viewId, request, response);
      return;
    }
    if (isExactEndpoint(rawPathAndQuery, IdeGatewayConstants.SESSION_ENDPOINT)) {
      browserSessionHandler.handleSession(environmentId, viewId, request, response);
      return;
    }

    if (!IdeDataPaths.isSafeViewPath(rawPathAndQuery)) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_REQUEST);
      return;
    }

    Object authenticatedUserId =
        request.getAttribute(IdeGatewayConstants.INTERNAL_USER_ID_ATTRIBUTE);
    if (!(authenticatedUserId instanceof UUID userId)) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    Optional<IdeDataViewAuthorizer.IdeDataViewAccess> access =
        viewAuthorizer.authorize(environmentId, viewId, request.getHeader("Cookie"));
    if (access.isEmpty()) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    if (!viewAuthorizer.belongsToUser(environmentId, viewId, request.getHeader("Cookie"), userId)) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_FORBIDDEN);
      return;
    }

    executeLocal(environmentId, viewId, rawPathAndQuery, request, response, access.get(), userId);
  }

  private void executeLocal(
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery,
      HttpServletRequest request,
      HttpServletResponse response,
      IdeDataViewAuthorizer.IdeDataViewAccess access,
      UUID userId)
      throws IOException {
    if (!workspaceQueryAllowed(access, rawPathAndQuery, request)) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_FORBIDDEN);
      return;
    }

    Optional<EnvironmentIdeStream> tunnel = environmentIdeStreams.local(environmentId);
    if (tunnel.isEmpty()) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      return;
    }
    if (!tunnel.get().identity().equals(access.controlIdentity())) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_CONFLICT);
      return;
    }

    boolean isWs = StudioOriginPolicy.isWebSocketUpgrade(request);
    String cookieHeader = request.getHeader("Cookie");
    BooleanSupplier authorizationCheck =
        () ->
            clusterNodeRegistry.route(environmentId).filter(ClusterOwnerRoute::local).isPresent()
                && viewAuthorizer
                    .authorize(environmentId, viewId, cookieHeader)
                    .filter(access::equals)
                    .isPresent()
                && viewAuthorizer.belongsToUser(environmentId, viewId, cookieHeader, userId);
    Map<String, List<String>> forwardHeaders =
        IdeDataHeaderPolicy.forwardRequestHeaders(request, isWs);

    if (isWs) {
      dispatchLocalWebSocket(
          tunnel.get(),
          rawPathAndQuery,
          forwardHeaders,
          request,
          response,
          environmentId,
          viewId,
          access.bindingEpoch(),
          authorizationCheck);
    } else {
      dispatchLocalHttp(
          tunnel.get(),
          rawPathAndQuery,
          forwardHeaders,
          request,
          response,
          environmentId,
          viewId,
          access.bindingEpoch(),
          authorizationCheck);
    }
  }

  private void dispatchLocalHttp(
      EnvironmentIdeStream tunnel,
      String rawPathAndQuery,
      Map<String, List<String>> forwardHeaders,
      HttpServletRequest request,
      HttpServletResponse response,
      EnvironmentId environmentId,
      UUID viewId,
      long bindingEpoch,
      BooleanSupplier authorizationCheck)
      throws IOException {
    EnvironmentIdeStream.Exchange opened =
        openLocalExchange(
            tunnel,
            ideRequest(
                request.getMethod(),
                rawPathAndQuery,
                forwardHeaders,
                viewId,
                bindingEpoch,
                request.getContentLengthLong(),
                false),
            response,
            environmentId,
            viewId);
    if (opened == null) {
      return;
    }
    var exchange = streamAuthorization.protect(environmentId, opened, authorizationCheck);
    AtomicBoolean pumpStopping = new AtomicBoolean();
    Thread pumpThread = pumpRequestBody(exchange, request, pumpStopping);
    try {
      IdeStreamResponse tunnelResponse = awaitResponse(exchange, response, environmentId, viewId);
      if (tunnelResponse == null) {
        return;
      }
      IdeDataHeaderPolicy.applyResponseHeaders(
          tunnelResponse.getStatus(),
          responseHeaders(tunnelResponse),
          request,
          response,
          environmentId,
          viewId,
          false);
      if ("HEAD".equalsIgnoreCase(request.getMethod())
          || tunnelResponse.getStatus() == 204
          || tunnelResponse.getStatus() == 304) {
        return;
      }
      copyResponseBody(exchange, response);
    } catch (Exception error) {
      log.info(
          "local tunnel http transfer failed; phase=LOCAL_TUNNEL_TRANSFER; environmentId={};"
              + " viewId={}; exception={}",
          environmentId,
          viewId,
          error.getClass().getSimpleName());
      if (!response.isCommitted()) {
        IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_GATEWAY);
      }
    } finally {
      pumpStopping.set(true);
      try {
        exchange.close();
      } catch (Exception closeErr) {
        log.debug("failed to close local tunnel exchange", closeErr);
      }
      pumpThread.interrupt();
      awaitPumpStopped(pumpThread);
    }
  }

  /** 打开本地 HTTP 隧道；失败时已写 503 并返回 {@code null}。 */
  private EnvironmentIdeStream.Exchange openLocalExchange(
      EnvironmentIdeStream tunnel,
      IdeStreamOpen tunnelRequest,
      HttpServletResponse response,
      EnvironmentId environmentId,
      UUID viewId)
      throws IOException {
    try {
      return tunnel.open(tunnelRequest);
    } catch (IllegalStateException error) {
      log.info(
          "local tunnel open failed; phase=LOCAL_TUNNEL_OPEN_HTTP; environmentId={}; viewId={};"
              + " exception={}",
          environmentId,
          viewId,
          error.getClass().getSimpleName());
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      return null;
    }
  }

  /** 在独立虚拟线程里把浏览器请求体灌入隧道并结束输出；失败时关闭整条 exchange，Filter 退出前由调用方收敛。 */
  private Thread pumpRequestBody(
      EnvironmentIdeStream.Exchange exchange, HttpServletRequest request, AtomicBoolean stopping) {
    boolean hasBody =
        request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
    return Thread.ofVirtual()
        .name("ide-local-http-pump")
        .start(
            () -> {
              try {
                if (!stopping.get() && hasBody) {
                  try (InputStream in = request.getInputStream()) {
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while (!stopping.get() && (read = in.read(buffer)) >= 0) {
                      if (read > 0) {
                        ByteBuffer bb = ByteBuffer.wrap(buffer, 0, read);
                        exchange
                            .write(bb)
                            .toCompletableFuture()
                            .get(
                                IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT.toSeconds(),
                                TimeUnit.SECONDS);
                      }
                    }
                  }
                }
                if (!stopping.get()) {
                  exchange
                      .endOutput()
                      .toCompletableFuture()
                      .get(
                          IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT.toSeconds(),
                          TimeUnit.SECONDS);
                }
              } catch (Exception error) {
                if (error instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                log.debug("ide local http pump failed", error);
                try {
                  exchange.close();
                } catch (Exception closeErr) {
                  log.debug("failed to close exchange after pump failure", closeErr);
                }
              }
            });
  }

  private static void awaitPumpStopped(Thread pumpThread) {
    try {
      pumpThread.join(IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** 等待 Daemon 响应头；失败时已写 502（仅当尚未提交）并返回 {@code null}。 */
  private IdeStreamResponse awaitResponse(
      EnvironmentIdeStream.Exchange exchange,
      HttpServletResponse response,
      EnvironmentId environmentId,
      UUID viewId)
      throws IOException {
    try {
      return CompletableFuture.supplyAsync(
              () -> {
                try {
                  return exchange.readResponse();
                } catch (IOException error) {
                  throw new CompletionException(error);
                }
              },
              command -> Thread.ofVirtual().start(command))
          .get(IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } catch (Exception error) {
      log.info(
          "local tunnel response headers failed; phase=LOCAL_TUNNEL_RESPONSE_HEADERS;"
              + " environmentId={}; viewId={}; exception={}",
          environmentId,
          viewId,
          error.getClass().getSimpleName());
      if (!response.isCommitted()) {
        IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_GATEWAY);
      }
      return null;
    }
  }

  /** 逐块转发 Daemon 响应体到浏览器；响应输出流由本方法打开并关闭。 */
  private void copyResponseBody(
      EnvironmentIdeStream.Exchange exchange, HttpServletResponse response)
      throws IOException, InterruptedException, ExecutionException, TimeoutException {
    try (OutputStream out = response.getOutputStream()) {
      while (true) {
        ByteBuffer chunk =
            exchange
                .read()
                .toCompletableFuture()
                .get(IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        if (chunk == null) {
          break;
        }
        if (chunk.hasRemaining()) {
          byte[] bytes = new byte[chunk.remaining()];
          chunk.get(bytes);
          out.write(bytes);
          out.flush();
        }
      }
      out.flush();
    }
  }

  private void dispatchLocalWebSocket(
      EnvironmentIdeStream tunnel,
      String rawPathAndQuery,
      Map<String, List<String>> forwardHeaders,
      HttpServletRequest request,
      HttpServletResponse response,
      EnvironmentId environmentId,
      UUID viewId,
      long bindingEpoch,
      BooleanSupplier authorizationCheck)
      throws IOException {
    IdeStreamOpen tunnelRequest =
        ideRequest("GET", rawPathAndQuery, forwardHeaders, viewId, bindingEpoch, -1, true);
    EnvironmentIdeStream.Exchange exchange;
    try {
      exchange =
          streamAuthorization.protect(
              environmentId, tunnel.open(tunnelRequest), authorizationCheck);
    } catch (IllegalStateException error) {
      log.info(
          "local tunnel open ws failed; phase=LOCAL_TUNNEL_OPEN_WS; environmentId={}; viewId={};"
              + " exception={}",
          environmentId,
          viewId,
          error.getClass().getSimpleName());
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      return;
    }
    IdeStreamResponse tunnelResponse;
    try {
      tunnelResponse =
          CompletableFuture.supplyAsync(
                  () -> {
                    try {
                      return exchange.readResponse();
                    } catch (IOException error) {
                      throw new CompletionException(error);
                    }
                  },
                  command -> Thread.ofVirtual().start(command))
              .get(IdeGatewayConstants.DEFAULT_CONNECT_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } catch (Exception error) {
      try {
        exchange.close();
      } catch (Exception closeErr) {
        log.debug("failed to close ws exchange after header error", closeErr);
      }
      log.info(
          "local tunnel ws headers failed; phase=LOCAL_TUNNEL_WS_HEADERS; environmentId={};"
              + " viewId={}; exception={}",
          environmentId,
          viewId,
          error.getClass().getSimpleName());
      if (!response.isCommitted()) {
        IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_GATEWAY);
      }
      return;
    }

    if (tunnelResponse.getWebsocketAccepted() && tunnelResponse.getStatus() == 101) {
      try {
        JettyConnectionHandover.handover(request, 101, responseHeaders(tunnelResponse), exchange);
      } catch (Exception error) {
        log.info(
            "local tunnel ws handover failed; phase=LOCAL_TUNNEL_WS_HANDOVER; environmentId={};"
                + " viewId={}; exception={}",
            environmentId,
            viewId,
            error.getClass().getSimpleName());
        try {
          exchange.close();
        } catch (Exception closeErr) {
          log.debug("failed to close ws exchange after handover failure", closeErr);
        }
        if (!response.isCommitted()) {
          IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_GATEWAY);
        }
      }
    } else {
      try {
        exchange.close();
      } catch (Exception closeErr) {
        log.debug("failed to close ws exchange on non-200 response", closeErr);
      }
      IdeDataHeaderPolicy.sendError(response, tunnelResponse.getStatus());
    }
  }

  private static IdeStreamOpen ideRequest(
      String method,
      String rawPathAndQuery,
      Map<String, List<String>> headers,
      UUID viewId,
      long bindingEpoch,
      long contentLength,
      boolean websocket) {
    IdeStreamOpen.Builder builder =
        IdeStreamOpen.newBuilder()
            .setViewId(viewId.toString())
            .setBindingEpoch(bindingEpoch)
            .setMethod(method)
            .setPathAndQuery(rawPathAndQuery)
            .setWebsocket(websocket);
    if (!websocket && contentLength >= 0) {
      builder.setContentLength(contentLength);
    }
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      builder.addHeaders(
          IdeStreamHeader.newBuilder().setName(entry.getKey()).addAllValues(entry.getValue()));
    }
    return builder.build();
  }

  private static Map<String, List<String>> responseHeaders(IdeStreamResponse response) {
    Map<String, List<String>> headers = new LinkedHashMap<>();
    for (IdeStreamHeader header : response.getHeadersList()) {
      headers
          .computeIfAbsent(header.getName(), ignored -> new ArrayList<>())
          .addAll(header.getValuesList());
    }
    return headers;
  }

  private void handleBootstrap(
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    Optional<ClusterOwnerRoute> route = clusterNodeRegistry.route(environmentId);
    if (route.isEmpty()) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      return;
    }
    if (!route.get().local()) {
      remoteForwarder.forwardManagementHttp(
          request, response, route.get(), environmentId, viewId, rawPathAndQuery);
      return;
    }
    browserSessionHandler.handleBootstrap(environmentId, viewId, request, response);
  }

  private void handleSession(
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    if (!IdeBrowserSessionHandler.allowSessionMethod(request, response)) {
      return;
    }
    // 校验发生在浏览器入口；owner 只接受经集群认证后转发的用户身份。
    if ("POST".equals(request.getMethod()) && !StudioOriginPolicy.hasExactOrigin(request)) {
      response.setStatus(HttpServletResponse.SC_FORBIDDEN);
      return;
    }
    if (!(request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE)
        instanceof StudioPrincipal)) {
      response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    Optional<ClusterOwnerRoute> route = clusterNodeRegistry.route(environmentId);
    if (route.isEmpty()) {
      IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      return;
    }
    if (!route.get().local()) {
      remoteForwarder.forwardManagementHttp(
          request, response, route.get(), environmentId, viewId, rawPathAndQuery);
      return;
    }
    browserSessionHandler.handleSession(environmentId, viewId, request, response);
  }

  /**
   * 受管绑定只认登记的 workspace 文件：{@code folder}/{@code ew} 选择与不匹配的 {@code workspace} 都不能覆盖绑定。
   *
   * <p>只解析原始 URL Query String，绝不调用 {@code request.getParameter*} 触碰 {@code
   * application/x-www-form-urlencoded} 请求体流。
   */
  private static boolean workspaceQueryAllowed(
      IdeDataViewAuthorizer.IdeDataViewAccess access,
      String rawPathAndQuery,
      HttpServletRequest request) {
    int question = rawPathAndQuery.indexOf('?');
    String pathQuery = question < 0 ? null : rawPathAndQuery.substring(question + 1);
    String requestQuery = request.getQueryString();
    if (!queryStringAllowed(access, pathQuery)) {
      return false;
    }
    return Objects.equals(pathQuery, requestQuery) || queryStringAllowed(access, requestQuery);
  }

  private static boolean queryStringAllowed(
      IdeDataViewAuthorizer.IdeDataViewAccess access, String query) {
    if (query == null || query.isEmpty()) {
      return true;
    }
    String matchedWorkspace = null;
    for (String pair : query.split("&", -1)) {
      if (pair.isEmpty()) {
        continue;
      }
      int equals = pair.indexOf('=');
      String rawName = equals < 0 ? pair : pair.substring(0, equals);
      String rawValue = equals < 0 ? "" : pair.substring(equals + 1);
      final String name;
      try {
        name = URLDecoder.decode(rawName, StandardCharsets.UTF_8);
      } catch (IllegalArgumentException malformed) {
        return false;
      }
      if ("folder".equals(name) || "ew".equals(name)) {
        return false;
      }
      if ("workspace".equals(name)) {
        if (matchedWorkspace != null) {
          return false;
        }
        final String value;
        try {
          value = URLDecoder.decode(rawValue, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
          return false;
        }
        if (!access.authorizedWorkspaces().contains(value)) {
          return false;
        }
        matchedWorkspace = value;
      }
    }
    return true;
  }

  private static boolean isExactEndpoint(String rawPathAndQuery, String endpoint) {
    if (rawPathAndQuery == null) {
      return false;
    }
    int question = rawPathAndQuery.indexOf('?');
    String path = question < 0 ? rawPathAndQuery : rawPathAndQuery.substring(0, question);
    return endpoint.equals(path);
  }
}
