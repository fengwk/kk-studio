package fun.fengwk.kkstudio.web.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockCookie;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncYaml;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** PostgreSQL-backed HTTP acceptance tests for owner-scoped user configuration sync. */
class ConfigSyncIntegrationTest extends ConfigSyncTestSupport {

  @Autowired private StudioAccountService accounts;
  @Autowired private JdbcTemplate jdbc;

  @Test
  void identicalPortableYamlCreatesIndependentOwnerScopedRows() throws Exception {
    Long adminId = testAdminUserId();
    UserSession user = createUser("config-sync-user");
    String sharedName = "sync_shared_" + unique();
    String adminOnlyName = "sync_admin_only_" + unique();
    String userOnlyName = "sync_user_only_" + unique();
    String yaml =
        "format: kk-studio-user-config-v1\n"
            + "providers:\n  - name: "
            + sharedName
            + "\n    providerType: openai\n";

    JsonNode adminImport = importYaml(null, yaml);
    JsonNode userImport = importYaml(user.cookie(), yaml);
    assertTrue(named(adminImport.path("imported"), sharedName));
    assertTrue(named(userImport.path("imported"), sharedName));

    String adminRowId = providerRowId(adminId, sharedName);
    String userRowId = providerRowId(user.id(), sharedName);
    assertNotEquals(adminRowId, userRowId, "each owner must receive an independent catalog row");
    assertEquals(adminRowId, providerRowId(adminId, sharedName));
    assertEquals(userRowId, providerRowId(user.id(), sharedName));

    importYaml(null, providerYaml(adminOnlyName));
    importYaml(user.cookie(), providerYaml(userOnlyName));
    assertStatus(
        user.cookie(),
        post("/api/me/config-sync/export")
            .contentType(MediaType.APPLICATION_JSON)
            .content(exportRequest(adminOnlyName)));
    assertFalse(named(inventory(user.cookie()).path("items"), adminOnlyName));
    assertStatus(
        null,
        post("/api/me/config-sync/export")
            .contentType(MediaType.APPLICATION_JSON)
            .content(exportRequest(userOnlyName)));
    assertFalse(named(inventory(null).path("items"), userOnlyName));

    String portable = exportYaml(user.cookie(), sharedName);
    Map<String, Object> document = ConfigSyncTestSupport.parseYaml(portable);
    assertEquals("kk-studio-user-config-v1", document.get("format"));
    assertEquals(List.of("format", "providers"), List.copyOf(document.keySet()));
    assertFalse(portable.contains("ownerUserId"));
    assertFalse(portable.contains("owner_user_id"));
    assertFalse(portable.contains("system-settings-v1"));
  }

  @Test
  void exportOmitsCredentialIdentityAndSharedSettings() throws Exception {
    String name = "sync_secret_" + unique();
    String credential = "portable-secret-" + unique();
    JsonNode created =
        postData(
            "/api/platform/providers",
            Map.of(
                "name", name,
                "description", "private provider",
                "providerType", "openai",
                "baseUrl", "https://api.example.com/v1",
                "credential", Map.of("operation", "SET", "value", credential),
                "modelCallTimeoutMillis", "120000",
                "modelCallIdleTimeoutMillis", "30000"));
    String yaml = exportYaml(null, name);

    assertTrue(yaml.contains("kk-studio-user-config-v1"));
    assertFalse(yaml.contains(credential));
    assertFalse(yaml.contains("credential:"));
    assertFalse(yaml.contains(created.path("id").asText()));
    assertFalse(yaml.contains("ownerUserId"));
    assertFalse(yaml.contains("owner_user_id"));
    assertFalse(yaml.contains("allowedPrivateDestinations"));
    assertFalse(yaml.contains("system-settings-v1"));
  }

