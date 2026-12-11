package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionHandler;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionRegistry;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Role;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Exercises the IDE view cookie boundary with real accounts persisted in Testcontainers PostgreSQL.
 */
class IdeSourceOwnershipPostgresIntegrationTest extends WebPostgresTestSupport {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final String PASSWORD = "two-user-password";
  private static final UUID VIEW_A = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID VIEW_B = UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final DaemonConnectionIdentity DAEMON =
      new DaemonConnectionIdentity(ENV, "test-daemon");

  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService spaces;
  @Autowired private ChatSpaceShares shares;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ChatSpaceAccess chatSpaceAccess;

  /** Each logged-in user bootstraps a view; neither can use the other's view cookie. */
  @Test
  void authenticatedUsersCannotExchangeIdeViewCookies() throws IOException {
    StudioPrincipal first = authenticate("ide-owner-a");
    StudioPrincipal second = authenticate("ide-owner-b");

    IdeBootstrapTicketService tickets = new IdeBootstrapTicketService();
    IdeBrowserSessionRegistry sessions = new IdeBrowserSessionRegistry(accounts);
    IdeCommandTransport transport = mock(IdeCommandTransport.class);
    when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(DAEMON));
    IdeViewSnapshotStore snapshots = new IdeViewSnapshotStore(environmentId -> Optional.of(DAEMON));
    createEnvironment(ENV.value(), first.userId());
    UUID spaceId = spaces.create(first.userId(), "IDE sharing").id();
    snapshots.accept(DAEMON, 1L, List.of(view(VIEW_A, null), view(VIEW_B, spaceId)));
    spaces.putMember(first.userId(), spaceId, second.userId(), Role.MEMBER);
    shares.share(first.userId(), spaceId, AssetKind.ENVIRONMENT, ENV.value());
    IdeBrowserSessionHandler handler =
        new IdeBrowserSessionHandler(
            tickets,
            sessions,
            snapshots,
            transport,
            mock(IdeBrowserUseAccess.class),
            chatSpaceAccess);

    String firstCookie =
        bootstrap(
            handler,
            tickets,
            first,
            accounts.login("ide-owner-a", PASSWORD).token(),
            VIEW_A,
            "/workspaces/first",
            null);
    String secondCookie =
        bootstrap(
            handler,
            tickets,
            second,
            accounts.login("ide-owner-b", PASSWORD).token(),
            VIEW_B,
            "/workspaces/second",
            spaceId);
    assertNotEquals(firstCookie, secondCookie);

    assertSession(handler, first, VIEW_A, firstCookie, HttpServletResponse.SC_OK);
    assertSession(handler, second, VIEW_B, secondCookie, HttpServletResponse.SC_OK);
    assertSession(handler, first, VIEW_B, secondCookie, HttpServletResponse.SC_UNAUTHORIZED);
    assertSession(handler, second, VIEW_A, firstCookie, HttpServletResponse.SC_UNAUTHORIZED);

