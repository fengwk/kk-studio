package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheck;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheckResult.Authentication;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheckResult.Reachability;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginDTO;
import fun.fengwk.kkstudio.platform.pluginhost.http.PluginController;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.settings.HttpProxySelector;
import fun.fengwk.kkstudio.platform.settings.OutboundHttpConfiguration;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import javax.sql.DataSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * 真实隔离 PostgreSQL 与真实 HTTP 上 OpenCLI 插件的凭据与生命周期集成测试。
 *
 * <p>只读连接检查只允许当前配置修订与凭据代次出网。
 */
class OpenCliPluginPostgresIntegrationTest {

  private static final String PLUGIN_ID = "opencli";
  private static final String OPENCLI_PACKAGE_PREFIX = "fun.fengwk.kkstudio.plugin.";
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(OWNER_USER_ID, StudioRole.USER);
  private static final String OPENCLI_AUTO_CONFIGURATION_NAME =
      OPENCLI_PACKAGE_PREFIX + "opencli.OpenCliAutoConfiguration";
  private static final String HTTP_GOLDEN = "fun/fengwk/kkstudio/web/plugin/opencli-http.json";

  /** 合成凭据：只用于隔离数据库与 golden，本身没有价值。 */
  private static final String HTTP_GOLDEN_API_KEY = "synthetic-opencli-api-key-97531";

  private static final String HTTP_GOLDEN_INSTANCE_ID = "synthetic-instance-identity";

  /** 生产 HTTP mapper 与该 profile 自己的 MVC converter，golden 因此由真实序列化形态产出。 */
  private static final JsonMapper HTTP_MAPPER = StrictHttpJsonMapperTestSupport.get();

  private static final JacksonJsonHttpMessageConverter HTTP_CONVERTER =
      new JacksonJsonHttpMessageConverter(HTTP_MAPPER);

  private DataSource dataSource;
  private PluginConfigurationRepository configurationRepository;
  private PluginCredentialRepository credentialRepository;
  private PluginAuthAttemptRepository authAttemptRepository;
  private DatabasePluginCredentialStore credentialStore;
  private PlatformTransactionManager transactionManager;

  private final List<HttpServer> runningServers = new ArrayList<>();

  @BeforeEach
  void setUp() {
    dataSource = WebPostgresTestSupport.createIsolatedDatabase();
    JdbcClient jdbcClient = JdbcClient.create(dataSource);
    configurationRepository = new PluginConfigurationRepository(jdbcClient);
    credentialRepository = new PluginCredentialRepository(jdbcClient);
    authAttemptRepository = new PluginAuthAttemptRepository(jdbcClient);
    credentialStore = new DatabasePluginCredentialStore(credentialRepository, Clock.systemUTC());
    transactionManager = new DataSourceTransactionManager(dataSource);
  }

  @AfterEach
  void tearDown() {
    for (HttpServer server : runningServers) {
      server.stop(0);
    }
    runningServers.clear();
  }

