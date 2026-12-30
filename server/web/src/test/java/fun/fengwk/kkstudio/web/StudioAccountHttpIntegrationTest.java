package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockCookie;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelAbilitiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelLimitDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Account HTTP contract exercised against the shared Testcontainers PostgreSQL database. */
class StudioAccountHttpIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final String ADMIN = WebAccountTestFixture.ADMIN_USERNAME;
  private static final String PASSWORD = WebAccountTestFixture.ADMIN_PASSWORD;

  @LocalServerPort private int port;
  @Autowired private WebApplicationContext webContext;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private JdbcClient jdbc;
  @Autowired private ObjectMapper mapper;
  private MockMvc mvc;

  @BeforeEach
  void setUpMvc() {
    mvc = MockMvcBuilders.webAppContextSetup(webContext).addFilters(accountFilter).build();
  }

  @Test
  void incompleteOrBlankLoginIsAlwaysUnauthorized() throws Exception {
    for (String body :
        new String[] {
          "",
          "null",
          "{}",
          "{\"username\":null,\"password\":\"password-123\"}",
          "{\"username\":\" \",\"password\":\"password-123\"}",
          "{\"username\":\"" + ADMIN + "\",\"password\":null}",
          "{\"username\":\"" + ADMIN + "\",\"password\":\" \"}"
        }) {
      mvc.perform(
              post("/api/auth/login")
                  .header("X-Studio-Client", "automation")
                  .with(origin())
                  .contentType("application/json")
                  .content(body))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.reason").value("INVALID_CREDENTIALS"));
    }
  }

  @Test
  void browserSessionRejectsMissingOrMismatchedAccountHeaderOnWrites() throws Exception {
    var result =
        mvc.perform(
                post("/api/auth/login")
                    .with(origin())
                    .contentType("application/json")
                    .content("{\"username\":\"" + ADMIN + "\",\"password\":\"" + PASSWORD + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    var cookie = result.getResponse().getCookie("studio_session");
    String accountId =
        mapper.readTree(result.getResponse().getContentAsString()).get("id").asText();
    String body = "{\"currentPassword\":\"wrong-password\",\"newPassword\":\"new-password-123\"}";

    mvc.perform(
            put("/api/auth/password")
                .with(origin())
                .cookie(cookie)
                .contentType("application/json")
                .content(body))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.reason").value("NOT_AUTHENTICATED"));
    mvc.perform(
            put("/api/auth/password")
                .with(origin())
                .cookie(cookie)
                .header("X-Studio-Account", "00000000-0000-0000-0000-000000000000")
                .contentType("application/json")
                .content(body))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.reason").value("NOT_AUTHENTICATED"));
    mvc.perform(
            put("/api/auth/password")
                .with(origin())
                .cookie(cookie)
                .header("X-Studio-Account", accountId)
                .contentType("application/json")
                .content(body))
        .andExpect(status().isBadRequest());
  }

  @Test
  void invalidUserBodiesHaveStableValidationReason() throws Exception {
    var admin = login(ADMIN, PASSWORD).getResponse().getCookie("studio_session");
    for (String body :
        new String[] {
          "",
          "null",
          "{}",
          "{\"username\":\"valid-user\",\"password\":\"password-123\"}",
          "{\"username\":\"Invalid\",\"password\":\"password-123\",\"role\":\"USER\"}",
          "{\"username\":\"valid-user\",\"password\":\"short\",\"role\":\"USER\"}",
          "{\"username\":\"valid-user\",\"password\":\"password-123\",\"role\":\"OWNER\"}"
        }) {
      mvc.perform(
              post("/api/users")
                  .with(origin())
                  .cookie(admin)
                  .contentType("application/json")
                  .content(body))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.reason").value("INVALID_ARGUMENT"));
    }
    var id =
        mapper
            .readTree(createUser(admin, "patch-user", "USER").getResponse().getContentAsString())
            .get("id")
            .asText();
    for (String body :
        new String[] {
          "",
          "null",
          "{}",
          "{\"username\":\"\"}",
          "{\"password\":\"short\"}",
          "{\"role\":\"OWNER\"}",
          "{\"enabled\":\"false\"}",
          "{\"username\":null,\"enabled\":true}"
        }) {
      mvc.perform(
              patch("/api/users/{id}", id)
                  .with(origin())
                  .cookie(admin)
                  .contentType("application/json")
                  .content(body))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.reason").value("INVALID_ARGUMENT"));
    }
  }

  @Test
  void loginFailureDisabledExpiredPasswordAndLogoutLifecycle() throws Exception {
    mvc.perform(get("/api/auth/me"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.reason").value("NOT_AUTHENTICATED"));
    mvc.perform(
            post("/api/auth/login")
                .header("X-Studio-Client", "automation")
                .header("Origin", ORIGIN)
                .contentType("application/json")
                .content("{\"username\":\"" + ADMIN + "\",\"password\":\"wrong\"}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.reason").value("INVALID_CREDENTIALS"));
    MvcResult login = login(ADMIN, PASSWORD);
    String cookie = sessionCookie(login);
    mvc.perform(get("/api/auth/me").cookie(login.getResponse().getCookie("studio_session")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.username").value(ADMIN));
    mvc.perform(
            post("/api/auth/logout")
                .with(origin())
                .cookie(login.getResponse().getCookie("studio_session")))
        .andExpect(status().isNoContent())
        .andExpect(cookie().exists("studio_session"));
    mvc.perform(get("/api/auth/me").cookie(MockCookie.parse("studio_session=" + cookie)))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void duplicateHttpSessionCookiesAreUnauthenticated() throws Exception {
    Cookie valid = login(ADMIN, PASSWORD).getResponse().getCookie("studio_session");

    mvc.perform(get("/api/auth/me").cookie(valid, new Cookie("studio_session", "tossed-session")))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.reason").value("NOT_AUTHENTICATED"));
  }

  @Test
  void httpsUsesHostCookieAndIgnoresHttpCookie() throws Exception {
    MvcResult login =
        mvc.perform(
                post("/api/auth/login")
                    .header("X-Studio-Client", "automation")
                    .secure(true)
                    .with(origin())
                    .contentType("application/json")
                    .content(
                        mapper.writeValueAsString(Map.of("username", ADMIN, "password", PASSWORD))))
            .andExpect(status().isOk())
            .andReturn();
    Cookie secureCookie = login.getResponse().getCookie("__Host-studio_session");
    assertNotNull(secureCookie);
    assertTrue(secureCookie.isHttpOnly());
    assertTrue(secureCookie.getSecure());
    assertEquals("/", secureCookie.getPath());
    assertNull(secureCookie.getDomain());
    assertTrue(login.getResponse().getHeader("Set-Cookie").contains("SameSite=Strict"));

    mvc.perform(
            get("/api/auth/me")
                .secure(true)
                .cookie(new Cookie("studio_session", secureCookie.getValue())))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/api/auth/me").secure(true).cookie(secureCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.username").value(ADMIN));

    mvc.perform(post("/api/auth/logout").secure(true).with(origin()).cookie(secureCookie))
        .andExpect(status().isNoContent())
        .andExpect(cookie().exists("__Host-studio_session"));
  }

  @Test
  void websocketRequiresSessionAndExactLoopbackOriginAndRevokesLoggedOutSession() throws Exception {
    MvcResult login = login(ADMIN, PASSWORD);
    String cookie = sessionCookie(login);
    String endpoint = "ws://127.0.0.1:" + port + ClientWebSocketHandler.PATH;
    try (HttpClient client = HttpClient.newHttpClient()) {

      assertHandshakeRejected(client, endpoint, null, "http://127.0.0.1:" + port, 401);
      assertHandshakeRejected(
          client, endpoint, "studio_session=" + cookie, "http://localhost:" + port, 403);

      try (MuxWebSocketTestClient socket =
          MuxWebSocketTestClient.connect(
              client,
              URI.create(endpoint),
              "studio_session=" + cookie,
              "http://127.0.0.1:" + port)) {
        assertEquals("connected", mapper.readTree(socket.nextText()).path("type").asText());
        mvc.perform(
                post("/api/auth/logout")
                    .with(origin())
                    .cookie(login.getResponse().getCookie("studio_session")))
            .andExpect(status().isNoContent());
        // Login invalidation closes the WebSocket, not just the events stream that detects it.
        socket.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}");
        assertEquals(
            new MuxWebSocketTestClient.SocketClose(4001, "NOT_AUTHENTICATED"),
            socket.awaitSocketClose(10, TimeUnit.SECONDS));
        assertTrue(
            socket.awaitEventsEnd(10, TimeUnit.SECONDS),
            "login invalidation must end the event stream");
      }
    }
  }

  private void assertHandshakeRejected(
      HttpClient client, String endpoint, String cookie, String origin, int status)
      throws Exception {
    var builder = client.newWebSocketBuilder().header("Origin", origin);
    if (cookie != null) {
      builder.header("Cookie", cookie);
    }
    try {
      builder
          .buildAsync(URI.create(endpoint), new WebSocket.Listener() {})
          .get(10, TimeUnit.SECONDS)
          .abort();
      throw new AssertionError("WebSocket handshake should have been rejected");
    } catch (ExecutionException expected) {
      var failure = assertInstanceOf(WebSocketHandshakeException.class, expected.getCause());
      assertEquals(status, failure.getResponse().statusCode());
    }
  }

  @Test
  void expiredSessionsAndPasswordChangeRevokeOtherSessions() throws Exception {
    MvcResult expiredLogin = login(ADMIN, PASSWORD);
    Cookie expiredCookie = expiredLogin.getResponse().getCookie("studio_session");
    jdbc.sql("update user_login_session set expires_at = now() - interval '1 second'").update();
    mvc.perform(get("/api/auth/me").cookie(expiredCookie)).andExpect(status().isUnauthorized());

    MvcResult current = login(ADMIN, PASSWORD);
    MvcResult other = login(ADMIN, PASSWORD);
    Cookie currentCookie = current.getResponse().getCookie("studio_session");
    Cookie otherCookie = other.getResponse().getCookie("studio_session");
    mvc.perform(
            put("/api/auth/password")
                .with(origin())
                .cookie(currentCookie)
                .contentType("application/json")
                .content(
                    "{\"currentPassword\":\""
                        + PASSWORD
                        + "\",\"newPassword\":\"new-password-123\"}"))
        .andExpect(status().isNoContent());
    mvc.perform(get("/api/auth/me").cookie(currentCookie)).andExpect(status().isOk());
    mvc.perform(get("/api/auth/me").cookie(otherCookie)).andExpect(status().isUnauthorized());
  }

  @Test
  void originAuthorizationAndDirectorySummaries() throws Exception {
    MvcResult admin = login(ADMIN, PASSWORD);
    var adminCookie = admin.getResponse().getCookie("studio_session");
    mvc.perform(post("/api/auth/logout").cookie(adminCookie))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.reason").value("INVALID_ORIGIN"));
    MvcResult user = createUser(adminCookie, "http-user", "USER");
    String userCookieValue = sessionCookie(login("http-user", "password-123"));
    var userCookie = MockCookie.parse("studio_session=" + userCookieValue);
    for (String route : new String[] {"settings", "config-sync"}) {
      mvc.perform(get("/api/platform/" + route).cookie(userCookie))
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.reason").value("ADMIN_REQUIRED"));
    }
    // Catalog and environment routes are personal; ADMIN does not gain another owner's data.
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String userProvider = "user-provider-" + suffix;
    String adminProvider = "admin-provider-" + suffix;
    createProvider(userCookie, userProvider);
    createProvider(adminCookie, adminProvider);
    String userModel = "user-model-" + suffix;
    String adminModel = "admin-model-" + suffix;
    String userModelId = createModel(userCookie, userProvider, userModel);
    String adminModelId = createModel(adminCookie, adminProvider, adminModel);
    String userAgent = "user-agent-" + suffix;
    String adminAgent = "admin-agent-" + suffix;
    createAgent(userCookie, userAgent, userModelId);
    createAgent(adminCookie, adminAgent, adminModelId);

    assertTrue(hasNamedAsset(assetList(userCookie, "providers"), userProvider));
    assertFalse(hasNamedAsset(assetList(userCookie, "providers"), adminProvider));
    assertTrue(hasNamedAsset(assetList(adminCookie, "providers"), adminProvider));
    assertFalse(hasNamedAsset(assetList(adminCookie, "providers"), userProvider));
    assertTrue(hasNamedAsset(assetList(userCookie, "models"), userModel));
    assertFalse(hasNamedAsset(assetList(userCookie, "models"), adminModel));
    assertTrue(hasNamedAsset(assetList(adminCookie, "models"), adminModel));
    assertFalse(hasNamedAsset(assetList(adminCookie, "models"), userModel));
    assertTrue(hasNamedAsset(assetList(userCookie, "agents"), userAgent));
    assertFalse(hasNamedAsset(assetList(userCookie, "agents"), adminAgent));
    assertTrue(hasNamedAsset(assetList(adminCookie, "agents"), adminAgent));
    assertFalse(hasNamedAsset(assetList(adminCookie, "agents"), userAgent));

    mvc.perform(get("/api/platform/environments").cookie(userCookie)).andExpect(status().isOk());
    mvc.perform(get("/api/me/plugins").cookie(userCookie))
        .andExpect(status().isOk())
        .andExpect(
            result -> assertEquals("no-store", result.getResponse().getHeader("Cache-Control")));
    mvc.perform(get("/api/users").cookie(userCookie))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.reason").value("ADMIN_REQUIRED"));
    for (String route : new String[] {"providers", "agents", "models"}) {
      mvc.perform(get("/api/platform/" + route).cookie(userCookie)).andExpect(status().isOk());
    }
    JsonNode userNode = mapper.readTree(user.getResponse().getContentAsString());
    String id = userNode.get("id").asText();
    mvc.perform(
            patch("/api/users/{id}", id)
                .with(origin())
                .cookie(adminCookie)
                .contentType("application/json")
                .content("{\"enabled\":false}"))
        .andDo(
            result -> {
              if (result.getResponse().getStatus() != 200) {
                throw new AssertionError(
                    result.getResponse().getContentAsString(), result.getResolvedException());
              }
            })
        .andExpect(status().isOk());
    mvc.perform(get("/api/auth/me").cookie(userCookie)).andExpect(status().isUnauthorized());
    mvc.perform(
            post("/api/auth/login")
                .header("X-Studio-Client", "automation")
                .with(origin())
                .contentType("application/json")
                .content("{\"username\":\"http-user\",\"password\":\"password-123\"}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.reason").value("INVALID_CREDENTIALS"));
  }

  /** MCP owner HTTP responses expose configured state only and retain versioned clear semantics. */
  @Test
  void mcpSecretsAreOwnerScopedAndNeverReturnedByHttp() throws Exception {
    MvcResult admin = login(ADMIN, PASSWORD);
    Cookie adminCookie = admin.getResponse().getCookie("studio_session");
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String username = "mcp-owner-" + suffix;
    createUser(adminCookie, username, "USER");
    Cookie ownerCookie = login(username, "password-123").getResponse().getCookie("studio_session");
    String environmentSecret = "mcp-env-secret-" + suffix;
    String headerSecret = "mcp-header-secret-" + suffix;
    String[] secrets = {environmentSecret, headerSecret};
    String servers = "/api/platform/mcp-servers";
    var localConfig = Map.of("type", "stdio", "command", "mcp-server");
    var remoteConfig = Map.of("type", "http", "url", "https://mcp.example.test/mcp");
    var localPatch =
        Map.of("env", Map.of("API_TOKEN", Map.of("operation", "SET", "value", environmentSecret)));
    var remotePatch =
        Map.of(
            "headers", Map.of("Authorization", Map.of("operation", "SET", "value", headerSecret)));
    JsonNode local =
        mcpResponse(
            post(servers).cookie(ownerCookie),
            201,
            Map.of("name", "local", "config", localConfig, "secretPatch", localPatch),
            secrets);
    JsonNode remote =
        mcpResponse(
            post(servers).cookie(ownerCookie),
            201,
            Map.of("name", "remote", "config", remoteConfig, "secretPatch", remotePatch),
            secrets);
    assertTrue(local.at("/secretConfigured/env.API_TOKEN").asBoolean());
    assertTrue(remote.at("/secretConfigured/headers.Authorization").asBoolean());
    assertEquals(remoteConfig.get("url"), remote.at("/config/url").asText());
    String localId = local.path("id").asText();
    String remoteId = remote.path("id").asText();
    String localPath = servers + "/" + localId;
    String remotePath = servers + "/" + remoteId;
    for (JsonNode server : List.of(local, remote)) {
      String path = servers + "/" + server.path("id").asText();
      assertEquals("0", server.path("version").asText());
      assertEquals(server, mcpResponse(get(path).cookie(ownerCookie), 200, null, secrets));
      mcpResponse(get(path).cookie(adminCookie), 404, null, secrets);
    }
    assertTrue(storedMcpConfig(localId).contains(environmentSecret));
    assertTrue(storedMcpConfig(remoteId).contains(headerSecret));

    String environments = "/api/platform/environments";
    var ids = List.of(remoteId, localId);
    var install =
        Map.of("name", "mcp-env-" + suffix, "daemonConfig", Map.of(), "mcpServerIds", ids);
    mcpResponse(post(environments).cookie(adminCookie), 404, install, secrets);
    JsonNode created = mcpResponse(post(environments).cookie(ownerCookie), 201, install, secrets);
    String path = environments + "/" + created.path("id").asText();
    assertEquals("0", created.path("version").asText());
    assertEquals(mapper.valueToTree(ids), created.path("mcpServerIds"));
    assertFalse(created.path("daemonConfig").has("mcpServers"));
    JsonNode read = mcpResponse(get(path).cookie(ownerCookie), 200, null, secrets);
    assertEquals(created.path("daemonConfig"), read.path("daemonConfig"));
    assertEquals(created.path("mcpServerIds"), read.path("mcpServerIds"));
    mcpResponse(get(path).cookie(adminCookie), 404, null, secrets);
    String stored =
        jdbc.sql("select config::text from environment where id = :id")
            .param("id", created.path("id").asLong())
            .query(String.class)
            .single();
    assertMcpValuesNotReturned(stored, secrets);

    var keep = Map.of("name", "local", "config", localConfig, "expectedVersion", "0");
    JsonNode retained = mcpResponse(put(localPath).cookie(ownerCookie), 200, keep, secrets);
    assertEquals("1", retained.path("version").asText());
    assertTrue(retained.at("/secretConfigured/env.API_TOKEN").asBoolean());
    var clearPatch = Map.of("headers", Map.of("Authorization", Map.of("operation", "CLEAR")));
    var clear =
        Map.of(
            "name",
            "remote",
            "config",
            remoteConfig,
            "expectedVersion",
            "0",
            "secretPatch",
            clearPatch);
    mcpResponse(put(remotePath).cookie(adminCookie), 404, clear, secrets);
    JsonNode cleared = mcpResponse(put(remotePath).cookie(ownerCookie), 200, clear, secrets);
    assertEquals("1", cleared.path("version").asText());
    assertEquals(mapper.createObjectNode(), cleared.path("secretConfigured"));
    var stale =
        Map.of(
            "name",
            "remote",
            "config",
            remoteConfig,
            "expectedVersion",
            "0",
            "secretPatch",
            remotePatch);
    mcpResponse(put(remotePath).cookie(ownerCookie), 409, stale, secrets);
    assertTrue(storedMcpConfig(localId).contains(environmentSecret));
    assertFalse(storedMcpConfig(remoteId).contains(headerSecret));
    assertEquals(cleared, mcpResponse(get(remotePath).cookie(ownerCookie), 200, null, secrets));
    assertEquals(retained, mcpResponse(get(localPath).cookie(ownerCookie), 200, null, secrets));
    JsonNode afterStale = mcpResponse(get(path).cookie(ownerCookie), 200, null, secrets);
    // 两次成功的个人 MCP 更新各刷新一次已安装的环境，越权和过期更新均不得刷新。
    assertEquals("2", afterStale.path("version").asText());
    assertEquals(created.path("mcpServerIds"), afterStale.path("mcpServerIds"));
    assertEquals(created.path("daemonConfig"), afterStale.path("daemonConfig"));
  }

  private String storedMcpConfig(String id) {
    return jdbc.sql("select config::text from mcp_server where id = :id")
        .param("id", Long.valueOf(id))
        .query(String.class)
        .single();
  }

  private JsonNode mcpResponse(
      MockHttpServletRequestBuilder request,
      int expectedStatus,
      Map<String, ?> body,
      String[] secrets)
      throws Exception {
    if (body != null) {
      request
          .with(origin())
          .contentType("application/json")
          .content(mapper.writeValueAsString(body));
    }
    var response = mvc.perform(request).andReturn().getResponse();
    String content = response.getContentAsString();
    assertMcpValuesNotReturned(content, secrets);
    assertEquals(expectedStatus, response.getStatus());
    return mapper.readTree(content);
  }

  /** 真实服务器上，路径与查询参数中的 NUL 在进入控制器前被拒绝，不会到达 PostgreSQL。 */
  @Test
  void nulInPathOrQueryIsRejectedBeforeReachingTheDatabase() throws Exception {
    String session = sessionCookie(login(ADMIN, PASSWORD));
    try (var client = HttpClient.newHttpClient()) {
      for (var expected :
          Map.of(
                  "/api/platform/models/capabilities?providerName=a%00b&modelId=x",
                  "providerName must not contain NUL",
                  "/api/platform/models/capabilities?providerName=a&modelId=x%00",
                  "modelId must not contain NUL")
              .entrySet()) {
        var response = send(client, session, expected.getKey());
        assertEquals(400, response.statusCode(), expected.getKey() + " " + response.body());
        JsonNode problem = mapper.readTree(response.body());
        assertEquals("validation", problem.path("code").asString());
        assertEquals(expected.getValue(), problem.path("detail").asString());
      }
      for (String path :
          List.of(
              "/api/platform/models/a%00b",
              "/api/platform/providers/a%00b/remote-models", "/api/platform/plugins/a%00b")) {
        var response = send(client, session, path);
        assertEquals(400, response.statusCode(), path + " " + response.body());
      }
    }
  }

  private HttpResponse<String> send(HttpClient client, String session, String path)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Cookie", "studio_session=" + session)
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static void assertMcpValuesNotReturned(String response, String... secretValues) {
    for (String secretValue : secretValues) {
      assertFalse(response.contains(secretValue));
    }
  }

  @Test
  void concurrentAdminDemotionsNeverRemoveLastAdministrator() throws Exception {
    MvcResult admin = login(ADMIN, PASSWORD);
    var adminCookie = admin.getResponse().getCookie("studio_session");
    MvcResult second = createUser(adminCookie, "second-admin", "ADMIN");
    String secondId = mapper.readTree(second.getResponse().getContentAsString()).get("id").asText();
    var secondCookie =
        login("second-admin", "password-123").getResponse().getCookie("studio_session");
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Integer> a = pool.submit(() -> concurrentDemote(secondCookie, secondId, ready, start));
      Future<Integer> b =
          pool.submit(
              () ->
                  concurrentDemote(
                      adminCookie,
                      jdbc.sql("select id from user_account where username = :username")
                          .param("username", ADMIN)
                          .query(Long.class)
                          .single()
                          .toString(),
                      ready,
                      start));
      if (!ready.await(10, TimeUnit.SECONDS)) {
        throw new AssertionError("requests did not become ready");
      }
      start.countDown();
      int statusA = a.get(30, TimeUnit.SECONDS);
      int statusB = b.get(30, TimeUnit.SECONDS);
      if (!((statusA == 200 && statusB == 409) || (statusA == 409 && statusB == 200))) {
        throw new AssertionError("unexpected concurrent responses: " + statusA + ", " + statusB);
      }
    }
    long admins =
        jdbc.sql("select count(*) from user_account where role = 'ADMIN' and disabled_at is null")
            .query(Long.class)
            .single();
    if (admins != 1) {
      throw new AssertionError("last administrator was removed");
    }
  }

  private int concurrentDemote(Cookie cookie, String id, CountDownLatch ready, CountDownLatch start)
      throws Exception {
    ready.countDown();
    if (!start.await(10, TimeUnit.SECONDS)) {
      throw new AssertionError("start signal timeout");
    }
    return mvc.perform(
            patch("/api/users/{id}", id)
                .with(origin())
                .cookie(cookie)
                .contentType("application/json")
                .content("{\"role\":\"USER\"}"))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private void createProvider(Cookie cookie, String name) throws Exception {
    ObjectNode body = mapper.createObjectNode();
    body.put("name", name);
    body.put("providerType", "openai");
    body.set(
        "credential", mapper.createObjectNode().put("operation", "SET").put("value", "secret"));
    mvc.perform(
            post("/api/platform/providers")
                .with(origin())
                .cookie(cookie)
                .contentType("application/json")
                .content(mapper.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  private String createModel(Cookie cookie, String providerName, String name) throws Exception {
    SingleModelCreateDTO model = new SingleModelCreateDTO();
    model.setName(name);
    model.setProviderName(providerName);
    model.setModelId("test-model");
    ModelConfigDTO config = new ModelConfigDTO();
    ModelLimitDTO limit = new ModelLimitDTO();
    limit.setContext(32768);
    limit.setOutput(4096);
    config.setLimit(limit);
    ModelAbilitiesDTO abilities = new ModelAbilitiesDTO();
    abilities.setTools(true);
    abilities.setReasoning(false);
    abilities.setInputModalities(List.of(ModelInputModality.TEXT));
    config.setAbilities(abilities);
    ModelPricingDTO pricing = new ModelPricingDTO();
    ModelRateSetDTO base = new ModelRateSetDTO();
    base.setInput(BigDecimal.ZERO);
    base.setOutput(BigDecimal.ZERO);
    base.setCacheRead(BigDecimal.ZERO);
    base.setCacheWrite(BigDecimal.ZERO);
    base.setCacheWriteByTtl(Map.of());
    pricing.setBase(base);
    pricing.setRules(List.of());
    pricing.setChanges(List.of());
    config.setPricing(pricing);
    ModelVariantDTO variant = new ModelVariantDTO();
    variant.setId("default");
    variant.setPromptCacheRetention(PromptCacheRetention.NONE);
    config.setVariants(List.of(variant));
    config.setDefaultVariant("default");
    model.setConfig(config);

    MvcResult result =
        mvc.perform(
                post("/api/platform/models")
                    .with(origin())
                    .cookie(cookie)
                    .contentType("application/json")
                    .content(mapper.writeValueAsString(model)))
            .andExpect(status().isCreated())
            .andReturn();
    return mapper.readTree(result.getResponse().getContentAsString()).path("id").asText();
  }

  private void createAgent(Cookie cookie, String name, String defaultModelId) throws Exception {
    AgentCreateDTO agent = new AgentCreateDTO();
    agent.setName(name);
    agent.setDriver("builtin");
    agent.setDefaultModelId(Long.valueOf(defaultModelId));
    agent.setVariant("default");
    mvc.perform(
            post("/api/platform/agents")
                .with(origin())
                .cookie(cookie)
                .contentType("application/json")
                .content(mapper.writeValueAsString(agent)))
        .andExpect(status().isCreated());
  }

  private JsonNode assetList(Cookie cookie, String route) throws Exception {
    MvcResult result =
        mvc.perform(get("/api/platform/" + route).cookie(cookie))
            .andExpect(status().isOk())
            .andReturn();
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private static boolean hasNamedAsset(JsonNode assets, String name) {
    for (JsonNode asset : assets) {
      if (name.equals(asset.path("name").asText())) {
        return true;
      }
    }
    return false;
  }

  private MvcResult login(String username, String password) throws Exception {
    return mvc.perform(
            post("/api/auth/login")
                .header("X-Studio-Client", "automation")
                .with(origin())
                .contentType("application/json")
                .content(
                    mapper.writeValueAsString(Map.of("username", username, "password", password))))
        .andExpect(status().isOk())
        .andExpect(cookie().httpOnly("studio_session", true))
        .andReturn();
  }

  private MvcResult createUser(Cookie cookie, String username, String role) throws Exception {
    return mvc.perform(
            post("/api/users")
                .with(origin())
                .cookie(cookie)
                .contentType("application/json")
                .content(
                    mapper.writeValueAsString(
                        Map.of("username", username, "password", "password-123", "role", role))))
        .andExpect(status().isOk())
        .andReturn();
  }

  private static String sessionCookie(MvcResult result) {
    return result.getResponse().getCookie("studio_session").getValue();
  }

  private static RequestPostProcessor origin() {
    return request -> {
      request.addHeader("Origin", ORIGIN);
      return request;
    };
  }
}
