package fun.fengwk.kkstudio.ide.gateway;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.uri.UrlEncoding;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeGenerationState;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionRegistry.ActiveSession;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionRegistry.BrowserProof;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionRegistry.Session;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionRegistry.Timing;
import fun.fengwk.kkstudio.ide.view.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 浏览器 IDE 的 bootstrap/session 入口：只处理 view 基址下的两个保留端点。
 *
 * <p>bootstrap 消费一次性票据后，依据唯一权威视图快照确认实例/view/epoch/workspace，并用当前 SpaceAccess 校验授权，再设置 view 作用域的
 * HttpOnly cookie；session GET 只读探测，确定授权撤销时撤销对应绑定并清除浏览器 cookie；续期还须验证当前绑定的活动浏览器证明并再次检查授权。
 */
@Component
public final class IdeBrowserSessionHandler {

  private final IdeBootstrapTicketService bootstrapTickets;
  private final IdeBrowserSessionRegistry sessions;
  private final IdeViewSnapshotStore snapshots;
  private final IdeCommandTransport transport;
  private final IdeBrowserUseAccess browserUse;
  private final SpaceAccess chatSpaceAccess;

  public IdeBrowserSessionHandler(
      IdeBootstrapTicketService bootstrapTickets,
      IdeBrowserSessionRegistry sessions,
      IdeViewSnapshotStore snapshots,
      IdeCommandTransport transport,
      IdeBrowserUseAccess browserUse,
      SpaceAccess chatSpaceAccess) {
    this.bootstrapTickets = Objects.requireNonNull(bootstrapTickets, "bootstrapTickets");
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
    this.transport = Objects.requireNonNull(transport, "transport");
    this.browserUse = Objects.requireNonNull(browserUse, "browserUse");
    this.chatSpaceAccess = Objects.requireNonNull(chatSpaceAccess, "chatSpaceAccess");
  }

  Optional<Session> provenSession(EnvironmentId environmentId, UUID viewId, BrowserProof proof) {
    return Optional.ofNullable(sessions.provenSession(environmentId, viewId, proof));
  }

  /** 消费一次性 bootstrap ticket 并设置 view 作用域 cookie。 */
  public void handleBootstrap(
      EnvironmentId environmentId,
      UUID viewId,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(viewId, "viewId");
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Referrer-Policy", "no-referrer");
    if (!"GET".equals(request.getMethod())) {
      response.setHeader("Allow", "GET");
      response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
      return;
    }
    Optional<IdeBootstrapTicketService.Ticket> consumed =
        bootstrapTickets.consume(request.getParameter("token"));
    if (consumed.isEmpty()) {
      response.sendError(HttpServletResponse.SC_GONE);
      return;
    }
    IdeBootstrapTicketService.Ticket ticket = consumed.get();
    if (!ticket.ideOrigin().equals(IdeGatewayOrigins.requestOrigin(request))
        || !ticket.environmentId().equals(environmentId)
        || !ticket.viewId().equals(viewId.toString())
        || !sessions.accountSessionCurrent(ticket.studioSessionDigest(), ticket.userId())) {
      response.sendError(HttpServletResponse.SC_GONE);
      return;
    }
    if (IdeGenerationState.of(transport, ticket.identity()) == IdeGenerationState.REPLACED) {
      response.sendError(HttpServletResponse.SC_GONE);
      return;
    }
    boolean current =
        snapshots
            .snapshot(ticket.identity())
            .flatMap(snapshot -> snapshot.find(viewId))
            .filter(view -> view.state() == IdeViewState.OPEN)
            .filter(view -> !view.bindingReleased())
            .filter(view -> view.bindingEpoch() == ticket.bindingEpoch())
            .filter(view -> view.workspacePath().equals(ticket.workspacePath()))
            .filter(view -> Objects.equals(view.chatSpaceId(), ticket.chatSpaceId()))
            .isPresent();
    if (!current
        || IdeGenerationState.of(transport, ticket.identity()) == IdeGenerationState.REPLACED) {
      response.sendError(HttpServletResponse.SC_GONE);
      return;
    }
    if (!chatSpaceAccess.canUseEnv(ticket.userId(), environmentId.value(), ticket.chatSpaceId())) {
      Session deniedBinding =
          new Session(
              ticket.identity(),
              ticket.viewId(),
              ticket.bindingEpoch(),
              ticket.workspacePath(),
              ticket.userId(),
              ticket.chatSpaceId(),
              ticket.studioSessionDigest(),
              ticket.studioOrigin(),
              ticket.ideOrigin());
      sendAccessRevoked(
          request, response, environmentId, viewId, sessionToken(request), deniedBinding);
      return;
    }
    String cookieValue;
    try {
      cookieValue =
          sessions.open(
              ticket.identity(),
              ticket.viewId(),
              ticket.bindingEpoch(),
              ticket.workspacePath(),
              ticket.userId(),
              ticket.chatSpaceId(),
              ticket.studioSessionDigest(),
              ticket.studioOrigin(),
              ticket.ideOrigin());
    } catch (IllegalStateException scopeChanged) {
      response.sendError(HttpServletResponse.SC_GONE);
      return;
    }

    String base = IdeDataPaths.viewBase(request, environmentId, viewId);
    setSessionCookie(response, base, cookieValue, request.isSecure());
    response.setStatus(HttpServletResponse.SC_SEE_OTHER);
    response.setHeader(
        "Location", base + "?workspace=" + UrlEncoding.encode(ticket.workspacePath()));
  }