  /** 没有格式标识的文件被拒绝，错误响应不回显文件内容。 */
  @Test
  void importRejectsFileWithoutFormatMarkerWithoutEchoingIt() throws Exception {
    MvcResult rejected =
        mockMvc
            .perform(
                post("/api/me/config-sync/check-import")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("yaml", "providers: []\n"))))
            .andExpect(status().isBadRequest())
            .andReturn();
    assertFalse(body(rejected).contains("providers: []"));
  }

  /** Provider 导出保持默认超时与重试覆盖形状；导入未配置超时落空列，显式空数组保持禁用。 */
  @Test
  void providerExportAndImportKeepDefaultTimeoutAndRetryShape() throws Exception {
    String defaulted = "sync_default_" + unique();
    postData("/api/platform/providers", Map.of("name", defaulted, "providerType", "openai"));
    Map<String, Object> defaultedDocument = parseYaml(exportYaml(null, defaulted));
    @SuppressWarnings("unchecked")
    Map<String, Object> defaultedEntry =
        ((List<Map<String, Object>>) defaultedDocument.get("providers")).get(0);
    assertEquals(1_800_000L, ((Number) defaultedEntry.get("modelCallTimeoutMillis")).longValue());
    assertEquals(120_000L, ((Number) defaultedEntry.get("modelCallIdleTimeoutMillis")).longValue());
    assertFalse(defaultedEntry.containsKey("modelHttpRetryStatusCodes"));

    String disabled = "sync_disabled_" + unique();
    postData(
        "/api/platform/providers",
        Map.of("name", disabled, "providerType", "openai", "modelHttpRetryStatusCodes", List.of()));
    Map<String, Object> disabledDocument = parseYaml(exportYaml(null, disabled));
    @SuppressWarnings("unchecked")
    Map<String, Object> disabledEntry =
        ((List<Map<String, Object>>) disabledDocument.get("providers")).get(0);
    assertEquals(List.of(), disabledEntry.get("modelHttpRetryStatusCodes"));

    String imported = "sync_imported_" + unique();
    importYaml(
        null,
        "format: kk-studio-user-config-v1\nproviders:\n  - name: "
            + imported
            + "\n    providerType: openai\n    modelCallTimeoutMillis: 120000\n"
            + "    modelCallIdleTimeoutMillis: 30000\n    modelHttpRetryStatusCodes: []\n");
    JsonNode importedProvider = findProvider(null, imported);
    assertEquals("120000", importedProvider.path("modelCallTimeoutMillis").asText());
    assertEquals("30000", importedProvider.path("modelCallIdleTimeoutMillis").asText());
    assertEquals(List.of(), listText(importedProvider.path("modelHttpRetryStatusCodes")));

    String importedDefault = "sync_imported_default_" + unique();
    importYaml(null, providerYaml(importedDefault));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from provider where name = ? and model_call_timeout_millis is null"
                + " and model_call_idle_timeout_millis is null and http_retry_status_codes is null",
            Integer.class,
            importedDefault));
  }

  @Test
  void rejectsNulInYamlImportBeforeDatabaseWrite() throws Exception {
    String name = "sync_nul_" + unique();
    String yaml =
        "format: kk-studio-user-config-v1\nproviders:\n  - name: "
            + name
            + "\n    providerType: openai\n    description: \"bad\\0description\"\n";

    MvcResult result =
        mockMvc
            .perform(
                post("/api/me/config-sync/import")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("yaml", yaml))))
            .andExpect(status().isBadRequest())
            .andReturn();
    assertEquals(
        "providers[0].description must not contain NUL", data(result).path("detail").asText());
    assertNull(findProvider(null, name));
    assertEquals(
        0,
        jdbc.queryForObject("select count(*) from provider where name = ?", Integer.class, name));
  }

  @Test
  void conflictingImportRequiresExplicitKeepExistingAndNeverOverwrites() throws Exception {
    UserSession user = createUser("config-sync-conflict-user");
    String name = "sync_conflict_" + unique();
    String yaml = providerYaml(name);
    importYaml(user.cookie(), yaml);
    JsonNode original = findProvider(user.cookie(), name);

    JsonNode preview =
        data(
            mockMvc
                .perform(
                    post("/api/me/config-sync/check-import")
                        .cookie(user.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("yaml", yaml))))
                .andExpect(status().isOk())
                .andReturn());
    assertTrue(preview.path("conflicts").findValuesAsString("name").contains(name));
    assertTrue(
        preview.has("created") && preview.has("skipped") && preview.has("credentialsRequired"));

    MvcResult incompleteConfirmation =
        mockMvc
            .perform(
                post("/api/me/config-sync/import")
                    .cookie(user.cookie())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        objectMapper.writeValueAsString(
                            Map.of(
                                "yaml",
                                yaml,
                                "keepExisting",
                                true,
                                "confirmedConflicts",
                                List.of()))))
            .andExpect(status().isConflict())
            .andReturn();
    assertFalse(body(incompleteConfirmation).contains(yaml));
    assertEquals(original, findProvider(user.cookie(), name));

    JsonNode result =
        data(
            mockMvc
                .perform(
                    post("/api/me/config-sync/import")
                        .cookie(user.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            objectMapper.writeValueAsString(
                                Map.of(
                                    "yaml",
                                    yaml,
                                    "keepExisting",
                                    true,
                                    "confirmedConflicts",
                                    List.of(ref("providers", name))))))
                .andExpect(status().isOk())
                .andReturn());
    assertTrue(result.path("skipped").findValuesAsString("name").contains(name));
    assertEquals(original, findProvider(user.cookie(), name));
  }

  @Test
  void systemSettingsSyncIsAdminOnlyAndFileCannotExtendPrivateDestinationAllowlist()
      throws Exception {
    UserSession user = createUser("config-sync-settings-user");
    for (String endpoint : List.of("export", "import")) {
      MvcResult denied =
          mockMvc
              .perform(
                  post("/api/platform/config-sync/system-settings/" + endpoint)
                      .cookie(user.cookie())
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(endpoint.equals("export") ? "{}" : "{\"yaml\":\"\"}"))
              .andExpect(status().isForbidden())
              .andReturn();
      assertFalse(body(denied).isBlank());
    }

    JsonNode exported =
        data(
            mockMvc
                .perform(
                    post("/api/platform/config-sync/system-settings/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn());
    String yaml = exported.path("yaml").asText();
    Map<String, Object> document = ConfigSyncTestSupport.parseYaml(yaml);
    assertEquals("kk-studio-system-settings-v1", document.get("format"));
    @SuppressWarnings("unchecked")
    Map<String, Object> settings = (Map<String, Object>) document.get("settings");
    assertFalse(settings.containsKey("backendNetwork"));
    JsonNode before = getData("/api/platform/settings").path("backendNetwork");
    postData("/api/platform/config-sync/system-settings/import", Map.of("yaml", yaml));
    assertEquals(before, getData("/api/platform/settings").path("backendNetwork"));

    settings.put("backendNetwork", Map.of("allowedPrivateDestinations", "127.0.0.1,10.0.0.0/8"));
    String attemptedExtension = new ConfigSyncYaml().dump(document);
    MvcResult rejected =
        mockMvc
            .perform(
                post("/api/platform/config-sync/system-settings/import")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("yaml", attemptedExtension))))
            .andExpect(status().isBadRequest())
            .andReturn();
    assertFalse(body(rejected).contains("127.0.0.1,10.0.0.0/8"));
    assertEquals(before, getData("/api/platform/settings").path("backendNetwork"));
  }

  @Test
  void systemSettingsImportWithoutRetryBackoffStrategyReturnsFieldValidation() throws Exception {
    String path = "/api/platform/config-sync/system-settings";
    var yaml = new ConfigSyncYaml();
    var document = yaml.parse(postData(path + "/export", Map.of()).path("yaml").asText());
    Map<?, ?> settings = (Map<?, ?>) document.get("settings");
    Map<?, ?> aiRuntime = (Map<?, ?>) settings.get("aiRuntime");
    aiRuntime.remove("retryBackoffStrategy");

    mockMvc
        .perform(
            post(path + "/import")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("yaml", yaml.dump(document)))))
        .andExpect(status().isBadRequest())
        .andExpect(
            jsonPath("$.errors['aiRuntime.retryBackoffStrategy']")
                .value("aiRuntime.retryBackoffStrategy is required"));
  }

  @Test
  void privateIpProviderDestinationIsRejectedByPreviewAndImport() throws Exception {
    String name = "sync_private_ip_" + unique();
    String privateUrl = "http://127.0.0.1:8899/v1";
    String yaml =
        "format: kk-studio-user-config-v1\nproviders:\n"
            + "  - name: "
            + name
            + "\n"
            + "    providerType: openai\n"
            + "    baseUrl: "
            + privateUrl
            + "\n";

    for (String endpoint : List.of("check-import", "import")) {
      MvcResult rejected =
          mockMvc
              .perform(
                  post("/api/me/config-sync/" + endpoint)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(objectMapper.writeValueAsString(Map.of("yaml", yaml))))
              .andExpect(status().isBadRequest())
              .andReturn();
      assertFalse(body(rejected).contains(privateUrl));
    }
    assertNull(findProvider(null, name), "denied private destinations must not persist");
  }

  private UserSession createUser(String username) {
    String password = "config-sync-test-password";
    var created = accounts.create(username, password, StudioRole.USER);
    String token = accounts.login(username, password).token();
    return new UserSession(created.id(), new MockCookie(StudioBrowserSession.COOKIE, token));
  }

  private JsonNode importYaml(Cookie cookie, String yaml) throws Exception {
    var request =
        post("/api/me/config-sync/import")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of("yaml", yaml)));
    if (cookie != null) {
      request.cookie(cookie);
    }
    return data(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private String exportYaml(Cookie cookie, String name) throws Exception {
    var request =
        post("/api/me/config-sync/export")
            .contentType(MediaType.APPLICATION_JSON)
            .content(exportRequest(name));
    if (cookie != null) {
      request.cookie(cookie);
    }
    return data(mockMvc.perform(request).andExpect(status().isOk()).andReturn())
        .path("yaml")
        .asText();
  }

  private JsonNode findProvider(Cookie cookie, String name) throws Exception {
    var request = get("/api/platform/providers");
    if (cookie != null) {
      request.cookie(cookie);
    }
    JsonNode providers = data(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
    for (JsonNode provider : providers) {
      if (name.equals(provider.path("name").asText())) {
        return provider;
      }
    }
    return null;
  }

  private String providerRowId(Long ownerId, String name) {
    return jdbc.queryForObject(
        "select id::text from provider where owner_user_id = ? and name = ?",
        String.class,
        ownerId,
        name);
  }

  private void assertStatus(Cookie cookie, MockHttpServletRequestBuilder request) throws Exception {
    if (cookie != null) {
      request.cookie(cookie);
    }
    mockMvc.perform(request).andExpect(status().is4xxClientError());
  }

  private JsonNode inventory(Cookie cookie) throws Exception {
    var request = get("/api/me/config-sync");
    if (cookie != null) {
      request.cookie(cookie);
    }
    return data(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private static boolean named(JsonNode refs, String name) {
    return refs.findValuesAsString("name").contains(name);
  }

  private static String providerYaml(String name) {
    return "format: kk-studio-user-config-v1\nproviders:\n  - name: "
        + name
        + "\n    providerType: openai\n";
  }

  private static String exportRequest(String name) {
    return "{\"items\":[{\"kind\":\"providers\",\"name\":\"" + name + "\"}]}";
  }

  private static Map<String, String> ref(String kind, String name) {
    return Map.of("kind", kind, "name", name);
  }

  private record UserSession(Long id, Cookie cookie) {}

  private static String unique() {
    return UUID.randomUUID().toString().substring(0, 8);
  }
}
