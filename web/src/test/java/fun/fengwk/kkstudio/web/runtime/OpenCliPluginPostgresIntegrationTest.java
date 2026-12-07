package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshotFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenOutput;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionOutputSpec;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonText;
import fun.fengwk.kkstudio.canvas.infra.CanvasInfraAutoConfiguration;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionWorker;
import fun.fengwk.kkstudio.canvas.infra.function.ClaimedRun;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobReleaser;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheckResult.Authentication;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheckResult.Reachability;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginDTO;
import fun.fengwk.kkstudio.platform.pluginhost.http.PluginController;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 真实隔离 PostgreSQL 与真实 HTTP 上 OpenCLI 插件的凭据与生命周期集成测试。
 *
 * <p>验证：启动只写入默认配置；保存的密钥以 Bearer 出网；轮换密钥后已租用的旧实例也立即使用新密钥（凭据每次调用现读）；目标地址变化而未重新录入密钥、或 撤销密钥后，新旧实例都在出网前
 * fail closed；连接检查只对本节点已应用的修订执行；真实管理服务到 HTTP 的响应体与共用 golden 一致；私有身份是受保护秘密，单独存在时不显示 CONNECTED。
 */
class OpenCliPluginPostgresIntegrationTest {

  private static final String PLUGIN_ID = "opencli";
  private static final String GPT_IMAGE_FUNCTION = "gpt-image-2";
  private static final String OPENCLI_PACKAGE_PREFIX = "fun.fengwk.kkstudio.plugin.";
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(OWNER_USER_ID, "function-test", StudioRole.USER);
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
  private final CanvasFunctionExecutionContext execContext =
      mock(CanvasFunctionExecutionContext.class);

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
    when(execContext.isRunning()).thenReturn(true);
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
                CanvasFunctionCatalog catalog =
                    PluginCanvasFunctionCatalog.of(lease.snapshot()).catalog();
                assertEquals(
                    5, catalog.list().size(), "opencli must contribute 5 canvas functions");
                assertEquals(1L, lease.snapshot().revisions().get(PLUGIN_ID));
                for (CanvasFunctionCatalog.RegisteredFunction fn : catalog.list()) {
                  assertFalse(fn.enabled(), "functions must be disabled by default");
                  assertNotNull(fn.unavailableReason());
                }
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
                  Map.of("apiKey", SecretUpdate.set("key-1")),
                  false);

              assertEquals(
                  PluginCredentialStatus.CONNECTED,
                  credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).orElseThrow().status());
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                CanvasFunctionCatalog.RegisteredFunction registered =
                    PluginCanvasFunctionCatalog.of(lease.snapshot())
                        .catalog()
                        .find(GPT_IMAGE_FUNCTION)
                        .orElseThrow();
                assertTrue(registered.enabled());
                submit(registered.adapter(), "generate portrait");
              }
              assertEquals(1, requests.size());
              assertEquals("POST", requests.get(0).method());
              assertEquals("/api/opencli/execute", requests.get(0).path());
              assertEquals("Bearer key-1", requests.get(0).authorization());
            });
  }

  /** 轮换密钥后，旧租约继续使用旧密钥，新租约使用新密钥。 */
  @Test
  void rotatedKeyRemainsScopedToItsLeaseGeneration() throws IOException {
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
                  Map.of("apiKey", SecretUpdate.set("key-1")),
                  false);

              try (PluginCatalogRuntime.Lease oldLease = runtime.acquire(OWNER_USER_ID)) {
                CanvasFunctionAdapter oldAdapter = adapter(oldLease);
                configuration.configure(
                    OWNER_USER_ID,
                    PLUGIN_ID,
                    2L,
                    values,
                    Map.of("apiKey", SecretUpdate.set("key-2")),
                    false);

                submit(oldAdapter, "leased instance");
                try (PluginCatalogRuntime.Lease newLease = runtime.acquire(OWNER_USER_ID)) {
                  submit(adapter(newLease), "fresh instance");
                }
              }
              assertEquals(
                  List.of("Bearer key-1", "Bearer key-2"),
                  requests.stream().map(RecordedRequest::authorization).toList());
            });
  }

  /** 目标变化且未重新录入密钥时，旧租约可用原目标和密钥；新租约在出网前 fail closed。 */
  @Test
  void endpointChangeWithoutNewKeyKeepsTheOldLeaseAndFencesTheNewOne() throws IOException {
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
                  Map.of("apiKey", SecretUpdate.set("key-1")),
                  false);

              try (PluginCatalogRuntime.Lease oldLease = runtime.acquire(OWNER_USER_ID)) {
                CanvasFunctionAdapter oldAdapter = adapter(oldLease);
                configuration.configure(OWNER_USER_ID, PLUGIN_ID, 2L, moved, Map.of(), true);

                assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
                submit(oldAdapter, "old target after configuration change");
                assertEquals(1, oldRequests.size());
                assertEquals("Bearer key-1", oldRequests.getFirst().authorization());
                assertEquals("/api/opencli/execute", oldRequests.getFirst().path());
                try (PluginCatalogRuntime.Lease newLease = runtime.acquire(OWNER_USER_ID)) {
                  CanvasFunctionAdapter newAdapter = adapter(newLease);
                  assertThrows(
                      CanvasFunctionUnknownException.class,
                      () -> submit(newAdapter, "new target without key"));
                }
              }
              assertTrue(newRequests.isEmpty(), "the moved target must receive no request");
            });
  }

  /** 旧租约保持旧目标与旧密钥；新租约只处理新工作，不接管旧 checkpoint。 */
  @Test
  void endpointChangeWithReplacementKeyFencesOldLeaseAndConnectionCheck() throws IOException {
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
                  Map.of("apiKey", SecretUpdate.set("key-1")),
                  false);
              try (var oldLease = runtime.acquire(OWNER_USER_ID)) {
                var oldAdapter = adapter(oldLease);
                var initial = createTestRun(oldAdapter.functions().getFirst(), "original job");
                oldAdapter.submit(execContext, initial);
                ArgumentCaptor<Map<String, Object>> checkpoint = ArgumentCaptor.captor();
                verify(execContext).checkpoint(eq("GPT_IMAGE_POLLING"), checkpoint.capture());
                assertEquals(1, oldRequests.size());
                assertEquals("Bearer key-1", oldRequests.getFirst().authorization());
                var submitted =
                    new CanvasFunctionFrozenRun(
                        initial.canvasId(),
                        initial.spaceId(),
                        initial.nodeId(),
                        initial.nodeName(),
                        initial.requestId(),
                        initial.binding(),
                        initial.args(),
                        initial.manifest(),
                        initial.outputs(),
                        CanvasFunctionSubmitState.SUBMITTED,
                        "GPT_IMAGE_POLLING",
                        checkpoint.getValue());
                var oldCheck =
                    oldLease
                        .snapshot()
                        .configuredPlugins()
                        .getFirst()
                        .instance()
                        .connectionCheck()
                        .orElseThrow();
                configuration.configure(
                    OWNER_USER_ID,
                    PLUGIN_ID,
                    2L,
                    after,
                    Map.of("apiKey", SecretUpdate.set("key-2")),
                    true);

                var oldCheckResult = oldCheck.check();
                assertEquals(Reachability.REACHABLE, oldCheckResult.reachability());
                assertEquals(Authentication.ACCEPTED, oldCheckResult.authentication());
                assertEquals("GET", oldRequests.get(1).method());
                assertEquals("/api/resources/dates", oldRequests.get(1).path());
                assertEquals("Bearer key-1", oldRequests.get(1).authorization());

                try (var newLease = runtime.acquire(OWNER_USER_ID)) {
                  var currentAdapter = adapter(newLease);
                  assertThrows(
                      CanvasFunctionUnknownException.class,
                      () -> currentAdapter.execute(execContext, submitted));
                  currentAdapter.cancel(submitted);
                  assertTrue(
                      newRequests.isEmpty(),
                      "the new endpoint must not receive the old checkpoint");
                  submit(currentAdapter, "current instance");
                }
                assertEquals(
                    List.of("Bearer key-1", "Bearer key-1"),
                    oldRequests.stream().map(RecordedRequest::authorization).toList());
                assertEquals(
                    List.of("Bearer key-2"),
                    newRequests.stream().map(RecordedRequest::authorization).toList());
              }
            });
  }

  /** 清除密钥后旧租约保留旧凭据，新租约在出网前 fail closed。 */
  @Test
  void clearedKeyRemainsAvailableOnlyToTheOldLease() throws IOException {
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
                  Map.of("apiKey", SecretUpdate.set("key-1")),
                  false);

              try (PluginCatalogRuntime.Lease oldLease = runtime.acquire(OWNER_USER_ID)) {
                CanvasFunctionAdapter oldAdapter = adapter(oldLease);
                submit(oldAdapter, "before clear");
                configuration.configure(
                    OWNER_USER_ID,
                    PLUGIN_ID,
                    2L,
                    values,
                    Map.of("apiKey", SecretUpdate.clear()),
                    false);

                assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
                submit(oldAdapter, "after clear in old lease");
                try (PluginCatalogRuntime.Lease newLease = runtime.acquire(OWNER_USER_ID)) {
                  CanvasFunctionAdapter newAdapter = adapter(newLease);
                  assertThrows(
                      CanvasFunctionUnknownException.class, () -> submit(newAdapter, "fresh"));
                }
              }
              assertEquals(2, requests.size(), "only old-lease requests reach the Hub");
              assertEquals(
                  List.of("Bearer key-1", "Bearer key-1"),
                  requests.stream().map(RecordedRequest::authorization).toList());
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
                  Map.of("apiKey", SecretUpdate.set("check-key")),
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
   * <p>配置只给出 baseUrl 与 seedance.workspaceId，其余取值由真实 schema 补齐，因此 golden 锁定的就是生产派生文本；前端直接消费同一份资源。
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
                  "{\"baseUrl\":\"http://127.0.0.1:8080\","
                      + "\"seedance\":{\"workspaceId\":\"workspace-main\"}}",
                  Map.of(
                      "apiKey", SecretUpdate.set(HTTP_GOLDEN_API_KEY),
                      "instanceId", SecretUpdate.set(HTTP_GOLDEN_INSTANCE_ID)),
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
   * 私有身份与认证密钥同为受保护秘密：只有 instanceId 时不得显示 CONNECTED，取值不进入普通配置与投影；执行请求从同一次凭据读取两者；只撤销认证密钥后回到
   * NOT_CONNECTED 且出网前 fail closed。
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
                  Map.of("instanceId", SecretUpdate.set(privateIdentity)),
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
                  Map.of("apiKey", SecretUpdate.set("key-1")),
                  false);
              assertEquals(
                  PluginCredentialStatus.CONNECTED,
                  management.getPlugin(OWNER_USER_ID, PLUGIN_ID).getStatus());
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                submit(adapter(lease), "generate portrait");
              }
              assertEquals(1, requests.size());
              assertEquals("Bearer key-1", requests.get(0).authorization());
              assertTrue(
                  requests.get(0).body().contains("\"instanceId\":\"" + privateIdentity + "\""));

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
                CanvasFunctionAdapter adapter = adapter(lease);
                assertThrows(
                    CanvasFunctionUnknownException.class, () -> submit(adapter, "no api key"));
              }
              assertEquals(1, requests.size(), "no request may reach the Hub without an api key");
            });
  }

  /** Runtime 生成的 SUBMITTED 恢复计划只能让真实 Seedance 适配器查询原任务。 */
  @Test
  void resumesSeedanceFromPersistedSubmissionWithoutResubmitting() throws IOException {
    String functionName = "seedance2.0";
    String executionId = "seedance-original-submission";
    String assetId = "0123456789abcdef";
    List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    HttpServer server = createSeedanceRecoveryServer(requests, executionId, assetId);
    String hubOrigin = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    String values =
        """
        {"enabled":true,"baseUrl":"%s","seedance":{"enabled":true,
         "workspaceId":"test-workspace","statusPollIntervalMillis":1}}
        """
            .formatted(hubOrigin);

    createContextRunner()
        .withUserConfiguration(SeedanceRecoveryRuntimeConfiguration.class)
        .withBean(JdbcClient.class, () -> JdbcClient.create(dataSource))
        .withBean(PlatformTransactionManager.class, () -> transactionManager)
        .withBean(NotificationBus.class, () -> mock(NotificationBus.class))
        .run(
            context -> {
              // 空队列先停后台调度，并等启动时可能在途的 claim 退出，再写入任何 Run。
              context.getBean("canvasFunctionDispatcherLifecycle", SmartLifecycle.class).stop();
              context
                  .getBean("canvasFunctionDrainExecutor", ExecutorService.class)
                  .submit(() -> {})
                  .get(10, TimeUnit.SECONDS);
              PluginCatalogRuntime catalogRuntime = context.getBean(PluginCatalogRuntime.class);
              configurationService(context)
                  .configure(
                      OWNER_USER_ID,
                      PLUGIN_ID,
                      1L,
                      values,
                      Map.of("apiKey", SecretUpdate.set("key-1")),
                      false);
              CanvasFunctionVersion version;
              try (PluginCatalogRuntime.Lease lease = catalogRuntime.acquire(OWNER_USER_ID)) {
                CanvasFunctionDefinition definition =
                    PluginCanvasFunctionCatalog.of(lease.snapshot())
                        .catalog()
                        .find(functionName)
                        .orElseThrow()
                        .function();
                version =
                    new CanvasFunctionVersion(
                        CanvasFunctionCatalog.definitionFingerprint(definition));
              }

              PostgresqlCanvasStore canvasStore = context.getBean(PostgresqlCanvasStore.class);
              PostgresqlCanvasFunctionRunRepository runs =
                  context.getBean(PostgresqlCanvasFunctionRunRepository.class);
              CanvasFunctionRunTransactions transactions =
                  context.getBean(CanvasFunctionRunTransactions.class);
              CanvasFunctionWorkStore workStore = context.getBean(CanvasFunctionWorkStore.class);
              CanvasFunctionRunStateCodec codec =
                  context.getBean(CanvasFunctionRunStateCodec.class);
              UUID canvasId = UUID.randomUUID();
              UUID nodeId = UUID.randomUUID();
              UUID requestId = UUID.randomUUID();
              Duration leaseDuration = Duration.ofSeconds(30);
              canvasStore.addDocument(canvasId, "Seedance recovery");
              canvasStore.addNode(
                  new NodeRecord(
                      nodeId,
                      canvasId,
                      "video",
                      new CanvasTransform(0, 0, 100, 100),
                      null,
                      new CanvasFunction(
                          functionName,
                          new JsonObject(Map.of("prompt", new JsonText("test video"))))));
              transactions.start(canvasId, nodeId, requestId.toString(), version, PRINCIPAL);
              ClaimedRun original =
                  workStore.claimNext(leaseDuration, UUID.randomUUID()).orElseThrow();
              // 只持久化旧提交的执行 ID，未确认的提交由生产 RESUME 推进为 SUBMITTED。
              transactions.beginSubmit(
                  codec.decode(original.run().stateJson()), original.leaseToken());
              transactions.checkpoint(
                  canvasId,
                  nodeId,
                  requestId,
                  original.leaseToken(),
                  "SEEDANCE_SUBMISSION_POLLING",
                  Map.of("hubOrigin", hubOrigin, "executionId", executionId));
              assertTrue(
                  transactions.markUnknown(
                      nodeId, requestId, original.leaseToken(), "Submission outcome unknown"));
              assertEquals(
                  CanvasFunctionRunStatus.UNKNOWN,
                  runs.findByNodeId(nodeId).orElseThrow().status());

              transactions.resolve(
                  canvasId,
                  nodeId,
                  requestId.toString(),
                  CanvasFunctionUnknownResolution.RESUME,
                  "Verified original execution ID",
                  PRINCIPAL);
              ClaimedRun resumed =
                  workStore.claimNext(leaseDuration, UUID.randomUUID()).orElseThrow();
              assertEquals(requestId, resumed.requestId());
              CanvasFunctionFrozenRun frozen = codec.decode(resumed.run().stateJson());
              assertEquals(SeedanceRecoveryRuntimeConfiguration.SPACE_ID, frozen.spaceId());
              assertEquals(CanvasFunctionSubmitState.SUBMITTED, frozen.submitState());
              assertEquals("SUBMITTED", frozen.stage());
              assertEquals(executionId, frozen.adapterState().get("executionId"));
              context.getBean(CanvasFunctionWorker.class).run(resumed);

              assertEquals(
                  List.of("GET /api/executions/" + executionId, "POST /api/opencli/execute"),
                  requests.stream()
                      .map(request -> request.method() + " " + request.path())
                      .toList());
              assertTrue(
                  isSeedanceStatusRequest(requests.get(1).body(), assetId),
                  () ->
                      "Expected only status for the recovered asset, got "
                          + requests.get(1).body());
              CanvasFunctionRun terminal = runs.findByNodeId(nodeId).orElseThrow();
              assertEquals(CanvasFunctionRunStatus.FAILED, terminal.status());
              assertEquals(
                  assetId, codec.decode(terminal.stateJson()).adapterState().get("assetId"));
            });
  }

  private HttpServer createSeedanceRecoveryServer(
      List<RecordedRequest> requests, String executionId, String assetId) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          // 根 handler 记录所有请求（包括上传和重提），只允许按序查原执行及其返回的资产。
          try (exchange) {
            String body =
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            RecordedRequest request =
                new RecordedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    body);
            requests.add(request);
            String responseId;
            String stdout;
            if (requests.size() == 1
                && "GET".equals(request.method())
                && ("/api/executions/" + executionId).equals(request.path())) {
              responseId = executionId;
              stdout =
                  "{\"status\":\"submitted\",\"submitted\":true,\"assetId\":\"" + assetId + "\"}";
            } else if (requests.size() == 2
                && "POST".equals(request.method())
                && "/api/opencli/execute".equals(request.path())
                && isSeedanceStatusRequest(body, assetId)) {
              responseId = "seedance-status-query";
              stdout = "{\"status\":\"cancelled\"}";
            } else {
              exchange.sendResponseHeaders(400, -1);
              return;
            }
            byte[] response =
                """
            {"status":200,"code":"OK","success":true,"data":{"id":"%s","status":"SUCCEEDED",
             "stdoutTruncated":false,"stderrTruncated":false,"stdout":%s,"resources":[]}}
            """
                    .formatted(responseId, HTTP_MAPPER.writeValueAsString(stdout))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
          }
        });
    server.start();
    runningServers.add(server);
    return server;
  }

  private static boolean isSeedanceStatusRequest(String body, String assetId) {
    JsonNode args = HTTP_MAPPER.readTree(body).path("argv");
    if (!args.isArray()) {
      return false;
    }
    List<String> argv = args.valueStream().map(JsonNode::asString).toList();
    int searchKey = argv.indexOf("--search_key");
    return searchKey >= 2
        && searchKey == argv.lastIndexOf("--search_key")
        && searchKey + 1 < argv.size()
        && argv.subList(0, 2).equals(List.of("jimeng-agent", "status"))
        && assetId.equals(argv.get(searchKey + 1))
        && argv.stream().noneMatch(arg -> arg.equals("--submit") || arg.startsWith("--submit="));
  }

  private static String enabledValues(HttpServer server) {
    return "{\"enabled\":true,\"baseUrl\":\"http://127.0.0.1:"
        + server.getAddress().getPort()
        + "\",\"gptImage2\":{\"paidEnabled\":true}}";
  }

  private static CanvasFunctionAdapter adapter(PluginCatalogRuntime.Lease lease) {
    return PluginCanvasFunctionCatalog.of(lease.snapshot())
        .catalog()
        .find(GPT_IMAGE_FUNCTION)
        .orElseThrow()
        .adapter();
  }

  private void submit(CanvasFunctionAdapter adapter, String prompt) {
    adapter.submit(execContext, createTestRun(adapter.functions().get(0), prompt));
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
    server.createContext(
        "/api/opencli/execute",
        exchange -> {
          String auth = exchange.getRequestHeaders().getFirst("Authorization");
          String body =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          targetList.add(
              new RecordedRequest(
                  exchange.getRequestMethod(), exchange.getRequestURI().getPath(), auth, body));
          byte[] response =
              ("{\"status\":200,\"code\":\"OK\",\"success\":true,\"data\":{"
                      + "\"id\":\"exec-"
                      + UUID.randomUUID()
                      + "\","
                      + "\"status\":\"SUCCEEDED\","
                      + "\"stdoutTruncated\":false,"
                      + "\"stderrTruncated\":false,"
                      + "\"stdout\":\"ok\","
                      + "\"resources\":[]}}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, response.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(response);
          }
        });
    server.createContext(
        "/api/executions/",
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
            () -> new PluginContextFactory(credentialStore, () -> null, () -> null, () -> null))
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
        Clock.systemUTC(),
        context.getBean(PluginContextFactory.class),
        new PluginAgentDependencies(registry, configurationRepository, mock(AgentRepository.class)),
        transactionManager,
        mock(NotificationBus.class));
  }

  private PluginManagementService managementService(
      PluginRegistry registry,
      PluginCatalogRuntime runtime,
      PluginConfigurationService configuration) {
    return new PluginManagementService(
        registry,
        () -> runtime,
        configurationRepository,
        credentialRepository,
        configuration,
        PluginCanvasFunctionCatalog::functionNames,
        Clock.systemUTC());
  }

  private static CanvasFunctionFrozenRun createTestRun(
      CanvasFunctionDefinition definition, String prompt) {
    CanvasFunctionOutputSpec spec = definition.outputs().get(0);
    CanvasFunctionFrozenOutput output =
        new CanvasFunctionFrozenOutput(
            UUID.randomUUID(), 0, spec.kind(), spec.resolveName("output"));
    JsonObject args = new JsonObject(Map.of("prompt", new JsonText(prompt)));
    return new CanvasFunctionFrozenRun(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "output",
        UUID.randomUUID(),
        new CanvasFunctionBinding(definition),
        args,
        List.of(),
        List.of(output),
        CanvasFunctionSubmitState.PENDING,
        "INITIAL",
        Map.of());
  }

  private record RecordedRequest(String method, String path, String authorization, String body) {}

  /** 使用真实 Canvas Infra；宿主只提供公共依赖和不访问对象存储的替身。 */
  @TestConfiguration(proxyBeanMethods = false)
  @EnableTransactionManagement
  @Import(CanvasInfraAutoConfiguration.class)
  static class SeedanceRecoveryRuntimeConfiguration {
    private static final UUID SPACE_ID = UUID.randomUUID();

    @Bean
    ContextSnapshotFactory contextSnapshotFactory() {
      return ContextSnapshotFactory.builder()
          .contextRegistry(new ContextRegistry())
          .clearMissing(true)
          .build();
    }

    @Bean
    ChatSpaceAccess chatSpaceAccess() {
      ChatSpaceAccess access = mock(ChatSpaceAccess.class);
      Placement placement = new Placement(SPACE_ID, null, null);
      when(access.visiblePlacement(eq(OWNER_USER_ID), any(), any()))
          .thenReturn(Optional.of(placement));
      when(access.lockVisiblePlacement(eq(OWNER_USER_ID), any(), any())).thenReturn(placement);
      return access;
    }

    @Bean
    Clock clock() {
      return Clock.systemUTC();
    }

    @Bean
    CanvasBlobReleaser canvasBlobReleaser() {
      return mock(CanvasBlobReleaser.class);
    }

    @Bean
    PlatformCanvasFunctionBlobAccess canvasFunctionBlobAccess() {
      return mock(PlatformCanvasFunctionBlobAccess.class);
    }

    @Bean
    CanvasBlobResourceMaterializer canvasBlobResourceMaterializer() {
      return mock(CanvasBlobResourceMaterializer.class);
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class RegistryConfiguration {
    @Bean
    PluginRegistry pluginRegistry(ObjectProvider<Plugin> plugins) {
      return new PluginRegistry(plugins.orderedStream().toList());
    }
  }
}
