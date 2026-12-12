package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletResponse;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess.Proof;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess.Proofs;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 意图：bootstrap 与数据面只接受权威快照中仍匹配的 cookie；handler 只看 cookie 与快照，不维护第二份授权真相。 */
class IdeBrowserSessionHandlerAndAuthorizerTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID BROWSER_SESSION =
      UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final UUID EVENT_NODE = UUID.fromString("44444444-4444-4444-8444-444444444444");
  private static final UUID CONNECTION = UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final UUID CLAIM = UUID.fromString("66666666-6666-4666-8666-666666666666");
  private static final UUID USER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final UUID LOGIN_SESSION = UUID.fromString("99999999-9999-4999-8999-999999999999");
  private static final String PUBLIC_KEY = "A".repeat(43);
  private static final UUID CHAT_SPACE_ID = UUID.fromString("88888888-8888-4888-8888-888888888888");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(USER_ID, "test", StudioRole.USER);
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "daemon-1");
  private static final String STUDIO_ORIGIN = "https://studio.example.com";
  private static final String IDE_ORIGIN = "https://ide.example.com";
  private static final StudioSessionDigest DIGEST = new StudioSessionDigest("a".repeat(64));

  @Test
  void authorizerScenarios() {
    Fixture fixture = fixture();

    assertFalse(fixture.authorizer.authorize(ENV, VIEW, null).isPresent());
    assertFalse(fixture.authorizer.authorize(ENV, VIEW, "other=abc").isPresent());
    assertFalse(
        fixture.authorizer.authorize(ENV, VIEW, "kk_ide_session=1; kk_ide_session=2").isPresent());

    Optional<IdeDataViewAuthorizer.IdeDataViewAccess> access =
        fixture.authorizer.authorize(ENV, VIEW, "kk_ide_session=" + fixture.token);
    assertTrue(access.isPresent());
    assertEquals(VIEW, access.get().viewId());
    assertEquals(1L, access.get().bindingEpoch());
    assertTrue(access.get().authorizedWorkspaces().contains("/workspace"));
  }

  @Test
  void dataAuthorizerUsesTheScopeStoredInTheBrowserCookieBinding() {
    IdeBrowserSessionRegistry sessions = sessionRegistry();
    IdeCommandTransport transport = mock(IdeCommandTransport.class);
    when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(IDENTITY));
    IdeViewSnapshotStore snapshots =
        new IdeViewSnapshotStore(environmentId -> Optional.of(IDENTITY));
    snapshots.accept(
        IDENTITY,
        1L,
        List.of(
            new IdeViewSnapshotStore.View(
                VIEW,
                BROWSER_SESSION,
                EVENT_NODE,
                CONNECTION,
                CLAIM,
                1L,
                "/dir",
                "/workspace",
                IdeViewState.OPEN,
                false,
                false,
                CHAT_SPACE_ID)));
    String token =
        sessions.open(
            IDENTITY,
            VIEW.toString(),
            1L,
            "/workspace",
            USER_ID,
            CHAT_SPACE_ID,
            DIGEST,
            STUDIO_ORIGIN,
            IDE_ORIGIN);
    ChatSpaceAccess chatSpaceAccess = mock(ChatSpaceAccess.class);
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(true);
    SessionIdeDataViewAuthorizer authorizer =
        new SessionIdeDataViewAuthorizer(sessions, snapshots, transport, chatSpaceAccess);

    assertTrue(authorizer.authorize(ENV, VIEW, "kk_ide_session=" + token).isPresent());
    verify(chatSpaceAccess).canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID);

    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(false);
    assertFalse(authorizer.authorize(ENV, VIEW, "kk_ide_session=" + token).isPresent());
  }

  @Test
  void authorizerRejectsCurrentRequestAfterEnvironmentAuthorizationIsRevoked() {
    Fixture fixture = fixture();
    when(fixture.chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), null)).thenReturn(false);

    assertFalse(
        fixture.authorizer.authorize(ENV, VIEW, "kk_ide_session=" + fixture.token).isPresent());
    assertFalse(
        fixture.authorizer.belongsToUser(ENV, VIEW, "kk_ide_session=" + fixture.token, USER_ID));
  }

  @Test
  void authorizerAcceptsZeroRootViewOnItsRegisteredWorkspaceOnly() {
    IdeBrowserSessionRegistry sessions = sessionRegistry();
    IdeCommandTransport transport = mock(IdeCommandTransport.class);
    when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(IDENTITY));
    IdeViewSnapshotStore snapshots =
        new IdeViewSnapshotStore(environmentId -> Optional.of(IDENTITY));
    snapshots.accept(
        IDENTITY,
        1L,
        List.of(
            new IdeViewSnapshotStore.View(
                VIEW,
                BROWSER_SESSION,
                EVENT_NODE,
                CONNECTION,
                CLAIM,
                1L,
                null,
                "/workspace",
                IdeViewState.OPEN,
                false,
                false,
                null)));
    ChatSpaceAccess chatSpaceAccess = allowedChatSpaceAccess();
    SessionIdeDataViewAuthorizer authorizer =
        new SessionIdeDataViewAuthorizer(sessions, snapshots, transport, chatSpaceAccess);

    String zeroRootToken =
        sessions.open(
            IDENTITY,
            VIEW.toString(),
            1L,
            "/workspace",
            USER_ID,
            null,
            DIGEST,
            STUDIO_ORIGIN,
            IDE_ORIGIN);
    Optional<IdeDataViewAuthorizer.IdeDataViewAccess> access =
        authorizer.authorize(ENV, VIEW, "kk_ide_session=" + zeroRootToken);

    assertTrue(access.isPresent(), "a zero-root view authorizes on its registered workspace file");
    assertEquals(Set.of("/workspace"), access.get().authorizedWorkspaces());
    assertTrue(authorizer.belongsToUser(ENV, VIEW, "kk_ide_session=" + zeroRootToken, USER_ID));
    assertFalse(
        authorizer.belongsToUser(ENV, VIEW, "kk_ide_session=" + zeroRootToken, UUID.randomUUID()));

    String foreignWorkspaceToken =
        sessions.open(
            IDENTITY,
            VIEW.toString(),
            1L,
            "/elsewhere",
            USER_ID,
            null,
            DIGEST,
            STUDIO_ORIGIN,
            IDE_ORIGIN);
    assertFalse(
        authorizer.authorize(ENV, VIEW, "kk_ide_session=" + foreignWorkspaceToken).isPresent(),
        "the workspace file, not a directory, is the data-plane authority");
  }

  @Test
  void authorizerRejectsReplacedEpochOrRemovedView() {
    Fixture fixture = fixture();
    fixture.snapshots.accept(
        IDENTITY,
        2L,
        List.of(
            new IdeViewSnapshotStore.View(
                VIEW,
                BROWSER_SESSION,
                EVENT_NODE,
                CONNECTION,
                CLAIM,
                2L,
                "/dir",
                "/workspace",
                IdeViewState.OPEN,
                false,
                false,
                null)));

    assertFalse(
        fixture.authorizer.authorize(ENV, VIEW, "kk_ide_session=" + fixture.token).isPresent(),
        "旧 epoch cookie 不得因同一 view 的新快照继续有效");
  }

  @Test
  void accessRequiresPositiveEpochAndDefensivelyCopiesWorkspaces() {
    Set<String> workspaces = new HashSet<>();
    workspaces.add("/workspace");
    assertThrows(
        IllegalArgumentException.class,
        () -> new IdeDataViewAuthorizer.IdeDataViewAccess(IDENTITY, VIEW, 0L, workspaces),
        "数据面授权不得接受非正 bindingEpoch");

    IdeDataViewAuthorizer.IdeDataViewAccess access =
        new IdeDataViewAuthorizer.IdeDataViewAccess(IDENTITY, VIEW, 1L, workspaces);
    workspaces.add("/other");

    assertEquals(Set.of("/workspace"), access.authorizedWorkspaces());
    assertThrows(
        UnsupportedOperationException.class,
        () -> access.authorizedWorkspaces().add("/other"),
        "授权 workspace 集合不得被调用方原地修改");
  }

  @Test
  void bootstrapSuccessAndFailure() throws IOException {
    Fixture fixture = fixture();
    HttpServletRequest request = browserRequest("GET", new Cookie[0]);
    when(request.getParameter("token")).thenReturn("valid-ticket");
    HttpServletResponse response = mock(HttpServletResponse.class);

    fixture.handler.handleBootstrap(ENV, VIEW, request, response);

    verify(response).setStatus(HttpServletResponse.SC_SEE_OTHER);
    verify(response).setHeader("Cache-Control", "no-store");

    HttpServletRequest invalid = browserRequest("GET", new Cookie[0]);
    when(invalid.getParameter("token")).thenReturn("invalid");
    HttpServletResponse invalidResponse = mock(HttpServletResponse.class);
    fixture.handler.handleBootstrap(ENV, VIEW, invalid, invalidResponse);
    verify(invalidResponse).sendError(HttpServletResponse.SC_GONE);
  }

  @Test
  void bootstrapRedemptionUsesStoredAccountProofWithoutStudioCookie() throws IOException {
    Fixture fixture = fixture();
    HttpServletRequest request = browserRequest("GET", new Cookie[0]);
    when(request.getParameter("token")).thenReturn("valid-ticket");
    HttpServletResponse response = mock(HttpServletResponse.class);

    fixture.handler.handleBootstrap(ENV, VIEW, request, response);

    verify(response).setStatus(HttpServletResponse.SC_SEE_OTHER);
    verify(response).addHeader(eq("Set-Cookie"), anyString());
  }

  @Test
  void bootstrapRejectsRevokedStoredStudioSessionWithoutBrowserCookie() throws IOException {
    Fixture fixture = fixture();
    when(fixture.accounts.authenticateByDigest(DIGEST)).thenReturn(Optional.empty());
    HttpServletRequest request = browserRequest("GET", new Cookie[0]);
    when(request.getParameter("token")).thenReturn("valid-ticket");
    HttpServletResponse response = mock(HttpServletResponse.class);

    fixture.handler.handleBootstrap(ENV, VIEW, request, response);

    verify(response).sendError(HttpServletResponse.SC_GONE);
  }

  @Test
  void bootstrapWithoutCurrentSnapshotIsGone() throws IOException {
    IdeBootstrapTicketService tickets = mock(IdeBootstrapTicketService.class);
    IdeBrowserSessionRegistry sessions = sessionRegistry();
    IdeCommandTransport transport = mock(IdeCommandTransport.class);
    when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(IDENTITY));
    IdeViewSnapshotStore snapshots =
        new IdeViewSnapshotStore(environmentId -> Optional.of(IDENTITY));
    when(tickets.consume("ticket"))
        .thenReturn(
            Optional.of(
                new IdeBootstrapTicketService.Ticket(
                    IDENTITY,
                    VIEW.toString(),
                    1L,
                    "/workspace",
                    USER_ID,
                    null,
                    DIGEST,
                    "https://studio.example.com",
                    "https://ide.example.com")));
    IdeBrowserSessionHandler handler =
        new IdeBrowserSessionHandler(
            tickets,
            sessions,
            snapshots,
            transport,
            mock(IdeBrowserUseAccess.class),
            allowedChatSpaceAccess());
    HttpServletRequest request = browserRequest("GET", new Cookie[0]);
    when(request.getParameter("token")).thenReturn("ticket");
    HttpServletResponse response = mock(HttpServletResponse.class);

    handler.handleBootstrap(ENV, VIEW, request, response);

    verify(response).sendError(HttpServletResponse.SC_GONE);
  }

  @Test
  void bootstrapRejectsTicketOutsideUrlScopeOrReplacedInstance() throws IOException {
    Fixture otherEnvironment = fixture();
    HttpServletRequest otherEnvironmentRequest = browserRequest("GET", new Cookie[0]);
    when(otherEnvironmentRequest.getParameter("token")).thenReturn("valid-ticket");
    when(otherEnvironmentRequest.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE))
        .thenReturn(PRINCIPAL);
    HttpServletResponse otherEnvironmentResponse = mock(HttpServletResponse.class);
    otherEnvironment.handler.handleBootstrap(
        EnvironmentId.parse("99999999-9999-4999-8999-999999999999"),
        VIEW,
        otherEnvironmentRequest,
        otherEnvironmentResponse);
    verify(otherEnvironmentResponse).sendError(HttpServletResponse.SC_GONE);

    Fixture otherView = fixture();
    HttpServletRequest otherViewRequest = browserRequest("GET", new Cookie[0]);
    when(otherViewRequest.getParameter("token")).thenReturn("valid-ticket");
    when(otherViewRequest.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE))
        .thenReturn(PRINCIPAL);
    HttpServletResponse otherViewResponse = mock(HttpServletResponse.class);
    otherView.handler.handleBootstrap(ENV, UUID.randomUUID(), otherViewRequest, otherViewResponse);
    verify(otherViewResponse).sendError(HttpServletResponse.SC_GONE);

    Fixture replaced = fixture();
    when(replaced.transport.connectionIdentity(ENV))
        .thenReturn(Optional.of(new DaemonConnectionIdentity(ENV, "daemon-2")));
    HttpServletRequest replacedRequest = browserRequest("GET", new Cookie[0]);
    when(replacedRequest.getParameter("token")).thenReturn("valid-ticket");
    when(replacedRequest.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE))
        .thenReturn(PRINCIPAL);
    HttpServletResponse replacedResponse = mock(HttpServletResponse.class);
    replaced.handler.handleBootstrap(ENV, VIEW, replacedRequest, replacedResponse);
    verify(replacedResponse).sendError(HttpServletResponse.SC_GONE);
  }

  @Test
  void bootstrapEncodesWorkspacePathWithoutFormSemantics() throws IOException {
    String workspace = "/managed/my project/a+b";
    IdeBootstrapTicketService tickets = mock(IdeBootstrapTicketService.class);
    IdeBrowserSessionRegistry sessions = sessionRegistry();
    IdeCommandTransport transport = mock(IdeCommandTransport.class);
    when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(IDENTITY));
    IdeViewSnapshotStore snapshots =
        new IdeViewSnapshotStore(environmentId -> Optional.of(IDENTITY));
    snapshots.accept(
        IDENTITY,
        1L,
        List.of(
            new IdeViewSnapshotStore.View(
                VIEW,
                BROWSER_SESSION,
                EVENT_NODE,
                CONNECTION,
                CLAIM,
                1L,
                "/dir",
                workspace,
                IdeViewState.OPEN,
                false,
                false,
                CHAT_SPACE_ID)));
    when(tickets.consume("ticket"))
        .thenReturn(
            Optional.of(
                new IdeBootstrapTicketService.Ticket(
                    IDENTITY,
                    VIEW.toString(),
                    1L,
                    workspace,
                    USER_ID,
                    CHAT_SPACE_ID,
                    DIGEST,
                    "https://studio.example.com",
                    "https://ide.example.com")));
    ChatSpaceAccess chatSpaceAccess = mock(ChatSpaceAccess.class);
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(true);
    IdeBrowserSessionHandler handler =
        new IdeBrowserSessionHandler(
            tickets,
            sessions,
            snapshots,
            transport,
            mock(IdeBrowserUseAccess.class),
            chatSpaceAccess);
    HttpServletRequest request = browserRequest("GET", new Cookie[0]);
    when(request.getParameter("token")).thenReturn("ticket");
    HttpServletResponse response = mock(HttpServletResponse.class);

    handler.handleBootstrap(ENV, VIEW, request, response);

    ArgumentCaptor<String> location = ArgumentCaptor.forClass(String.class);
    verify(response).setHeader(eq("Location"), location.capture());
    assertTrue(
        location.getValue().endsWith("?workspace=%2Fmanaged%2Fmy%20project%2Fa%2Bb"),
        location.getValue());
    ArgumentCaptor<String> sessionCookie = ArgumentCaptor.forClass(String.class);
    verify(response).addHeader(eq("Set-Cookie"), sessionCookie.capture());
    String value = sessionCookie.getValue();
    String token = value.substring(value.indexOf('=') + 1, value.indexOf(';'));
    assertEquals(
        CHAT_SPACE_ID, sessions.lookup(token, ENV, VIEW.toString()).orElseThrow().chatSpaceId());
  }

  @Test
  void bootstrapReturnsDefinitiveChatSpaceRevocationAfterCurrentBindingChecks() throws IOException {
    Fixture fixture = fixture();
    when(fixture.chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), null)).thenReturn(false);
    HttpServletRequest request =
        browserRequest("GET", new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token));
    when(request.getParameter("token")).thenReturn("valid-ticket");
    MockHttpServletResponse response = new MockHttpServletResponse();

    fixture.handler.handleBootstrap(ENV, VIEW, request, response);

    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
    assertEquals("application/problem+json", response.getContentType());
    assertTrue(response.getContentAsString().contains("CHAT_SPACE_ACCESS_REVOKED"));
    assertTrue(response.getHeader("Set-Cookie").contains("Max-Age=0"));
    assertTrue(fixture.sessions.lookup(fixture.token, ENV, VIEW.toString()).isEmpty());
    verify(fixture.transport, times(2)).connectionIdentity(ENV);
  }

  @Test
  void sessionRenewalRechecksChatSpaceAccessBeforeExtendingAndClearsDeniedCookie()
      throws IOException {
    Fixture fixture = fixture();
    when(fixture.chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), null)).thenReturn(true, false);
    IdeBrowserUseAccess browserUse = mock(IdeBrowserUseAccess.class);
    when(browserUse.activeBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION, USER_ID))
        .thenReturn(
            Optional.of(
                new Proofs(
                    BROWSER_SESSION,
                    USER_ID,
                    1L,
                    PUBLIC_KEY,
                    LOGIN_SESSION,
                    List.of(new Proof(ENV, VIEW, BROWSER_SESSION, USER_ID, 1L)))));
    IdeBrowserSessionHandler handler =
        new IdeBrowserSessionHandler(
            mock(IdeBootstrapTicketService.class),
            fixture.sessions,
            fixture.snapshots,
            fixture.transport,
            browserUse,
            fixture.chatSpaceAccess);
    HttpServletRequest request =
        browserRequest("POST", new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token));
    MockHttpServletResponse response = new MockHttpServletResponse();

    handler.handleSession(ENV, VIEW, request, response);

    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
    assertEquals("application/problem+json", response.getContentType());
    assertTrue(response.getContentAsString().contains("CHAT_SPACE_ACCESS_REVOKED"));
    assertTrue(response.getHeader("Set-Cookie").contains("Max-Age=0"));
    assertTrue(response.getHeader("Set-Cookie").contains("; Secure"));
    assertTrue(fixture.sessions.lookup(fixture.token, ENV, VIEW.toString()).isEmpty());

    HttpServletRequest laterProbe =
        browserRequest("GET", new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token));
    MockHttpServletResponse unauthorized = new MockHttpServletResponse();
    handler.handleSession(ENV, VIEW, laterProbe, unauthorized);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, unauthorized.getStatus());
    assertNull(unauthorized.getContentType());
  }

  @Test
  void sessionProbeChecksCookieSnapshotAndGeneration() throws IOException {
    Fixture fixture = fixture();
    HttpServletRequest request =
        browserRequest("GET", new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token));
    MockHttpServletResponse response = new MockHttpServletResponse();

    fixture.handler.handleSession(ENV, VIEW, request, response);
    assertEquals(HttpServletResponse.SC_OK, response.getStatus());
    assertEquals(STUDIO_ORIGIN, response.getHeader("Access-Control-Allow-Origin"));
    assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"));
    assertEquals("Origin", response.getHeader("Vary"));

    HttpServletRequest ideOriginRequest =
        browserRequestWithOrigin(
            "GET", IDE_ORIGIN, new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token));
    MockHttpServletResponse ideOriginResponse = new MockHttpServletResponse();
    fixture.handler.handleSession(ENV, VIEW, ideOriginRequest, ideOriginResponse);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, ideOriginResponse.getStatus());
    assertNull(ideOriginResponse.getHeader("Access-Control-Allow-Origin"));

    HttpServletRequest noCookie = browserRequest("GET", new Cookie[0]);
    HttpServletResponse noCookieResponse = mock(HttpServletResponse.class);
    fixture.handler.handleSession(ENV, VIEW, noCookie, noCookieResponse);
    verify(noCookieResponse).setStatus(HttpServletResponse.SC_UNAUTHORIZED);

    when(fixture.transport.connectionIdentity(ENV)).thenReturn(Optional.empty());
    HttpServletResponse disconnected = mock(HttpServletResponse.class);
    fixture.handler.handleSession(
        ENV,
        VIEW,
        browserRequest("GET", new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token)),
        disconnected);
    verify(disconnected).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @Test
  void sessionProbeRejectsUnknownCookieAndStaleOrReplacedBinding() throws IOException {
    Fixture fixture = fixture();

    HttpServletRequest unknownCookie =
        browserRequest(
            "GET",
            new Cookie("other", "1"),
            new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, "unknown"));
    HttpServletResponse unknownCookieResponse = mock(HttpServletResponse.class);
    fixture.handler.handleSession(ENV, VIEW, unknownCookie, unknownCookieResponse);
    verify(unknownCookieResponse).setStatus(HttpServletResponse.SC_UNAUTHORIZED);

    fixture.snapshots.accept(
        IDENTITY,
        2L,
        List.of(
            new IdeViewSnapshotStore.View(
                VIEW,
                BROWSER_SESSION,
                EVENT_NODE,
                CONNECTION,
                CLAIM,
                1L,
                "/dir",
                "/workspace",
                IdeViewState.CLOSING,
                false,
                false,
                null)));
    HttpServletRequest staleSnapshot =
        browserRequest("GET", new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token));
    HttpServletResponse staleSnapshotResponse = mock(HttpServletResponse.class);
    fixture.handler.handleSession(ENV, VIEW, staleSnapshot, staleSnapshotResponse);
    verify(staleSnapshotResponse).setStatus(HttpServletResponse.SC_CONFLICT);

    fixture.snapshots.accept(
        IDENTITY,
        3L,
        List.of(
            new IdeViewSnapshotStore.View(
                VIEW,
                BROWSER_SESSION,
                EVENT_NODE,
                CONNECTION,
                CLAIM,
                1L,
                "/dir",
                "/workspace",
                IdeViewState.OPEN,
                false,
                false,
                null)));
    when(fixture.transport.connectionIdentity(ENV))
        .thenReturn(Optional.of(new DaemonConnectionIdentity(ENV, "daemon-2")));
    HttpServletRequest replaced =
        browserRequest("GET", new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, fixture.token));
    HttpServletResponse replacedResponse = mock(HttpServletResponse.class);
    fixture.handler.handleSession(ENV, VIEW, replaced, replacedResponse);
    verify(replacedResponse).setStatus(HttpServletResponse.SC_CONFLICT);
  }

  private static Fixture fixture() {
    IdeBootstrapTicketService tickets = mock(IdeBootstrapTicketService.class);
    StudioAccountService accounts = mock(StudioAccountService.class);
    when(accounts.authenticateByDigest(DIGEST)).thenReturn(Optional.of(PRINCIPAL));
    IdeBrowserSessionRegistry sessions = new IdeBrowserSessionRegistry(accounts);
    IdeCommandTransport transport = mock(IdeCommandTransport.class);
    when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(IDENTITY));
    IdeViewSnapshotStore snapshots =
        new IdeViewSnapshotStore(environmentId -> Optional.of(IDENTITY));
    snapshots.accept(
        IDENTITY,
        1L,
        List.of(
            new IdeViewSnapshotStore.View(
                VIEW,
                BROWSER_SESSION,
                EVENT_NODE,
                CONNECTION,
                CLAIM,
                1L,
                "/dir",
                "/workspace",
                IdeViewState.OPEN,
                false,
                false,
                null)));
    String token =
        sessions.open(
            IDENTITY,
            VIEW.toString(),
            1L,
            "/workspace",
            USER_ID,
            null,
            DIGEST,
            STUDIO_ORIGIN,
            IDE_ORIGIN);
    when(tickets.consume("valid-ticket"))
        .thenReturn(
            Optional.of(
                new IdeBootstrapTicketService.Ticket(
                    IDENTITY,
                    VIEW.toString(),
                    1L,
                    "/workspace",
                    USER_ID,
                    null,
                    DIGEST,
                    "https://studio.example.com",
                    "https://ide.example.com")));
    ChatSpaceAccess chatSpaceAccess = allowedChatSpaceAccess();
    IdeBrowserSessionHandler handler =
        new IdeBrowserSessionHandler(
            tickets,
            sessions,
            snapshots,
            transport,
            mock(IdeBrowserUseAccess.class),
            chatSpaceAccess);
    SessionIdeDataViewAuthorizer authorizer =
        new SessionIdeDataViewAuthorizer(sessions, snapshots, transport, chatSpaceAccess);
    return new Fixture(
        handler, authorizer, sessions, transport, snapshots, token, chatSpaceAccess, accounts);
  }

  private static IdeBrowserSessionRegistry sessionRegistry() {
    StudioAccountService accounts = mock(StudioAccountService.class);
    when(accounts.authenticateByDigest(DIGEST)).thenReturn(Optional.of(PRINCIPAL));
    return new IdeBrowserSessionRegistry(accounts);
  }

  private static HttpServletRequest browserRequest(String method, Cookie... cookies) {
    return browserRequestWithOrigin(method, STUDIO_ORIGIN, cookies);
  }

  private static HttpServletRequest browserRequestWithOrigin(
      String method, String origin, Cookie... cookies) {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn(method);
    when(request.getScheme()).thenReturn("https");
    when(request.getServerName()).thenReturn("ide.example.com");
    when(request.getServerPort()).thenReturn(443);
    when(request.getHeaders("Origin")).thenReturn(Collections.enumeration(List.of(origin)));
    when(request.getHeader("Origin")).thenReturn(origin);
    when(request.getCookies()).thenReturn(cookies);
    when(request.getContextPath()).thenReturn("");
    when(request.isSecure()).thenReturn(true);
    return request;
  }

  private record Fixture(
      IdeBrowserSessionHandler handler,
      SessionIdeDataViewAuthorizer authorizer,
      IdeBrowserSessionRegistry sessions,
      IdeCommandTransport transport,
      IdeViewSnapshotStore snapshots,
      String token,
      ChatSpaceAccess chatSpaceAccess,
      StudioAccountService accounts) {}

  private static ChatSpaceAccess allowedChatSpaceAccess() {
    ChatSpaceAccess access = mock(ChatSpaceAccess.class);
    when(access.canUseEnv(USER_ID, ENV.value(), null)).thenReturn(true);
    return access;
  }
}
