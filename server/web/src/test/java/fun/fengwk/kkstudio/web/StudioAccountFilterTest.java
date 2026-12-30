package fun.fengwk.kkstudio.web;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerExceptionResolver;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

import java.util.Optional;
import java.util.UUID;

class StudioAccountFilterTest {
  private final StudioAccountService accounts = mock(StudioAccountService.class);
  private final HandlerExceptionResolver problems = mock(HandlerExceptionResolver.class);
  private final StudioAccountFilter filter = new StudioAccountFilter(accounts, problems);

  @ParameterizedTest
  @CsvSource({
    "/api/platform/config-sync,200",
    "/api/platform/config-sync/export,200",
    "/api/platform/config-sync/import,400",
    "/api/platform/config-sync/import,409",
    "/api/platform/config-sync/import,500",
    "/api/platform/config-sync/check-import,200",
    "/api/platform/config-sync/check-import,400",
    "/api/platform/settings,200"
  })
  void apiPolicyIsPresentBeforeDownstreamProcessing(String path, int status) throws Exception {
    var admin = authorizeAdmin();
    var request = new MockHttpServletRequest("POST", "/studio" + path);
    request.addHeader("X-Studio-Account", admin.userId().toString());
    request.setContextPath("/studio");
    request.addHeader("Origin", "http://localhost");
    var response = new MockHttpServletResponse();
    filter.doFilter(
        request,
        response,
        (req, res) -> {
          assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
          response.setStatus(status);
        });
    assertEquals(status, response.getStatus());
    assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
  }

  @Test
  void setsNoStoreOnDeniedAndFailedApiRequests() throws Exception {
    for (var request :
        new MockHttpServletRequest[] {
          new MockHttpServletRequest("POST", "/api/auth/login"),
          new MockHttpServletRequest("GET", "/api/platform/config-sync")
        }) {
      var response = new MockHttpServletResponse();
      filter.doFilter(request, response, (req, res) -> fail("Expected rejection"));
      assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
    }
    authorizeAdmin();
    var request = new MockHttpServletRequest("GET", "/api/platform/config-sync;parameter=1");
    var response = new MockHttpServletResponse();
    assertThrows(
        ServletException.class,
        () ->
            filter.doFilter(
                request,
                response,
                (req, res) -> {
                  throw new ServletException("Request failed");
                }));
    assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
  }

  @Test
  void passesIdeRoutesWithoutStudioAuthentication() throws Exception {
    String sessionPath =
        "/ide/9007199254740993/" + "22222222-2222-2222-2222-222222222222/__ide/session";
    var request = new MockHttpServletRequest("GET", sessionPath);
    request.setCookies(
        new Cookie(StudioBrowserSession.COOKIE, "studio-cookie-must-not-authenticate"));
    var response = new MockHttpServletResponse();

    filter.doFilter(
        request,
        response,
        (req, res) -> {
          assertNull(req.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE));
          assertNull(response.getHeader(HttpHeaders.CACHE_CONTROL));
          response.setStatus(200);
        });

