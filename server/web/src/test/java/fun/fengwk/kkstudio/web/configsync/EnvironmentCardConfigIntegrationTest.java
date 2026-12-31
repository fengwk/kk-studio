package fun.fengwk.kkstudio.web.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** PostgreSQL-backed HTTP tests for the Environment card resource, independent of config sync. */
class EnvironmentCardConfigIntegrationTest extends ConfigSyncTestSupport {
  /** 带备注且从未连接的卡片返回的全部字段：没有任何凭据，空的可选字段不出现。 */
  private static final Set<String> CARD_FIELDS =
      Set.of(
          "id",
          "name",
          "note",
          "relayOnly",
          "daemonConfig",
          "mcpServerIds",
          "skillPackageIds",
          "variables",
          "status",
          "statusExpiresAt",
          "configurationProblems",
          "capabilities",
          "version",
          "createdAt",
          "updatedAt");

  @Autowired private JdbcTemplate jdbc;

  /** 在同一张卡片上验证陈旧 CAS、绑定码签发与先归档再删除的生命周期。 */
  @Test
  void createReadListStaleCasIssueBindCodeAndDelete() throws Exception {
    JsonNode created = create("card-env", "  host note  ");
    String id = created.path("id").asText();
    String path = "/api/platform/environments/" + id;
    assertEquals(0, created.path("version").asInt());
    assertEquals("host note", created.path("note").asText());
    assertEquals("/bin/bash", created.at("/daemonConfig/bashExecutable").asText());
    assertEquals("http://127.0.0.1:7890", created.at("/daemonConfig/proxyUrl").asText());
    assertFalse(created.path("daemonConfig").has("lsp"));
    assertEquals(CARD_FIELDS, Set.copyOf(created.propertyNames()));
    assertEquals("host note", storedNote(id));
    assertEquals(0, storedVersion(id));
    JsonNode stored = storedConfig(id);
    assertEquals("/bin/bash", stored.path("bashExecutable").asText());
    assertEquals("http://127.0.0.1:7890", stored.path("proxyUrl").asText());

    JsonNode read = getData(path);
    assertEquals("host note", read.path("note").asText());
    assertEquals(created.path("daemonConfig"), read.path("daemonConfig"));
    assertEquals(CARD_FIELDS, Set.copyOf(read.propertyNames()));

    JsonNode listed = getData("/api/platform/environments").get(0);
    assertEquals(read.path("note"), listed.path("note"));
    assertEquals(read.path("daemonConfig"), listed.path("daemonConfig"));
    assertEquals(CARD_FIELDS, Set.copyOf(listed.propertyNames()));

    JsonNode updated = putData(path, update("0", "updated note", changedConfig()));
    assertEquals(1, updated.path("version").asInt());
    assertEquals("updated note", updated.path("note").asText());
    assertEquals("/usr/bin/bash", updated.at("/daemonConfig/bashExecutable").asText());
    assertEquals("http://127.0.0.1:7891", updated.at("/daemonConfig/proxyUrl").asText());
    assertFalse(updated.path("daemonConfig").has("lsp"));
    assertEquals("updated note", storedNote(id));
    assertEquals(1, storedVersion(id));

    JsonNode beforeStale = getData(path);
    perform(
        put(path)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(update("0", "stale note", config()))),
        409);
    JsonNode afterStale = getData(path);
    assertEquals(beforeStale.path("version"), afterStale.path("version"));
    assertEquals(beforeStale.path("note"), afterStale.path("note"));
    assertEquals(beforeStale.path("daemonConfig"), afterStale.path("daemonConfig"));
    assertEquals(beforeStale.path("updatedAt"), afterStale.path("updatedAt"));

    JsonNode bindCode = postData(path + "/bind-codes", Map.of("expectedVersion", "1"));
    assertFalse(bindCode.path("code").asText().isBlank());
    assertTrue(bindCode.hasNonNull("expiresAt"));
    assertFalse(bindCode.has("registrationToken"));
    assertFalse(bindCode.has("daemonToken"));
    assertEquals(1, storedVersion(id));