  /** 首次租用解析未启用的默认配置，但不为用户创建配置或凭据行。 */
  @Test
  void startupUsesDisabledDefaultsWithoutPersistingRows() {
    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginRegistry registry = context.getBean(PluginRegistry.class);
              assertEquals("OpenCLI", registry.find(PLUGIN_ID).orElseThrow().descriptor().name());

              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                var disabled = check(lease).check();
                assertEquals(Reachability.NOT_CHECKED, disabled.reachability());
                assertEquals(Authentication.NOT_CHECKED, disabled.authentication());
                assertEquals(
                    1L,
                    lease.snapshot().configuredPlugins().stream()
                        .collect(
                            Collectors.toMap(
                                configured -> configured.descriptor().pluginId(),
                                configured -> configured.config().revision()))
                        .get(PLUGIN_ID));
              }
              assertTrue(configurationRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
              assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
            });
  }

  /** 保存的密钥以 Bearer 随真实 HTTP 请求发出。 */
  @Test
  void savedKeyIsSentAsBearerOverRealHttp() throws IOException {
    List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    String values = enabledValues(createControlledServer(requests));

    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginConfigurationService configuration = configurationService(context);

              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  values,
                  Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-1")),
                  false);

              assertEquals(
                  PluginCredentialStatus.CONNECTED,
                  credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).orElseThrow().status());
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertAccepted(check(lease));
              }
              assertSingleCheck(requests, "key-1");
            });
  }

  /** 轮换密钥或原样保存配置都会使旧租约失效；只有当前租约可发送当前密钥。 */
  @Test
  void rotationAndPlainConfigurationSaveInvalidateOlderLeases() throws IOException {
    List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    String values = enabledValues(createControlledServer(requests));

    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginConfigurationService configuration = configurationService(context);
              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  values,
                  Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-1")),
                  false);

              try (PluginCatalogRuntime.Lease oldLease = runtime.acquire(OWNER_USER_ID)) {
                var oldCheck = check(oldLease);
                configuration.configure(
                    OWNER_USER_ID,
                    PLUGIN_ID,
                    2L,
                    values,
                    Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-2")),
                    false);

                assertUnavailable(oldCheck);
                assertTrue(requests.isEmpty(), "the rotated scope must not reach the Hub");
              }

              try (var rotatedLease = runtime.acquire(OWNER_USER_ID)) {
                var rotatedCheck = check(rotatedLease);
                assertAccepted(rotatedCheck);
                assertSingleCheck(requests, "key-2");
                requests.clear();

                // 原样保存配置，无密钥更新；保留密钥不等于保留旧租约的权限。
                configuration.configure(OWNER_USER_ID, PLUGIN_ID, 3L, values, Map.of(), false);
                assertUnavailable(rotatedCheck);
                assertTrue(requests.isEmpty(), "the superseded revision must not reach the Hub");

                try (var currentLease = runtime.acquire(OWNER_USER_ID)) {
                  assertAccepted(check(currentLease));
                }
                assertSingleCheck(requests, "key-2");
              }
            });
  }

  /** 更换目标但未录入新密钥时，旧租约失效，新租约没有凭据，两个目标都不会收到请求。 */
  @Test
  void endpointChangeWithoutReplacementKeyBlocksBothLeasesBeforeHttp() throws IOException {
    List<RecordedRequest> oldRequests = new CopyOnWriteArrayList<>();
    List<RecordedRequest> newRequests = new CopyOnWriteArrayList<>();
    HttpServer oldServer = createControlledServer(oldRequests);
    HttpServer newServer = createControlledServer(newRequests);
    String values = enabledValues(oldServer);
    String moved = enabledValues(newServer);

    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginConfigurationService configuration = configurationService(context);
              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  values,
                  Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-1")),
                  false);

              try (PluginCatalogRuntime.Lease oldLease = runtime.acquire(OWNER_USER_ID)) {
                var oldCheck = check(oldLease);
                configuration.configure(OWNER_USER_ID, PLUGIN_ID, 2L, moved, Map.of(), true);

                assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
                assertUnavailable(oldCheck);
                assertTrue(
                    oldRequests.isEmpty(), "the stale lease must not reach the old endpoint");
                assertTrue(
                    newRequests.isEmpty(), "the stale lease must not reach the new endpoint");
                try (PluginCatalogRuntime.Lease newLease = runtime.acquire(OWNER_USER_ID)) {
                  var newCheck = check(newLease);
                  assertUnavailable(newCheck);
                }
              }
              assertTrue(
                  oldRequests.isEmpty(), "the new lease must not fall back to the old endpoint");
              assertTrue(newRequests.isEmpty(), "the new endpoint has no replacement key");
            });
  }

  /** 更换目标与密钥后，旧租约不能检查连接；新租约只访问新目标。 */
  @Test
  void endpointChangeWithReplacementKeyRevokesOldLease() throws IOException {
    List<RecordedRequest> oldRequests = new CopyOnWriteArrayList<>();
    List<RecordedRequest> newRequests = new CopyOnWriteArrayList<>();
    String before = enabledValues(createControlledServer(oldRequests));
    String after = enabledValues(createControlledServer(newRequests));
    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginConfigurationService configuration = configurationService(context);
              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  before,
                  Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-1")),
                  false);
              try (var oldLease = runtime.acquire(OWNER_USER_ID)) {
                var oldCheck = check(oldLease);
                assertAccepted(oldCheck);
                assertSingleCheck(oldRequests, "key-1");
                assertTrue(newRequests.isEmpty());
                oldRequests.clear();
                configuration.configure(
                    OWNER_USER_ID,
                    PLUGIN_ID,
                    2L,
                    after,
                    Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-2")),
                    true);

                assertUnavailable(oldCheck);
                assertTrue(
                    oldRequests.isEmpty(), "the stale lease must not reach the old endpoint");
                assertTrue(
                    newRequests.isEmpty(), "the stale lease must not reach the new endpoint");

                try (var newLease = runtime.acquire(OWNER_USER_ID)) {
                  assertAccepted(check(newLease));
                }
                assertTrue(oldRequests.isEmpty(), "the new lease must not reach the old endpoint");
                assertSingleCheck(newRequests, "key-2");
              }
            });
  }

  /** 清除密钥后，已成功检查过的旧租约与新租约都不能再发请求。 */
  @Test
  void clearingKeyBlocksBothLeasesBeforeHttp() throws IOException {
    List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    String values = enabledValues(createControlledServer(requests));

    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginConfigurationService configuration = configurationService(context);
              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  values,
                  Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-1")),
                  false);

              try (PluginCatalogRuntime.Lease oldLease = runtime.acquire(OWNER_USER_ID)) {
                var oldCheck = check(oldLease);
                assertAccepted(oldCheck);
                assertSingleCheck(requests, "key-1");
                requests.clear();
                configuration.configure(
                    OWNER_USER_ID,
                    PLUGIN_ID,
                    2L,
                    values,
                    Map.of("apiKey", SecretUpdate.clear()),
                    false);

                assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
                assertUnavailable(oldCheck);
                try (PluginCatalogRuntime.Lease newLease = runtime.acquire(OWNER_USER_ID)) {
                  var newCheck = check(newLease);
                  assertUnavailable(newCheck);
                }
              }
              assertTrue(requests.isEmpty(), "neither lease may reach the Hub after clearing");
            });
  }

  /** 显式连接检查使用该用户当前配置修订；撤销密钥后只投影为 NOT_CHECKED/UNAVAILABLE，绝不出网。 */
  @Test
  void explicitConnectionCheckHonoursTheAppliedRevision() throws IOException {
    List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    String values =
        "{\"enabled\":true,\"baseUrl\":\"http://127.0.0.1:"
            + createControlledServer(requests).getAddress().getPort()
            + "\"}";

    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginRegistry registry = context.getBean(PluginRegistry.class);
              PluginConfigurationService configuration = configurationService(registry, context);
              PluginManagementService management =
                  managementService(registry, runtime, configuration);

              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  values,
                  Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "check-key")),
                  false);
              PluginConnectionCheckDTO checked =
                  management.checkConnection(OWNER_USER_ID, PLUGIN_ID, 2L);
              assertEquals(2L, checked.getAppliedVersion());
              assertEquals(
                  PluginConnectionCheckDTO.Reachability.REACHABLE, checked.getReachability());
              assertEquals(
                  PluginConnectionCheckDTO.Authentication.ACCEPTED, checked.getAuthentication());
              assertEquals(1, requests.size());
              assertEquals("GET", requests.get(0).method());
              assertEquals("/api/resources/dates", requests.get(0).path());
              assertEquals("Bearer check-key", requests.get(0).authorization());

              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  2L,
                  values,
                  Map.of("apiKey", SecretUpdate.clear()),
                  false);
              PluginConnectionCheckDTO revoked =
                  management.checkConnection(OWNER_USER_ID, PLUGIN_ID, 3L);
              assertEquals(
                  PluginConnectionCheckDTO.Reachability.NOT_CHECKED, revoked.getReachability());
              assertEquals(
                  PluginConnectionCheckDTO.Authentication.UNAVAILABLE, revoked.getAuthentication());
              assertEquals(1, requests.size(), "a revoked key must not reach out");
            });
  }

  /**
   * 真实插件与真实管理服务到 HTTP 的共用 golden：GET /api/me/plugins/opencli 的响应体必须与已提交资源逐值一致。
   *
   * <p>配置只给出 baseUrl，其余取值由真实 schema 补齐。
   */
  @Test
  void pluginProjectionMatchesCommittedHttpWireGolden() {
    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginRegistry registry = context.getBean(PluginRegistry.class);
              PluginConfigurationService configuration = configurationService(context);
              PluginManagementService management =
                  managementService(registry, runtime, configuration);

              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  "{\"baseUrl\":\"http://127.0.0.1:8080\"}",
                  Map.of(
                      "apiKey", new SecretUpdate(SecretUpdate.Operation.SET, HTTP_GOLDEN_API_KEY),
                      "instanceId",
                          new SecretUpdate(SecretUpdate.Operation.SET, HTTP_GOLDEN_INSTANCE_ID)),
                  false);

              assertSame(HTTP_MAPPER, HTTP_CONVERTER.getMapper());
              MockMvc mockMvc =
                  MockMvcBuilders.standaloneSetup(new PluginController(management))
                      .setMessageConverters(HTTP_CONVERTER)
                      .build();
              MockHttpServletResponse response =
                  mockMvc
                      .perform(
                          get("/api/me/plugins/" + PLUGIN_ID)
                              .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
                      .andReturn()
                      .getResponse();

              assertEquals(200, response.getStatus());
              String body = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
              assertFalse(body.contains(HTTP_GOLDEN_API_KEY));
              assertEquals(
                  withParsedValuesJson(JsonValues.readTree(goldenText(HTTP_GOLDEN))),
                  withParsedValuesJson(JsonValues.readTree(body)),
                  HTTP_GOLDEN + " must match the live HTTP body");
            });
  }

  /**
   * 私有身份与认证密钥同为受保护秘密：只有 instanceId 时不得显示 CONNECTED，取值不进入普通配置与投影；只撤销认证密钥后回到 NOT_CONNECTED 且出网前 fail
   * closed。
   */
  @Test
  void privateIdentityIsAProtectedSecretAndNeverReportsConnectedOnItsOwn() throws IOException {
    List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    String values = enabledValues(createControlledServer(requests));
    String privateIdentity = "private-instance-identity";

    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginRegistry registry = context.getBean(PluginRegistry.class);
              PluginConfigurationService configuration = configurationService(context);
              PluginManagementService management =
                  managementService(registry, runtime, configuration);

              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  1L,
                  values,
                  Map.of(
                      "instanceId", new SecretUpdate(SecretUpdate.Operation.SET, privateIdentity)),
                  false);
              PluginDTO privateOnly = management.getPlugin(OWNER_USER_ID, PLUGIN_ID);
              assertEquals(PluginCredentialStatus.NOT_CONNECTED, privateOnly.getStatus());
              PluginConfigurationDTO projected = privateOnly.getConfiguration();
              assertFalse(projected.getValuesJson().contains(privateIdentity));
              assertTrue(projected.getSecrets().get("instanceId").isConfigured());
              assertFalse(projected.getSecrets().get("apiKey").isConfigured());

              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  2L,
                  values,
                  Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "key-1")),
                  false);
              assertEquals(
                  PluginCredentialStatus.CONNECTED,
                  management.getPlugin(OWNER_USER_ID, PLUGIN_ID).getStatus());
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertAccepted(check(lease));
              }
              assertSingleCheck(requests, "key-1");
              assertFalse(requests.getFirst().body().contains(privateIdentity));
              assertTrue(
                  management
                      .getPlugin(OWNER_USER_ID, PLUGIN_ID)
                      .getConfiguration()
                      .getSecrets()
                      .get("instanceId")
                      .isConfigured());

              configuration.configure(
                  OWNER_USER_ID,
                  PLUGIN_ID,
                  3L,
                  values,
                  Map.of("apiKey", SecretUpdate.clear()),
                  false);
              assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isPresent());
              assertEquals(
                  PluginCredentialStatus.NOT_CONNECTED,
                  management.getPlugin(OWNER_USER_ID, PLUGIN_ID).getStatus());
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertUnavailable(check(lease));
              }
              assertEquals(1, requests.size(), "no request may reach the Hub without an api key");
            });
  }

  private static String enabledValues(HttpServer server) {
    return "{\"enabled\":true,\"baseUrl\":\"http://127.0.0.1:"
        + server.getAddress().getPort()
        + "\"}";
  }

  private static PluginConnectionCheck check(PluginCatalogRuntime.Lease lease) {
    return lease
        .snapshot()
        .configuredPlugins()
        .getFirst()
        .instance()
        .connectionCheck()
        .orElseThrow();
  }

  private static void assertUnavailable(PluginConnectionCheck check) {
    var result = check.check();
    assertEquals(Reachability.NOT_CHECKED, result.reachability());
    assertEquals(Authentication.UNAVAILABLE, result.authentication());
  }

  private static void assertAccepted(PluginConnectionCheck check) {
    var result = check.check();
    assertEquals(Reachability.REACHABLE, result.reachability());
    assertEquals(Authentication.ACCEPTED, result.authentication());
  }

  private static void assertSingleCheck(List<RecordedRequest> requests, String key) {
    assertEquals(1, requests.size());
    assertEquals("GET", requests.getFirst().method());
    assertEquals("/api/resources/dates", requests.getFirst().path());
    assertEquals("Bearer " + key, requests.getFirst().authorization());
    assertTrue(requests.getFirst().body().isEmpty());
  }

  /** {@code valuesJson} 是原文，但缺省值补齐后的键序不属于契约；比较其 JSON 值，其余字段仍逐值比对。 */
  private static JsonNode withParsedValuesJson(JsonNode plugin) {
    ObjectNode copy = (ObjectNode) plugin.deepCopy();
    ObjectNode configuration = (ObjectNode) copy.get("configuration");
    JsonNode valuesJson = configuration.get("valuesJson");
    if (valuesJson != null && valuesJson.isString()) {
      configuration.set("valuesJson", JsonValues.readTree(valuesJson.asString()));
    }
    return copy;
  }

  /** 已提交的共用 golden 原文：测试只读取，绝不在运行时改写资源。 */
  private static String goldenText(String name) {
    ClassPathResource resource = new ClassPathResource(name);
    try (InputStream in = resource.getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException error) {
      throw new UncheckedIOException("shared plugin HTTP golden must exist: " + name, error);
    }
  }

  private HttpServer createControlledServer(List<RecordedRequest> targetList) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    // 显式连接检查使用的只读端点：只记录请求并返回合法信封，绝不产生任何生成副作用。
    server.createContext(
        "/api/resources/dates",
        exchange -> {
          String auth = exchange.getRequestHeaders().getFirst("Authorization");
          String body =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          targetList.add(
              new RecordedRequest(
                  exchange.getRequestMethod(), exchange.getRequestURI().getPath(), auth, body));
          byte[] response =
              ("{\"status\":200,\"code\":\"OK\",\"success\":true,\"data\":[\"2026-10-16\"]}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, response.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(response);
          }
        });
    // 未处理的路径也必须记录，避免错误路由绕过无请求断言。
    server.createContext(
        "/",
        exchange -> {
          targetList.add(
              new RecordedRequest(
                  exchange.getRequestMethod(),
                  exchange.getRequestURI().getPath(),
                  exchange.getRequestHeaders().getFirst("Authorization"),
                  ""));
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
    runningServers.add(server);
    return server;
  }

  private ApplicationContextRunner createContextRunner() {
    Class<?> openCliConfigClass;
    try {
      openCliConfigClass = Class.forName(OPENCLI_AUTO_CONFIGURATION_NAME);
    } catch (ClassNotFoundException error) {
      throw new AssertionError(
          "OpenCliAutoConfiguration must be available on the test runtime classpath", error);
    }

    return new ApplicationContextRunner()
        .withUserConfiguration(
            PluginCatalogConfiguration.class,
            RegistryConfiguration.class,
            OutboundHttpConfiguration.class)
        .withConfiguration(AutoConfigurations.of(openCliConfigClass))
        // 隔离组合根提供直连的 selector 依赖，不安装 JVM 全局代理。
        .withBean(
            "systemProxySelector", ProxySelector.class, () -> HttpProxySelector.fixed(null, ""))
        .withBean(
            SystemSettingsSnapshot.class, OpenCliPluginPostgresIntegrationTest::outboundSettings)
        .withBean(
            PluginContextFactory.class,
            () -> new PluginContextFactory(credentialStore, mock(PluginResourceGateway.class)))
        .withBean(PluginConfigurationRepository.class, () -> configurationRepository);
  }

  /** Admin-equivalent outbound settings for local HTTP stubs; no hostname lookup is needed. */
  private static SystemSettingsSnapshot outboundSettings() {
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    SystemSettings settings = mock(SystemSettings.class);
    SystemSettings.BackendNetwork backendNetwork = mock(SystemSettings.BackendNetwork.class);
    when(snapshot.get()).thenReturn(settings);
    when(settings.backendNetwork()).thenReturn(backendNetwork);
    when(backendNetwork.allowedPrivateDestinations()).thenReturn("127.0.0.1");
    return snapshot;
  }

  /** 与生产一致的用户归属写入口。 */
  private PluginConfigurationService configurationService(ApplicationContext context) {
    return configurationService(context.getBean(PluginRegistry.class), context);
  }

  private PluginConfigurationService configurationService(
      PluginRegistry registry, ApplicationContext context) {
    return new PluginConfigurationService(
        registry,
        configurationRepository,
        credentialRepository,
        authAttemptRepository,
        context.getBean(PluginContextFactory.class),
        transactionManager,
        mock(NotificationBus.class));
  }

  private PluginManagementService managementService(
      PluginRegistry registry,
      PluginCatalogRuntime runtime,
      PluginConfigurationService configuration) {
    return new PluginManagementService(
        registry,
        runtime,
        configurationRepository,
        credentialRepository,
        configuration,
        mock(PluginHttpClient.class),
        Clock.systemUTC());
  }

  private record RecordedRequest(String method, String path, String authorization, String body) {}

  @Configuration(proxyBeanMethods = false)
  static class RegistryConfiguration {
    @Bean
    PluginRegistry pluginRegistry(ObjectProvider<Plugin> plugins) {
      return new PluginRegistry(plugins.orderedStream().toList());
    }
  }
}