    assertEquals(200, response.getStatus());
    verifyNoInteractions(accounts, problems);
  }

  @Test
  void websocketCachePolicyRemainsOwnedByItsHandler() throws Exception {
    authorizeAdmin();
    var request = new MockHttpServletRequest("GET", ClientWebSocketHandler.PATH);
    request.addHeader("Origin", "http://localhost");
    var response = new MockHttpServletResponse();
    filter.doFilter(
        request,
        response,
        (req, res) -> {
          assertNull(response.getHeader(HttpHeaders.CACHE_CONTROL));
          response.setHeader(HttpHeaders.CACHE_CONTROL, "private, max-age=60");
        });
    assertEquals("private, max-age=60", response.getHeader(HttpHeaders.CACHE_CONTROL));
  }

  @ParameterizedTest
  @CsvSource({"GET", "HEAD"})
  void allowsAuthenticatedUserToReadOnlyImageInputSettings(String method) throws Exception {
    when(accounts.authenticate(null))
        .thenReturn(Optional.of(new StudioPrincipal(nextId(), StudioRole.USER)));
    var request = new MockHttpServletRequest(method, "/api/platform/settings/image-input");
    var response = new MockHttpServletResponse();

    filter.doFilter(request, response, (req, res) -> response.setStatus(200));

    assertEquals(200, response.getStatus());
  }

  @Test
  void fullSystemSettingsRemainAdminOnly() throws Exception {
    when(accounts.authenticate(null))
        .thenReturn(Optional.of(new StudioPrincipal(nextId(), StudioRole.USER)));
    var request = new MockHttpServletRequest("GET", "/api/platform/settings");
    var response = new MockHttpServletResponse();

    filter.doFilter(request, response, (req, res) -> fail("Expected rejection"));

    verify(problems)
        .resolveException(
            eq(request),
            eq(response),
            isNull(),
            argThat(
                error ->
                    error instanceof DomainException domain
                        && "ADMIN_REQUIRED".equals(domain.reason())));
  }

  @Test
  void adminPlatformApiRejectsAuthenticatedNonAdmin() throws Exception {
    var request = new MockHttpServletRequest("GET", "/api/platform/settings");
    var response = new MockHttpServletResponse();
    when(accounts.authenticate(null))
        .thenReturn(Optional.of(new StudioPrincipal(nextId(), StudioRole.USER)));

    filter.doFilter(request, response, (req, res) -> fail("Expected rejection"));

    verify(problems)
        .resolveException(
            eq(request),
            eq(response),
            isNull(),
            argThat(
                error ->
                    error instanceof DomainException domain
                        && "ADMIN_REQUIRED".equals(domain.reason())));
  }

  @Test
  void signedInUserCanManageOwnPluginsWithoutAdminRole() throws Exception {
    StudioPrincipal owner = new StudioPrincipal(nextId(), StudioRole.USER);
    when(accounts.authenticate(null)).thenReturn(Optional.of(owner));
    String[][] routes = {
      {"/api/me/plugins", "GET"},
      {"/api/me/plugins/my-plugin/configuration", "PUT"},
      {"/api/me/plugins/my-plugin/auth", "DELETE"}
    };
    for (String[] route : routes) {
      String path = route[0];
      String method = route[1];
      MockHttpServletRequest request = new MockHttpServletRequest(method, path);
      if (!"GET".equals(method)) {
        request.addHeader("Origin", "http://localhost");
      }
      request.addHeader("X-Studio-Account", owner.userId().toString());
      MockHttpServletResponse response = new MockHttpServletResponse();
      filter.doFilter(
          request,
          response,
          (req, res) -> {
            assertEquals(owner, request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE));
            response.setStatus(200);
          });
      assertEquals(200, response.getStatus());
      assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
    }
  }

  @Test
  void signedInUserCanManageOwnEnvironmentResourcesWithoutAdminRole() throws Exception {
    StudioPrincipal owner = new StudioPrincipal(nextId(), StudioRole.USER);
    when(accounts.authenticate(null)).thenReturn(Optional.of(owner));
    for (String path :
        new String[] {
          "/api/platform/environments", "/api/platform/environments/9007199254740993",
          "/api/platform/skill-packages", "/api/platform/skill-packages/9007199254740993",
          "/api/platform/mcp-servers", "/api/platform/mcp-servers/9007199254740993"
        }) {
      MockHttpServletRequest request =
          new MockHttpServletRequest(path.endsWith("/9007199254740993") ? "DELETE" : "GET", path);
      request.addHeader("Origin", "http://localhost");
      request.addHeader("X-Studio-Account", owner.userId().toString());
      MockHttpServletResponse response = new MockHttpServletResponse();
      filter.doFilter(
          request,
          response,
          (req, res) -> {
            assertEquals(owner, request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE));
            response.setStatus(200);
          });
      assertEquals(200, response.getStatus());
    }
  }

  @Test
  void daemonBindSkipsBrowserCookieAuthenticationAndStillDisablesCaching() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/daemon/bind");
    request.setCookies(new Cookie(StudioBrowserSession.COOKIE, "must-not-authenticate"));
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(
        request,
        response,
        (req, res) -> {
          assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
          response.setStatus(200);
        });

    assertEquals(200, response.getStatus());
    verifyNoInteractions(accounts);
  }

  @Test
  void shellScriptsDoNotRequireBrowserAuthentication() throws Exception {
    MockHttpServletRequest request =
        new MockHttpServletRequest(
            "GET", "/api/platform/environments/9007199254740993/install-script");
    MockHttpServletResponse response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> response.setStatus(204));
    assertEquals(204, response.getStatus());
    verifyNoInteractions(accounts);
  }

  @ParameterizedTest
  @CsvSource({"PUT,missing", "PUT,wrong", "PUT,duplicate", "GET,wrong"})
  void staleTabCannotAccessCurrentAccount(String method, String scenario) throws Exception {
    var current = new StudioPrincipal(nextId(), StudioRole.USER);
    when(accounts.authenticate("current")).thenReturn(Optional.of(current));
    var request = new MockHttpServletRequest(method, "/api/me/plugins/my-plugin/configuration");
    request.setCookies(new Cookie(StudioBrowserSession.COOKIE, "current"));
    request.addHeader("Origin", "http://localhost");
    if (scenario.equals("duplicate")) {
      request.addHeader("X-Studio-Account", current.userId().toString());
    }
    if (!scenario.equals("missing")) {
      request.addHeader("X-Studio-Account", UUID.randomUUID().toString());
    }
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> fail("Unexpected controller invocation"));
    verify(problems)
        .resolveException(
            eq(request),
            eq(response),
            isNull(),
            argThat(
                error ->
                    error instanceof DomainException domain
                        && "NOT_AUTHENTICATED".equals(domain.reason())));
  }

  private StudioPrincipal authorizeAdmin() {
    var admin = new StudioPrincipal(nextId(), StudioRole.ADMIN);
    when(accounts.authenticate(null)).thenReturn(Optional.of(admin));
    return admin;
  }
}
