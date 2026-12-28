package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

/** PostgreSQL-backed HTTP coverage for owner-managed relay-only settings. */
class EnvironmentRelayOnlyHttpPostgresIntegrationTest extends WebPostgresTestSupport {

  private static final String PASSWORD = "relay-only-test-password";

  @LocalServerPort private int port;
  @Autowired private StudioAccountService accounts;
  @Autowired private ObjectMapper json;

  @Test
  void ownerCanToggleRelayOnlyAndNonOwnerCannotReadOrChangeIt() throws Exception {
    String ownerToken =
        accounts
            .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
            .token();
    String nonOwnerName = "relay-only-user-" + UUID.randomUUID().toString().substring(0, 8);
    accounts.create(nonOwnerName, PASSWORD, StudioRole.USER);
    String nonOwnerToken = accounts.login(nonOwnerName, PASSWORD).token();

    JsonNode created =
        json.readTree(
            send(
                    "POST",
                    "/api/platform/environments",
                    ownerToken,
                    Map.of("name", "relay-only-test", "daemonConfig", Map.of()))
                .body());
    assertFalse(created.path("relayOnly").asBoolean());
    String path = "/api/platform/environments/" + created.path("id").asText();

    JsonNode enabled = json.readTree(send("PUT", path, ownerToken, update("0", true)).body());
    assertTrue(enabled.path("relayOnly").asBoolean());
    assertTrue(
        json.readTree(send("GET", path, ownerToken, null).body()).path("relayOnly").asBoolean());

    JsonNode disabled = json.readTree(send("PUT", path, ownerToken, update("1", false)).body());
    assertFalse(disabled.path("relayOnly").asBoolean());
    assertFalse(
        json.readTree(send("GET", path, ownerToken, null).body()).path("relayOnly").asBoolean());

    assertEquals(404, send("GET", path, nonOwnerToken, null).statusCode());
    assertEquals(404, send("PUT", path, nonOwnerToken, update("2", true)).statusCode());
    assertFalse(
        json.readTree(send("GET", path, ownerToken, null).body()).path("relayOnly").asBoolean());
  }

  private Map<String, Object> update(String expectedVersion, boolean relayOnly) {
    return Map.of(
        "expectedVersion", expectedVersion,
        "relayOnly", relayOnly,
        "daemonConfig", Map.of());
  }

  private HttpResponse<String> send(String method, String path, String token, Object body)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Cookie", "studio_session=" + token)
            .header("Origin", "http://localhost:" + port);
    if (body == null) {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      request
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