    shares.unshare(first.userId(), spaceId, AssetKind.ENVIRONMENT, ENV.value());
    assertSession(handler, second, VIEW_B, secondCookie, HttpServletResponse.SC_FORBIDDEN);
    assertSession(handler, first, VIEW_A, firstCookie, HttpServletResponse.SC_OK);
  }

  /** Session visibility for IDE attachment sources is independent of host-use permission. */
  @Test
  void sourceGateUsesPersistedChatSpaceMembership() {
    StudioPrincipal first = authenticate("ide-source-owner-a");
    StudioPrincipal second = authenticate("ide-source-owner-b");
    UUID sessionId = UUID.randomUUID();
    String title = "IDE ownership source";
    jdbc.update(
        "insert into harness_session (id, name, created_at) values (?, ?, current_timestamp)",
        sessionId,
        title);
    var space = spaces.create(first.userId(), title);
    UUID environmentId = UUID.randomUUID();
    createEnvironment(environmentId, first.userId());
    jdbc.update(
        """
        insert into chat_space_item (chat_space_id, harness_session_id, position, environment_id, cwd, created_by_user_id)
        values (?, ?, 0, ?, '/work', ?)
        """,
        space.id(),
        sessionId,
        environmentId,
        first.userId());

    assertTrue(
        chatSpaceAccess.visiblePlacement(first.userId(), ItemKind.SESSION, sessionId).isPresent());
    assertFalse(
        chatSpaceAccess.visiblePlacement(second.userId(), ItemKind.SESSION, sessionId).isPresent());
    spaces.putMember(first.userId(), space.id(), second.userId(), Role.MEMBER);
    assertTrue(
        chatSpaceAccess.visiblePlacement(second.userId(), ItemKind.SESSION, sessionId).isPresent());
    assertFalse(chatSpaceAccess.canUseEnv(second.userId(), environmentId, space.id()));
  }

  private void createEnvironment(UUID id, UUID owner) {
    jdbc.update(
        "insert into environment(id, owner_user_id, name, daemon_config) values (?, ?, 'test', '{}'::jsonb)",
        id,
        owner);
  }

  private StudioPrincipal authenticate(String username) {
    accounts.create(username, PASSWORD, StudioRole.USER);
    String token = accounts.login(username, PASSWORD).token();
    return accounts.authenticate(token).orElseThrow();
  }

  private static IdeViewSnapshotStore.View view(UUID viewId, UUID spaceId) {
    return new IdeViewSnapshotStore.View(
        viewId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        1L,
        "/home/user",
        viewId.equals(VIEW_A) ? "/workspaces/first" : "/workspaces/second",
        IdeViewState.OPEN,
        false,
        false,
        spaceId);
  }

  private static String bootstrap(
      IdeBrowserSessionHandler handler,
      IdeBootstrapTicketService tickets,
      StudioPrincipal principal,
      String studioSessionProof,
      UUID viewId,
      String workspacePath,
      UUID spaceId)
      throws IOException {
    String ticket =
        tickets.issue(
            DAEMON,
            viewId.toString(),
            1L,
            workspacePath,
            principal.userId(),
            spaceId,
            studioSessionProof,
            "https://studio.example.test",
            "https://ide.example.test");
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn("GET");
    when(request.getParameter("token")).thenReturn(ticket);
    when(request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE)).thenReturn(principal);
    when(request.getScheme()).thenReturn("https");
    when(request.getServerName()).thenReturn("ide.example.test");
    when(request.getServerPort()).thenReturn(443);
    when(request.isSecure()).thenReturn(true);
    HttpServletResponse response = mock(HttpServletResponse.class);

    handler.handleBootstrap(ENV, viewId, request, response);

    ArgumentCaptor<String> setCookie = ArgumentCaptor.forClass(String.class);
    verify(response).addHeader(eq("Set-Cookie"), setCookie.capture());
    verify(response).setStatus(HttpServletResponse.SC_SEE_OTHER);
    String cookie = setCookie.getValue().split(";", 2)[0];
    return cookie.substring((IdeGatewayConstants.SESSION_COOKIE_NAME + "=").length());
  }

  private static void assertSession(
      IdeBrowserSessionHandler handler,
      StudioPrincipal principal,
      UUID viewId,
      String cookieValue,
      int expectedStatus)
      throws IOException {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn("GET");
    when(request.getScheme()).thenReturn("https");
    when(request.getServerName()).thenReturn("ide.example.test");
    when(request.getServerPort()).thenReturn(443);
    when(request.getHeaders("Origin"))
        .thenReturn(Collections.enumeration(List.of("https://studio.example.test")));
    when(request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE)).thenReturn(principal);
    when(request.getCookies())
        .thenReturn(
            new Cookie[] {new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, cookieValue)});
    MockHttpServletResponse response = new MockHttpServletResponse();

    handler.handleSession(ENV, viewId, request, response);

    assertEquals(expectedStatus, response.getStatus());
    if (expectedStatus == HttpServletResponse.SC_OK) {
      assertEquals("application/json", response.getContentType());
      String body = response.getContentAsString();
      assertTrue(body.contains("\"serverTime\":"));
      assertTrue(body.contains("\"expiresAt\":"));
    }
  }
}
