package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.view.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeBrowserSessionBinding;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Probes and renewals share the owner clock; proof queries cannot revive invalid credentials. */
class IdeBrowserSessionRenewalTest {
  private static final EnvironmentId ENV = EnvironmentId.of(9007199254740993L);
  private static final UUID VIEW = UUID.randomUUID();
  private static final UUID EVENT_NODE = UUID.randomUUID();
  private static final UUID CONNECTION = UUID.randomUUID();
  private static final UUID BROWSER_SESSION = UUID.randomUUID();
  private static final Long USER = 9007199254740993L;
  private static final UUID LOGIN_SESSION = UUID.randomUUID();
  private static final String PUBLIC_KEY = "A".repeat(43);
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "daemon-1");
  private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
  private static final Duration TTL = Duration.ofHours(1);
  private static final Instant BEFORE_EXPIRY = START.plusSeconds(120);
  private static final String VIEW_BASE = "/ide/" + ENV + "/" + VIEW + "/";
  private static final String SESSION_PATH = VIEW_BASE + "__ide/session";
  private static final String STUDIO_ORIGIN = "https://studio.example.com";
  private static final String IDE_ORIGIN = "https://ide.example.com";
  private static final StudioSessionDigest DIGEST = new StudioSessionDigest("a".repeat(64));
  private static final IdeBrowserUseAccess.Proof EXACT =
      new IdeBrowserUseAccess.Proof(ENV, VIEW, BROWSER_SESSION, USER, 1L);

  private static IdeBrowserSessionBinding binding(long epoch) {
    return new IdeBrowserSessionBinding(
        IDENTITY,
        VIEW.toString(),
        epoch,
        "/workspace",
        USER,
        null,
        DIGEST,
        STUDIO_ORIGIN,
        IDE_ORIGIN);
  }

  private final Clock clock = mock(Clock.class);
  private final StudioAccountService accounts = mock(StudioAccountService.class);
  private final IdeBrowserSessionRegistry sessions =
      new IdeBrowserSessionRegistry(new SecureRandom(), clock, TTL, accounts);
  private final IdeCommandTransport transport = mock(IdeCommandTransport.class);
  private final IdeViewSnapshotStore snapshots =
      new IdeViewSnapshotStore(env -> Optional.of(IDENTITY));
  private final IdeBrowserUseAccess browserUse = mock(IdeBrowserUseAccess.class);
  private final SpaceAccess chatSpaceAccess = mock(SpaceAccess.class);
  private final UUID claim = UUID.randomUUID();
  private final IdeBootstrapTicketService tickets = mock(IdeBootstrapTicketService.class);
  private final IdeBrowserSessionHandler handler =
      new IdeBrowserSessionHandler(
          tickets, sessions, snapshots, transport, browserUse, chatSpaceAccess);
  private String token;

  @BeforeEach
  void openSession() {
    when(clock.instant()).thenReturn(START);
    when(accounts.authenticateByDigest(DIGEST))
        .thenReturn(Optional.of(new StudioPrincipal(USER, StudioRole.USER)));
    when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(IDENTITY));
    when(chatSpaceAccess.canUseEnv(USER, ENV.value(), null)).thenReturn(true);
    snapshots.accept(IDENTITY, 1L, List.of(view("current")));
    token = sessions.open(binding(1L));
    when(clock.instant()).thenReturn(BEFORE_EXPIRY);
  }

  private IdeViewSnapshotStore.View view(String change) {
    return new IdeViewSnapshotStore.View(
        VIEW,
        BROWSER_SESSION,
        EVENT_NODE,
        CONNECTION,
        claim,
        change.equals("epoch") ? 2L : 1L,
        null,
        change.equals("workspace") ? "/other" : "/workspace",
        IdeViewState.OPEN,
        false,
        change.equals("released"),
        change.equals("space") ? 42L : null);
  }

  @ParameterizedTest
  @ValueSource(strings = {"current", "released", "epoch", "workspace", "space"})
  void bootstrapRequiresMatchingView(String change) throws IOException {
    snapshots.accept(IDENTITY, 2L, List.of(view(change)));
    when(tickets.consume("ticket")).thenReturn(Optional.of(binding(1L)));
    var request = request("GET");
    request.setParameter("token", "ticket");
    var response = new MockHttpServletResponse();
    handler.handleBootstrap(ENV, VIEW, request, response);
    if (change.equals("current")) {
      assertEquals(303, response.getStatus());
    } else {
      assertRejected(response, 410);
    }
  }

  @Test
  void probeDoesNotQueryProofSetCookieOrMoveExpiry() throws IOException {
    var response = handle(request("GET"));
    assertTiming(response, BEFORE_EXPIRY, START.plus(TTL));
    assertNull(response.getHeader("Set-Cookie"));
    when(clock.instant()).thenReturn(START.plus(TTL));
    assertRejected(handle(request("GET")), 401);
    verifyNoInteractions(browserUse);
  }

  @Test
  void renewalKeepsSameTokenUsableBeyondOldExpiry() throws IOException {
    when(browserUse.activeBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION, USER))
        .thenReturn(proofs(EXACT));
    var request = request("POST");
    request.setSecure(true);
    request.setContextPath("/studio");

    var response = handle(request);
    assertTiming(response, BEFORE_EXPIRY, BEFORE_EXPIRY.plus(TTL));
    Cookie cookie = response.getCookie(IdeGatewayConstants.SESSION_COOKIE_NAME);
    assertNotNull(cookie);
    assertEquals(token, cookie.getValue());
    assertEquals("/studio" + VIEW_BASE, cookie.getPath());
    assertEquals(TTL.toSeconds(), cookie.getMaxAge());
    assertTrue(cookie.isHttpOnly());
    assertTrue(cookie.getSecure());
    assertTrue(response.getHeader("Set-Cookie").contains("; SameSite=Strict"));
    assertNull(response.getHeader("Location"));
    when(clock.instant()).thenReturn(START.plus(TTL));
    assertTiming(handle(request("GET")), START.plus(TTL), BEFORE_EXPIRY.plus(TTL));
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "view", "epoch", "unavailable"})
  void renewalWithoutExactActiveProofLeavesExpiryUnchanged(String failure) throws IOException {
    when(browserUse.activeBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION, USER))
        .thenAnswer(
            call ->
                switch (failure) {
                  case "missing" -> Optional.empty();
                  case "view" -> proofs(
                      new IdeBrowserUseAccess.Proof(
                          ENV, UUID.randomUUID(), BROWSER_SESSION, USER, 1L));
                  case "epoch" -> proofs(
                      new IdeBrowserUseAccess.Proof(ENV, VIEW, BROWSER_SESSION, USER, 2L));
                  case "unavailable" -> throw DomainException.unavailable(
                      "IDE_UNAVAILABLE", "test");
                  default -> throw new AssertionError(failure);
                });

    assertRejected(handle(request("POST")), failure.equals("unavailable") ? 503 : 409);
    assertTiming(handle(request("GET")), BEFORE_EXPIRY, START.plus(TTL));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "expired",
        "cleared",
        "replaced",
        "offline",
        "binding",
        "released",
        "epoch",
        "workspace",
        "space"
      })
  void renewalRechecksStateAfterProofQuery(String change) throws IOException {
    when(browserUse.activeBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION, USER))
        .thenAnswer(
            call -> {
              switch (change) {
                case "expired" -> when(clock.instant()).thenReturn(START.plus(TTL));
                case "cleared" -> sessions.open(binding(2L));
                case "replaced" -> when(transport.connectionIdentity(ENV))
                    .thenReturn(Optional.of(new DaemonConnectionIdentity(ENV, "daemon-2")));
                case "offline" -> when(transport.connectionIdentity(ENV))
                    .thenReturn(Optional.empty());
                case "released", "epoch", "workspace", "space" -> snapshots.accept(
                    IDENTITY, 2L, List.of(view(change)));
                case "binding" -> snapshots.accept(IDENTITY, 2L, List.of());
                default -> throw new AssertionError(change);
              }
              return proofs(EXACT);
            });
    int status =
        switch (change) {
          case "expired", "cleared" -> 401;
          case "offline" -> 503;
          default -> 409;
        };

    assertRejected(handle(request("POST")), status);
    verify(browserUse).activeBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION, USER);
    when(clock.instant()).thenReturn(START.plus(TTL));
    assertEquals(Optional.empty(), sessions.lookup(token, ENV, VIEW.toString()));
  }

  @Test
  void renewalRechecksStoredAccountSessionAndExpiryBeforeProof() throws IOException {
    when(accounts.authenticateByDigest(DIGEST)).thenReturn(Optional.empty());
    assertRejected(handle(request("POST")), 401);
    verifyNoInteractions(browserUse);

    when(accounts.authenticateByDigest(DIGEST))
        .thenReturn(Optional.of(new StudioPrincipal(USER, StudioRole.USER)));
    when(clock.instant()).thenReturn(START.plus(TTL));
    assertRejected(handle(request("POST")), 401);
    verifyNoInteractions(browserUse);
  }

  @Test
  void publicEndpointRequiresStudioOriginButDoesNotRequireStudioPrincipal() throws IOException {
    var routes = mock(EnvironmentOwnerRoutes.class);
    when(routes.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    var gateway =
        new IdeGatewayDataPlane(
            routes,
            mock(EnvironmentIdeStreams.class),
            mock(IdeDataViewAuthorizer.class),
            handler,
            mock(IdeRemoteDataPlaneForwarder.class),
            new IdeGatewayOrigins(IDE_ORIGIN),
            mock(IdeStreamAuthorization.class));
    var unsupported = new MockHttpServletResponse();
    gateway.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, request("PUT"), unsupported);
    assertRejected(unsupported, 405);
    assertEquals("GET, POST", unsupported.getHeader("Allow"));

    var post = request("POST");
    post.removeHeader("Origin");
    var missingOrigin = new MockHttpServletResponse();
    gateway.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, post, missingOrigin);
    assertRejected(missingOrigin, 403);
    post.addHeader("Origin", STUDIO_ORIGIN);
    post.addHeader("Origin", STUDIO_ORIGIN);
    var duplicateOrigin = new MockHttpServletResponse();
    gateway.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, post, duplicateOrigin);
    assertRejected(duplicateOrigin, 403);

    var wrongOrigin = request("GET");
    wrongOrigin.removeHeader("Origin");
    wrongOrigin.addHeader("Origin", IDE_ORIGIN);
    var wrongOriginResponse = new MockHttpServletResponse();
    gateway.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, wrongOrigin, wrongOriginResponse);
    assertRejected(wrongOriginResponse, 403);

    var websocket = request("GET");
    websocket.addHeader("Upgrade", "websocket");
    websocket.addHeader("Connection", "Upgrade");
    var rejectedUpgrade = new MockHttpServletResponse();
    gateway.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, websocket, rejectedUpgrade);
    assertEquals(403, rejectedUpgrade.getStatus());
    assertNull(rejectedUpgrade.getHeader("Set-Cookie"));

    when(browserUse.activeBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION, USER))
        .thenReturn(proofs(EXACT));
    var loggedOut = request("POST");
    loggedOut.removeHeader("Origin");
    loggedOut.addHeader("Origin", STUDIO_ORIGIN);
    loggedOut.removeAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE);
    var renewed = new MockHttpServletResponse();
    gateway.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, loggedOut, renewed);
    assertEquals(200, renewed.getStatus());
    verify(browserUse).activeBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION, USER);
  }

  private MockHttpServletRequest request(String method) {
    var request = new MockHttpServletRequest(method, SESSION_PATH);
    request.setScheme("https");
    request.setServerName("ide.example.com");
    request.setServerPort(443);
    request.addHeader("Origin", STUDIO_ORIGIN);
    request.setAttribute(
        StudioBrowserSession.PRINCIPAL_ATTRIBUTE, new StudioPrincipal(USER, StudioRole.USER));
    request.setCookies(new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, token));
    return request;
  }

  private MockHttpServletResponse handle(MockHttpServletRequest request) throws IOException {
    var response = new MockHttpServletResponse();
    handler.handleSession(ENV, VIEW, request, response);
    return response;
  }

  private static Optional<IdeBrowserUseAccess.Proofs> proofs(IdeBrowserUseAccess.Proof proof) {
    return Optional.of(
        new IdeBrowserUseAccess.Proofs(USER, PUBLIC_KEY, LOGIN_SESSION, List.of(proof)));
  }

  private static void assertTiming(MockHttpServletResponse response, Instant now, Instant expiresAt)
      throws IOException {
    assertEquals(200, response.getStatus());
    assertEquals("no-store", response.getHeader("Cache-Control"));
    assertEquals("application/json", response.getContentType());
    var json = new ObjectMapper().readTree(response.getContentAsString());
    assertEquals(2, json.size());
    assertEquals(now.toEpochMilli(), json.get("serverTime").longValue());
    assertEquals(expiresAt.toEpochMilli(), json.get("expiresAt").longValue());
  }

  private static void assertRejected(MockHttpServletResponse response, int status) {
    assertEquals(status, response.getStatus());
    assertEquals("no-store", response.getHeader("Cache-Control"));
    assertNull(response.getHeader("Set-Cookie"));
  }
}