  private void setSessionCookie(
      HttpServletResponse response, String base, String cookieValue, boolean secure) {
    StringBuilder cookie =
        new StringBuilder(IdeGatewayConstants.SESSION_COOKIE_NAME)
            .append('=')
            .append(cookieValue)
            .append("; Path=")
            .append(base)
            .append("; Max-Age=")
            .append(sessions.maxAgeSeconds())
            .append("; HttpOnly; SameSite=Strict");
    if (secure) {
      cookie.append("; Secure");
    }
    response.addHeader("Set-Cookie", cookie.toString());
  }

  static boolean allowSessionMethod(HttpServletRequest request, HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    if ("GET".equals(request.getMethod()) || "POST".equals(request.getMethod())) {
      return true;
    }
    response.setHeader("Allow", "GET, POST");
    response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
    return false;
  }

  /** Owner 端处理；浏览器 Origin 在公开入口验证，不使用内部转发的 Host。 */
  public void handleSession(
      EnvironmentId environmentId,
      UUID viewId,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(viewId, "viewId");
    if (!allowSessionMethod(request, response)) {
      return;
    }
    Session binding = sessions.provenSession(environmentId, viewId, BrowserProof.of(request));
    if (binding == null) {
      response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    if (!allowSessionOrigin(request, response, binding.studioOrigin())) {
      response.setStatus(HttpServletResponse.SC_FORBIDDEN);
      return;
    }
    String token = sessionToken(request);
    ActiveSession active = sessions.inspect(token, environmentId, viewId.toString()).orElse(null);
    if (active == null || !active.binding().equals(binding)) {
      response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    UUID userId = binding.userId();
    IdeViewSnapshotStore.View view = currentView(binding, viewId).orElse(null);
    if (view == null) {
      response.setStatus(HttpServletResponse.SC_CONFLICT);
      return;
    }
    int rejection = generationRejection(IdeGenerationState.of(transport, binding.identity()));
    if (rejection != 0) {
      response.setStatus(rejection);
      return;
    }
    if (!chatSpaceAccess.canUseEnv(userId, environmentId.value(), binding.chatSpaceId())) {
      sendAccessRevoked(request, response, environmentId, viewId, token, binding);
      return;
    }

    Timing timing = active.timing();
    if ("POST".equals(request.getMethod())) {
      try {
        IdeBrowserUseAccess.Proof expected =
            new IdeBrowserUseAccess.Proof(
                environmentId, viewId, view.browserSessionId(), userId, view.bindingEpoch());
        boolean proven =
            browserUse
                .activeBoundProofs(
                    view.eventNodeId(), view.connectionId(), view.browserSessionId(), userId)
                .filter(proofs -> proofs.views().contains(expected))
                .isPresent();
        if (!proven) {
          response.setStatus(HttpServletResponse.SC_CONFLICT);
          return;
        }
      } catch (DomainException unavailable) {
        // 查询端口将事件节点错误统一为 IDE_UNAVAILABLE，不能将未知当成有效证明。
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        return;
      }
      // 远程证明查询期间，权威视图或 READY 实例可能已经变化。
      if (currentView(binding, viewId).filter(view::equals).isEmpty()) {
        response.setStatus(HttpServletResponse.SC_CONFLICT);
        return;
      }
      rejection = generationRejection(IdeGenerationState.of(transport, binding.identity()));
      if (rejection != 0) {
        response.setStatus(rejection);
        return;
      }
      if (!chatSpaceAccess.canUseEnv(userId, environmentId.value(), binding.chatSpaceId())) {
        sendAccessRevoked(request, response, environmentId, viewId, token, binding);
        return;
      }
      timing = sessions.renew(token, binding).orElse(null);
      if (timing == null) {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        return;
      }
      setSessionCookie(
          response,
          IdeDataPaths.viewBase(request, environmentId, viewId),
          token,
          request.isSecure());
    }
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType("application/json");
    response
        .getWriter()
        .write(
            "{\"serverTime\":"
                + timing.serverTime().toEpochMilli()
                + ",\"expiresAt\":"
                + timing.expiresAt().toEpochMilli()
                + "}");
  }

  private void sendAccessRevoked(
      HttpServletRequest request,
      HttpServletResponse response,
      EnvironmentId environmentId,
      UUID viewId,
      String token,
      Session binding)
      throws IOException {
    sessions.invalidate(token, binding);
    String base = IdeDataPaths.viewBase(request, environmentId, viewId);
    StringBuilder cookie =
        new StringBuilder(IdeGatewayConstants.SESSION_COOKIE_NAME)
            .append("=; Path=")
            .append(base)
            .append("; Max-Age=0; HttpOnly; SameSite=Strict");
    if (request.isSecure()) {
      cookie.append("; Secure");
    }
    response.addHeader("Set-Cookie", cookie.toString());
    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
    response.setContentType("application/problem+json");
    response
        .getWriter()
        .write(
            "{\"title\":\"IDE access revoked\",\"status\":403,\"code\":\"unauthorized\","
                + "\"reason\":\"CHAT_SPACE_ACCESS_REVOKED\","
                + "\"detail\":\"Access to this IDE environment has been revoked.\"}");
  }

  private Optional<IdeViewSnapshotStore.View> currentView(Session binding, UUID viewId) {
    return snapshots
        .snapshot(binding.identity())
        .flatMap(snapshot -> snapshot.find(viewId))
        .filter(view -> view.state() == IdeViewState.OPEN)
        .filter(view -> !view.bindingReleased())
        .filter(view -> view.bindingEpoch() == binding.bindingEpoch())
        .filter(view -> view.workspacePath().equals(binding.workspacePath()))
        .filter(view -> Objects.equals(view.chatSpaceId(), binding.chatSpaceId()));
  }

  private static String sessionToken(HttpServletRequest request) {
    Cookie[] cookies = request.getCookies();
    if (cookies == null) {
      return null;
    }
    for (Cookie cookie : cookies) {
      // 与 owner 转发使用同一个 Cookie 值。
      if (IdeGatewayConstants.SESSION_COOKIE_NAME.equals(cookie.getName())) {
        return cookie.getValue();
      }
    }
    return null;
  }

  private static boolean allowSessionOrigin(
      HttpServletRequest request, HttpServletResponse response, String studioOrigin) {
    var origins = request.getHeaders("Origin");
    if (origins == null || !origins.hasMoreElements()) {
      return false;
    }
    String origin = origins.nextElement();
    if (origins.hasMoreElements() || !studioOrigin.equals(origin)) {
      return false;
    }
    response.setHeader("Access-Control-Allow-Origin", studioOrigin);
    response.setHeader("Access-Control-Allow-Credentials", "true");
    response.setHeader("Vary", "Origin");
    return true;
  }

  private static int generationRejection(IdeGenerationState state) {
    return switch (state) {
      case CURRENT -> 0;
      case DISCONNECTED -> HttpServletResponse.SC_SERVICE_UNAVAILABLE;
      case REPLACED -> HttpServletResponse.SC_CONFLICT;
    };
  }
}