    perform(delete(path).param("expectedVersion", "1"), 204);
    assertEquals(0, countEnvironments());
  }

  @Test
  void identicalPutAdvancesVersionAndEmptyGlobalRulesRoundTrip() throws Exception {
    String note = "e2e environment note";
    Map<String, Object> daemon = new LinkedHashMap<>(config());
    daemon.put("builtinAgentsMdPaths", List.of("~/.agents/AGENTS.md", "/etc/kk-e2e/AGENTS.md"));
    daemon.put("localAgent", Map.of("maxConcurrentSessions", 3));
    JsonNode created =
        postData(
            "/api/platform/environments",
            Map.of("name", "card-cas", "note", note, "daemonConfig", daemon));
    String id = created.required("id").asText();
    String path = "/api/platform/environments/" + id;
    assertEquals(objectMapper.valueToTree(daemon), created.required("daemonConfig"));
    Map<String, Object> body = update("999999", note, daemon);
    for (String selection : List.of("mcpServerIds", "skillPackageIds")) {
      var incomplete = new LinkedHashMap<>(body);
      incomplete.remove(selection);
      mockMvc
          .perform(
              put(path)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(incomplete)))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("validation"))
          .andExpect(jsonPath("$.detail").value(selection + " is required"));
    }
    mockMvc
        .perform(
            put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"));
    body.put("expectedVersion", "0");
    JsonNode saved = putData(path, body);
    assertEquals(created.required("id"), saved.required("id"));
    assertEquals(created.required("daemonConfig"), saved.required("daemonConfig"));
    assertEquals("1", saved.required("version").asText());
    body.put("expectedVersion", "1");
    daemon.put("builtinAgentsMdPaths", List.of());
    JsonNode repeated = putData(path, body);
    assertEquals("2", repeated.required("version").asText());
    assertEquals(objectMapper.valueToTree(daemon), repeated.required("daemonConfig"));
    assertEquals(repeated.required("daemonConfig"), getData(path).required("daemonConfig"));
    assertEquals(2, storedVersion(id));
  }

  @Test
  void invalidBodiesAndUnknownFieldsFailWithoutMutation() throws Exception {
    JsonNode created = create("invalid-env", "initial note");
    String id = created.path("id").asText();
    String path = "/api/platform/environments/" + id;
    long version = storedVersion(id);
    String note = storedNote(id);
    String config = storedConfigJson(id);

    for (String json :
        List.of(
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[]}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":null}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":{\"unexpected\":\"x\"}}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":{\"lsp\":{\"servers\":[]}}}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":{},\"unexpected\":\"x\"}",
            "{\"expectedVersion\":\" 0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":{}}",
            "{\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":{}}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"note\":\"bad\\u0000note\",\"daemonConfig\":{}}")) {
      perform(put(path).contentType(MediaType.APPLICATION_JSON).content(json), 400);
    }

    mockMvc
        .perform(
            put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":{\"lsp\":null}}"))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.type").value("about:blank"))
        .andExpect(jsonPath("$.status").value(400))
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("daemonConfig.lsp is not allowed"))
        .andExpect(jsonPath("$.reason").doesNotExist())
        .andExpect(jsonPath("$.resource").doesNotExist());

    for (String json :
        List.of(
            "{\"name\":\"invalid-create\"}",
            "{\"name\":\"invalid-create\",\"daemonConfig\":{\"mcpServers\":{}}}",
            "{\"name\":\"invalid-create\",\"daemonConfig\":{},\"mcpSecretPatch\":{}}",
            "{\"name\":\"invalid-create\",\"daemonConfig\":{\"unexpected\":\"x\"}}",
            "{\"name\":\"invalid-create\",\"daemonConfig\":{},\"unexpected\":\"x\"}")) {
      perform(
          post("/api/platform/environments").contentType(MediaType.APPLICATION_JSON).content(json),
          400);
    }

    mockMvc
        .perform(
            put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedVersion\":\"0\",\"mcpServerIds\":[],\"skillPackageIds\":[],\"daemonConfig\":{}}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("relayOnly is required"));

    assertEquals(version, storedVersion(id));
    assertEquals(note, storedNote(id));
    assertEquals(config, storedConfigJson(id));
    assertEquals(1, countEnvironments());
  }

  @Test
  void emptyDaemonConfigIsAcceptedOnCreateAndUpdate() throws Exception {
    JsonNode created =
        postData(
            "/api/platform/environments", Map.of("name", "empty-config", "daemonConfig", Map.of()));
    String path = "/api/platform/environments/" + created.path("id").asText();
    JsonNode config = created.path("daemonConfig");
    assertEquals(
        List.of("builtinAgentsMdPaths", "localAgent"), List.copyOf(config.propertyNames()));
    assertEquals(
        List.of("~/.agents/AGENTS.md"),
        objectMapper.convertValue(config.get("builtinAgentsMdPaths"), List.class));
    assertEquals(4, config.at("/localAgent/maxConcurrentSessions").asInt());
    JsonNode updated = putData(path, update("0", null, Map.of()));
    assertEquals(config, updated.path("daemonConfig"));
    assertEquals(1, updated.path("version").asInt());
  }

  @Test
  void oldInstallSettingsAndGlobalUninstallInterfacesAreRejected() throws Exception {
    JsonNode created = create("old-route-env", "note");
    String id = created.path("id").asText();
    String path = "/api/platform/environments/" + id;

    perform(
        put(path + "/install-settings")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(update("0", "note", config()))),
        404);
    perform(get("/api/platform/daemon-uninstall-scripts/windows"), 404);
    perform(
        put(path)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                "{\"expectedVersion\":\"0\",\"installConfig\":{\"operatingSystem\":\"linux\"}}"),
        400);

    assertEquals(0, storedVersion(id));
    assertEquals(1, countEnvironments());
  }

  private JsonNode create(String name, String note) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", name);
    if (note != null) {
      body.put("note", note);
    }
    body.put("daemonConfig", config());
    return postData("/api/platform/environments", body);
  }

  private static Map<String, Object> update(String version, String note, Object config) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("expectedVersion", version);
    body.put("relayOnly", false);
    body.put("mcpServerIds", List.of());
    body.put("skillPackageIds", List.of());
    if (note != null) {
      body.put("note", note);
    }
    body.put("daemonConfig", config);
    return body;
  }

  private static Map<String, Object> config() {
    return Map.of("bashExecutable", "/bin/bash", "proxyUrl", "http://127.0.0.1:7890");
  }

  private static Map<String, Object> changedConfig() {
    return Map.of(
        "bashExecutable", "/usr/bin/bash",
        "proxyUrl", "http://127.0.0.1:7891");
  }

  private long storedVersion(String id) {
    Long version =
        jdbc.queryForObject(
            "select version from environment where id = ?", Long.class, Long.valueOf(id));
    return version == null ? -1 : version;
  }

  private String storedNote(String id) {
    return jdbc.queryForObject(
        "select description from environment where id = ?", String.class, Long.valueOf(id));
  }

  private JsonNode storedConfig(String id) {
    return objectMapper.readTree(storedConfigJson(id));
  }

  private String storedConfigJson(String id) {
    return jdbc.queryForObject(
        "select config::text from environment where id = ?", String.class, Long.valueOf(id));
  }

  private int countEnvironments() {
    Integer count = jdbc.queryForObject("select count(1) from environment", Integer.class);
    return count == null ? 0 : count;
  }
}
