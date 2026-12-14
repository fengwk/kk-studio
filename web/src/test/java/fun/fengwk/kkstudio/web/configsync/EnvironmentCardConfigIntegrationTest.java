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
import java.util.UUID;

/** PostgreSQL-backed HTTP tests for the Environment card resource, independent of config sync. */
class EnvironmentCardConfigIntegrationTest extends ConfigSyncTestSupport {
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
    assertEquals("jdtls", created.at("/daemonConfig/lsp/servers/jdtls/command/0").asText());
    assertFalse(created.has("installConfig"));
    assertFalse(created.has("registrationToken"));
    assertFalse(created.has("daemonToken"));
    assertEquals("host note", storedNote(id));
    assertEquals(0, storedVersion(id));
    JsonNode stored = storedConfig(id);
    assertEquals("/bin/bash", stored.path("bashExecutable").asText());
    assertEquals("http://127.0.0.1:7890", stored.path("proxyUrl").asText());

    JsonNode read = getData(path);
    assertEquals("host note", read.path("note").asText());
    assertEquals(created.path("daemonConfig"), read.path("daemonConfig"));
    assertFalse(read.has("registrationToken"));

    JsonNode listed = getData("/api/platform/environments").get(0);
    assertEquals(read.path("note"), listed.path("note"));
    assertEquals(read.path("daemonConfig"), listed.path("daemonConfig"));
    assertFalse(listed.has("registrationToken"));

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

    mockMvc
        .perform(delete(path).param("expectedVersion", "1"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("ENVIRONMENT_NOT_ARCHIVED"));

    JsonNode archived =
        data(
            perform(
                post(path + "/archive")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("expectedVersion", "1"))),
                200));
    assertTrue(archived.hasNonNull("archivedAt"));
    assertEquals("2", archived.path("version").asText());
    perform(delete(path).param("expectedVersion", archived.path("version").asText()), 204);
    assertEquals(0, countEnvironments());
  }

  @Test
  void invalidBodiesAndRemovedHttpFieldsFailWithoutMutation() throws Exception {
    JsonNode created = create("invalid-env", "initial note");
    String id = created.path("id").asText();
    String path = "/api/platform/environments/" + id;
    long version = storedVersion(id);
    String note = storedNote(id);
    String config = storedConfigJson(id);

    for (String json :
        List.of(
            "{\"expectedVersion\":\"0\",\"relayOnly\":false}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"daemonConfig\":null}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"daemonConfig\":{\"studioUrl\":\"https://studio.example.com\"}}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"daemonConfig\":{\"lsp\":{\"servers\":[]}}}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"daemonConfig\":{},\"installConfig\":{\"operatingSystem\":\"linux\"}}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"daemonConfig\":{},\"operatingSystem\":\"linux\"}",
            "{\"expectedVersion\":\" 0\",\"relayOnly\":false,\"daemonConfig\":{}}",
            "{\"relayOnly\":false,\"daemonConfig\":{}}",
            "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"note\":\"bad\\u0000note\",\"daemonConfig\":{}}")) {
      perform(put(path).contentType(MediaType.APPLICATION_JSON).content(json), 400);
    }

    mockMvc
        .perform(
            put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedVersion\":\"0\",\"relayOnly\":false,\"daemonConfig\":{\"lsp\":{\"servers\":{}}}}"))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.type").value("about:blank"))
        .andExpect(jsonPath("$.status").value(400))
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(
            jsonPath("$.detail")
                .value("daemonConfig.lsp.servers: must declare at least one server"))
        .andExpect(jsonPath("$.reason").doesNotExist())
        .andExpect(jsonPath("$.resource").doesNotExist());

    for (String json :
        List.of(
            "{\"name\":\"old-create\"}",
            "{\"name\":\"old-create\",\"daemonConfig\":{\"studioUrl\":\"https://studio.example.com\"}}",
            "{\"name\":\"old-create\",\"installConfig\":{\"operatingSystem\":\"linux\"}}",
            "{\"name\":\"old-create\",\"operatingSystem\":\"linux\"}")) {
      perform(
          post("/api/platform/environments").contentType(MediaType.APPLICATION_JSON).content(json),
          400);
    }

    mockMvc
        .perform(
            put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"0\",\"daemonConfig\":{}}"))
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
    if (note != null) {
      body.put("note", note);
    }
    body.put("daemonConfig", config);
    return body;
  }

  private static Map<String, Object> config() {
    return Map.of(
        "bashExecutable",
        "/bin/bash",
        "proxyUrl",
        "http://127.0.0.1:7890",
        "lsp",
        Map.of(
            "servers",
            Map.of(
                "jdtls",
                Map.of(
                    "command",
                    List.of("jdtls", "--stdio"),
                    "extensions",
                    List.of(".java"),
                    "rootMarkers",
                    List.of("pom.xml"),
                    "firstMatchMarkers",
                    List.of(".git")))));
  }

  private static Map<String, Object> changedConfig() {
    return Map.of(
        "bashExecutable", "/usr/bin/bash",
        "proxyUrl", "http://127.0.0.1:7891");
  }

  private long storedVersion(String id) {
    Long version =
        jdbc.queryForObject(
            "select version from environment where id = ?", Long.class, UUID.fromString(id));
    return version == null ? -1 : version;
  }

  private String storedNote(String id) {
    return jdbc.queryForObject(
        "select note from environment where id = ?", String.class, UUID.fromString(id));
  }

  private JsonNode storedConfig(String id) {
    return objectMapper.readTree(storedConfigJson(id));
  }

  private String storedConfigJson(String id) {
    return jdbc.queryForObject(
        "select daemon_config::text from environment where id = ?",
        String.class,
        UUID.fromString(id));
  }

  private int countEnvironments() {
    Integer count = jdbc.queryForObject("select count(1) from environment", Integer.class);
    return count == null ? 0 : count;
  }
}
