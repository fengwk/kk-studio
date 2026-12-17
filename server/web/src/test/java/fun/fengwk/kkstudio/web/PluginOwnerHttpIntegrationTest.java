package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.PluginTool.Result;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginToolService;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Owner-scoped plugin configuration and credential behavior through real PostgreSQL-backed HTTP.
 */
@Import(PluginOwnerHttpIntegrationTest.TestPluginConfiguration.class)
class PluginOwnerHttpIntegrationTest extends WebPostgresTestSupport {

  private static final String ORIGIN = "http://localhost";
  private static final String PLUGIN_ID = "owner-http-probe";
  private static final String ADMIN_USERNAME = WebAccountTestFixture.ADMIN_USERNAME;
  private static final String PASSWORD = WebAccountTestFixture.ADMIN_PASSWORD;
  private static final String PLUGIN_PATH = "/api/me/plugins/" + PLUGIN_ID;

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private PluginToolService pluginToolService;
  @Autowired private StudioAccountService accounts;

  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
  }

  @Test
  void adminAndUserHaveIsolatedVersionedConfigurationAndWriteOnlyCredentials() throws Exception {
    StudioAccountService.Login admin = accounts.login(ADMIN_USERNAME, PASSWORD);
    accounts.create("plugin-owner-user", PASSWORD, StudioRole.USER);
    StudioAccountService.Login user = accounts.login("plugin-owner-user", PASSWORD);
    Cookie adminCookie = sessionCookie(admin);
    Cookie userCookie = sessionCookie(user);

    MvcResult userInitial = getPlugin(userCookie).andExpect(status().isOk()).andReturn();
    assertEquals(1, version(userInitial));

    String userSecretOne = "synthetic-user-secret-one";
    MvcResult userWriteOne =
        putConfiguration(userCookie, 1, "{\"workspace\":\"user-workspace\"}", userSecretOne)
            .andExpect(status().isOk())
            .andReturn();
    assertWriteOnly(userWriteOne, userSecretOne);
    assertEquals(2, version(userWriteOne));

    // A user version is not an administrator's version or an owner selector: the same route with
    // the administrator session addresses only the administrator's independent configuration.
    putConfiguration(
            adminCookie, 2, "{\"workspace\":\"admin-workspace\"}", "synthetic-admin-secret")
        .andExpect(status().isConflict());

    MvcResult adminWrite =
        putConfiguration(
                adminCookie, 1, "{\"workspace\":\"admin-workspace\"}", "synthetic-admin-secret")
            .andExpect(status().isOk())
            .andReturn();
    assertWriteOnly(adminWrite, "synthetic-admin-secret");
    assertEquals(2, version(adminWrite));

    MvcResult userReadAfterAdmin = getPlugin(userCookie).andExpect(status().isOk()).andReturn();
    assertEquals(2, version(userReadAfterAdmin));
    assertTrue(body(userReadAfterAdmin).contains("user-workspace"));
    assertFalse(body(userReadAfterAdmin).contains("admin-workspace"));
    assertFalse(body(userReadAfterAdmin).contains(userSecretOne));
    assertFalse(body(userReadAfterAdmin).contains("synthetic-admin-secret"));

    String userSecretTwo = "synthetic-user-secret-two";
    MvcResult userWriteTwo =
        putConfiguration(userCookie, 2, "{\"workspace\":\"user-workspace-two\"}", userSecretTwo)
            .andExpect(status().isOk())
            .andReturn();
    assertWriteOnly(userWriteTwo, userSecretTwo);
    assertEquals(3, version(userWriteTwo));

    MvcResult adminRead = getPlugin(adminCookie).andExpect(status().isOk()).andReturn();
    assertEquals(2, version(adminRead));
    assertTrue(body(adminRead).contains("admin-workspace"));
    assertFalse(body(adminRead).contains("user-workspace-two"));
    assertFalse(body(adminRead).contains("synthetic-admin-secret"));
    assertFalse(body(adminRead).contains(userSecretTwo));

    // The real runtime constructs each owner's plugin instance with a scoped credential accessor.
    assertCredentialToolReturns(user.user().id(), userSecretTwo);
    assertCredentialToolReturns(admin.user().id(), "synthetic-admin-secret");
  }

  private void assertCredentialToolReturns(UUID ownerId, String expectedSecret) throws Exception {
    Result result =
        pluginToolService.execute(
            ownerId, PLUGIN_ID, "readCredential", new PluginTool.Request("probe", "{}", null));
    assertEquals(1, result.contents().size());
    String payload = ((TextResultContent) result.contents().get(0)).text();
    assertEquals(expectedSecret, mapper.readTree(payload).path("apiKey").asText());
  }

  private ResultActions getPlugin(Cookie cookie) throws Exception {
    return mvc.perform(get(PLUGIN_PATH).header("Origin", ORIGIN).cookie(cookie));
  }

  private ResultActions putConfiguration(
      Cookie cookie, long expectedVersion, String valuesJson, String secret) throws Exception {
    return mvc.perform(
        put(PLUGIN_PATH + "/configuration")
            .header("Origin", ORIGIN)
            .cookie(cookie)
            .contentType(MediaType.APPLICATION_JSON)
            .content(updateBody(expectedVersion, valuesJson, secret)));
  }

  private String updateBody(long expectedVersion, String valuesJson, String secret)
      throws Exception {
    return mapper.writeValueAsString(
        Map.of(
            "expectedVersion",
            Long.toString(expectedVersion),
            "valuesJson",
            valuesJson,
            "secretPatch",
            Map.of("apiKey", Map.of("operation", "SET", "value", secret))));
  }

  private static Cookie sessionCookie(StudioAccountService.Login account) {
    return new Cookie(StudioBrowserSession.COOKIE, account.token());
  }

  private long version(MvcResult result) throws Exception {
    return json(result).path("configuration").path("version").asLong();
  }

  private String body(MvcResult result) throws Exception {
    return result.getResponse().getContentAsString();
  }

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(body(result));
  }

  private void assertWriteOnly(MvcResult result, String secret) throws Exception {
    String response = body(result);
    assertFalse(response.contains(secret), "the write response must not echo a secret");
    assertTrue(
        json(result)
            .path("configuration")
            .path("secrets")
            .path("apiKey")
            .path("configured")
            .asBoolean());
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class TestPluginConfiguration {
    @Bean
    Plugin ownerHttpProbePlugin() {
      return new OwnerHttpProbePlugin();
    }
  }

  /**
   * Static-key probe with no network integration; its tool observes only host-scoped credentials.
   */
  private static final class OwnerHttpProbePlugin implements Plugin {

    private static final InputSchema VALUES_SCHEMA =
        new InputSchema(
            "owner test configuration",
            Map.of("workspace", new StringSchema("workspace identifier")),
            Set.of(),
            false);
    private static final InputSchema TOOL_SCHEMA =
        new InputSchema("no arguments", Map.of(), Set.of(), false);
    private static final PluginConfigSchema CONFIG_SCHEMA =
        new PluginConfigSchema(VALUES_SCHEMA, "{}", Map.of("apiKey", "Synthetic key"));

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(PLUGIN_ID, "Owner HTTP Probe", "1.0.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return CONFIG_SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.StaticKey("apiKey", Set.of());
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      PluginTool tool =
          new PluginTool() {
            @Override
            public Definition definition() {
              return new Definition("readCredential", "Read the scoped synthetic key", TOOL_SCHEMA);
            }

            @Override
            public Result execute(Request request) {
              String payload = context.credentialAccess().resolve().payloadJson();
              return new Result(List.of(new TextResultContent(payload)), false, "{}");
            }
          };
      return new PluginInstance() {
        @Override
        public <T> List<T> contributions(Class<T> type) {
          return PluginInstance.contributionsOf(type, List.of(tool));
        }

        @Override
        public void close() {}
      };
    }
  }
}
