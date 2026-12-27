package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

/** Verifies that IDE paths stay off the Studio origin and ordinary logout remains usable. */
class IdeLogoutJettyPostgresIntegrationTest extends WebPostgresTestSupport {

  private static final EnvironmentId ENVIRONMENT_ID =
      EnvironmentId.parse("11111111-1111-4111-8111-111111111111");
  private static final UUID VIEW_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");

  @LocalServerPort private int port;
  @Autowired private StudioAccountService accounts;

  @Test
  void studioIdePathReturnsNotFoundAndOrdinaryUserCanLogout() throws Exception {
    String username = "ide-logout-" + UUID.randomUUID().toString().substring(0, 8);
    String password = UUID.randomUUID().toString();
    accounts.create(username, password, StudioRole.USER);

    try (HttpClient client = HttpClient.newHttpClient()) {
      URI base = URI.create("http://127.0.0.1:" + port);
      String origin = base.toString();
      HttpResponse<Void> login =
          client.send(
              HttpRequest.newBuilder(base.resolve("/api/auth/login"))
                  .header("X-Studio-Client", "automation")
                  .timeout(Duration.ofSeconds(10))
                  .header("Origin", origin)
                  .header("Content-Type", "application/json")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(200, login.statusCode());
      String sessionCookieName = cookieName(base);
      String studioCookie = sessionCookieName + "=" + cookieValue(login, sessionCookieName);

      HttpResponse<Void> ideEntry =
          client.send(
              HttpRequest.newBuilder(base.resolve("/ide/" + ENVIRONMENT_ID + "/" + VIEW_ID + "/"))
                  .timeout(Duration.ofSeconds(10))
                  .header("Cookie", studioCookie)
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(404, ideEntry.statusCode());

      HttpResponse<Void> logout =
          client.send(
              HttpRequest.newBuilder(base.resolve("/api/auth/logout"))
                  .timeout(Duration.ofSeconds(10))
                  .header("Origin", origin)
                  .header("Cookie", studioCookie)
                  .POST(HttpRequest.BodyPublishers.noBody())
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(204, logout.statusCode());
      assertTrue(accounts.authenticate(cookieValue(login, sessionCookieName)).isEmpty());
    }
  }

  private static String cookieName(URI target) {
    return "https".equals(target.getScheme())
        ? StudioBrowserSession.SECURE_COOKIE
        : StudioBrowserSession.COOKIE;
  }

  private static String cookieValue(HttpResponse<?> response, String name) {
    return response.headers().allValues("set-cookie").stream()
        .filter(value -> value.startsWith(name + "="))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing expected response cookie"))
        .substring(name.length() + 1)
        .split(";", 2)[0];
  }
}
