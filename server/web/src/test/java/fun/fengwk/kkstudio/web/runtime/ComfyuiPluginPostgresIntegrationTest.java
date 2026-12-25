package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.SmartLifecycle;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenOutput;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenReference;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionResourceStream;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonText;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionWorker;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.ClaimedRun;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.http.PluginController;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.settings.HttpProxySelector;
import fun.fengwk.kkstudio.platform.settings.OutboundHttpConfiguration;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import javax.sql.DataSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * ComfyUI 插件在真实隔离 PostgreSQL 上的 runtime-only 契约与热更新验收。
 *
 * <p>插件只经运行期依赖与反射装配（本类不 import 任何插件实现类）：默认不启用即零贡献；配置切换经唯一写入口落库并在本节点应用，已取得的租用继续用旧实例完成；
 * 插件拒绝的配置不写入；停用后零贡献。本类使用独立隔离库，绝不修改共享 web 库。
 */
@ResourceLock("jvm-proxy-selector")
class ComfyuiPluginPostgresIntegrationTest {

  private static final String COMFYUI = "comfyui";
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

  /** 与前端共用的真实 schema/default HTTP golden：由生产 mapper 产出，测试只比对，绝不在运行期改写资源。 */
  private static final String HTTP_GOLDEN = "fun/fengwk/kkstudio/web/plugin/comfyui-http.json";

  private static final String FUNCTION = "direct-history";
  private static final String ARGUMENT = "text";

  /** 运行期 JAR 上的插件前缀：与其它 runtime-only 测试一致，只拼前缀而不写完整类名。 */
  private static final String PLUGIN_PREFIX = "fun.fengwk.kkstudio.plugin.";

  /** 生产 HTTP mapper 与该 profile 自己的 MVC converter，golden 因此由真实序列化形态产出。 */
  private static final JsonMapper HTTP_MAPPER = StrictHttpJsonMapperTestSupport.get();

  private static final JacksonJsonHttpMessageConverter HTTP_CONVERTER =
      new JacksonJsonHttpMessageConverter(HTTP_MAPPER);

  private static final String AUTO_CONFIGURATION =
      PLUGIN_PREFIX + "comfyui.ComfyuiAutoConfiguration";

  /** 两个可区分的图：注入目标与输出 selector 节点都不同，因此新旧配置的解释必然不同。 */
  private static final String GRAPH_OLD =
      "{\"1\":{\"class_type\":\"PrimitiveString\",\"inputs\":{\"value\":\"\"}},"
          + "\"2\":{\"class_type\":\"SaveVideo\",\"inputs\":{\"filename_prefix\":\"old\",\"video\":[\"9\",0]}}}";

  private static final String GRAPH_NEW =
      "{\"3\":{\"class_type\":\"PrimitiveString\",\"inputs\":{\"value\":\"\"}},"
          + "\"4\":{\"class_type\":\"SaveVideo\",\"inputs\":{\"filename_prefix\":\"new\",\"video\":[\"9\",0]}}}";

  private static final String ARGS_SCHEMA =
      "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{\""
          + ARGUMENT
          + "\":{\"type\":\"string\"}},\"required\":[\""
          + ARGUMENT
          + "\"]}";

  private DataSource dataSource;
  private JdbcClient jdbcClient;
  private PluginConfigurationRepository repository;
  private PluginAuthAttemptRepository authAttemptRepository;
  private HttpServer server;
  private final Map<String, String> saveNodeByPrompt = new LinkedHashMap<>();
  private final PluginCredentialStore credentialStore = mock(PluginCredentialStore.class);
  private final PluginCredentialAccess credentialAccess = mock(PluginCredentialAccess.class);
  private final AtomicInteger promptRejectStatus = new AtomicInteger(0);

  @BeforeEach
  void createIsolatedDatabaseAndStub() throws IOException {
    when(credentialStore.scope(any(UUID.class), any(Plugin.class), any(PluginConfig.class)))
        .thenReturn(credentialAccess);
    dataSource = WebPostgresTestSupport.createIsolatedDatabase();
    jdbcClient = JdbcClient.create(dataSource);
    repository = new PluginConfigurationRepository(jdbcClient);
    authAttemptRepository = new PluginAuthAttemptRepository(jdbcClient);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/prompt", this::handlePrompt);
    server.createContext("/history/", this::handleHistory);
    server.createContext("/view", this::handleView);
    server.start();
  }

  @AfterEach
  void stopStub() {
    server.stop(0);
    verifyNoInteractions(credentialAccess);
  }

  /** 未启用即零贡献：默认修订为 1，读取默认值不会创建用户配置行。 */
  @Test
  void disabledByDefaultContributesNothing() {
    runner()
        .run(
            context -> {
              try (PluginCatalogRuntime.Lease lease = runtime(context).acquire(OWNER_USER_ID)) {
                PluginCatalogSnapshot snapshot = lease.snapshot();
                assertEquals(
                    1L,
                    snapshot.configuredPlugins().stream()
                        .collect(
                            Collectors.toMap(
                                configured -> configured.descriptor().pluginId(),
                                configured -> configured.config().revision()))
                        .get(COMFYUI));
                assertEquals(
                    List.of(COMFYUI),
                    context.getBean(PluginRegistry.class).plugins().stream()
                        .map(plugin -> plugin.descriptor().pluginId())
                        .toList());
                assertTrue(
                    PluginCanvasFunctionCatalog.of(snapshot).functionNames(COMFYUI).isEmpty());
                assertTrue(
                    PluginCanvasFunctionCatalog.of(snapshot).catalog().find(FUNCTION).isEmpty());
              }
              assertTrue(repository.find(OWNER_USER_ID, COMFYUI).isEmpty());
            });
  }

  /** 配置切换后新租用解释新图；切换前取得的租用继续用旧实例完成，重启后按持久配置恢复新图。 */
  @Test
  void graphChangeAppliesToNewLeasesAndSurvivesRestart() {
    runner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = runtime(context);
              PluginConfigurationService configuration = configurationService(context);
              configuration.configure(
                  OWNER_USER_ID,
                  COMFYUI,
                  1L,
                  enabledValues(GRAPH_OLD, "1", "value", "2"),
                  Map.of(),
                  false);

              try (PluginCatalogRuntime.Lease old = runtime.acquire(OWNER_USER_ID)) {
                configuration.configure(
                    OWNER_USER_ID,
                    COMFYUI,
                    2L,
                    enabledValues(GRAPH_NEW, "3", "value", "4"),
                    Map.of(),
                    false);
                try (PluginCatalogRuntime.Lease current = runtime.acquire(OWNER_USER_ID)) {
                  assertEquals(4, executeOnce(current));
                }
                assertEquals(2, executeOnce(old), "a leased instance keeps its configuration");
              }
            });
    runner()
        .run(
            restarted -> {
              try (PluginCatalogRuntime.Lease lease = runtime(restarted).acquire(OWNER_USER_ID)) {
                assertEquals(4, executeOnce(lease));
              }
            });
  }

  /** 插件拒绝的配置在写入前失败，修订与当前目录都不变。 */
  @Test
  void invalidConfigurationIsRejectedBeforeWriting() {
    runner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = runtime(context);
              PluginConfigurationService configuration = configurationService(context);

              assertThrows(
                  DomainException.class,
                  () ->
                      configuration.configure(
                          OWNER_USER_ID,
                          COMFYUI,
                          1L,
                          enabledValues("not-json", "1", "value", "2"),
                          Map.of(),
                          false));

              assertTrue(repository.find(OWNER_USER_ID, COMFYUI).isEmpty());
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertTrue(
                    PluginCanvasFunctionCatalog.of(lease.snapshot()).catalog().list().isEmpty());
              }
            });
  }

  /** 停用后零贡献。 */
  @Test
  void disablingRemovesEveryComfyuiContribution() {
    runner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = runtime(context);
              PluginConfigurationService configuration = configurationService(context);
              configuration.configure(
                  OWNER_USER_ID,
                  COMFYUI,
                  1L,
                  enabledValues(GRAPH_OLD, "1", "value", "2"),
                  Map.of(),
                  false);
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertEquals(2, executeOnce(lease));
              }

              configuration.configure(
                  OWNER_USER_ID, COMFYUI, 2L, disabledValues(), Map.of(), false);
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertTrue(
                    PluginCanvasFunctionCatalog.of(lease.snapshot())
                        .functionNames(COMFYUI)
                        .isEmpty());
                assertTrue(
                    PluginCanvasFunctionCatalog.of(lease.snapshot()).catalog().list().isEmpty());
              }
            });
  }

  /**
   * 真实 ComfyUI schema/default 到 HTTP 的共用 golden：GET /api/me/plugins/comfyui 的响应体必须与已提交资源逐值一致。
   *
   * <p>配置来自用户租用时解析的 schema 默认值，因此 golden 锁定的就是生产派生文本；前端消费同一份资源。
   */
  @Test
  void pluginProjectionMatchesCommittedHttpWireGolden() {
    runner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = runtime(context);
              PluginRegistry registry = context.getBean(PluginRegistry.class);
              PluginManagementService management =
                  new PluginManagementService(
                      registry,
                      () -> runtime,
                      repository,
                      new PluginCredentialRepository(jdbcClient),
                      configurationService(context),
                      context.getBean(PluginHttpClient.class),
                      PluginCanvasFunctionCatalog::functionNames,
                      Clock.systemUTC());

              assertSame(HTTP_MAPPER, HTTP_CONVERTER.getMapper());
              MockMvc mockMvc =
                  MockMvcBuilders.standaloneSetup(new PluginController(management))
                      .setMessageConverters(HTTP_CONVERTER)
                      .build();
              MockHttpServletResponse response =
                  mockMvc
                      .perform(
                          get("/api/me/plugins/" + COMFYUI)
                              .requestAttr(
                                  StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                                  new StudioPrincipal(OWNER_USER_ID, StudioRole.USER)))
                      .andReturn()
                      .getResponse();

              assertEquals(200, response.getStatus());
              String body = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
              assertEquals(
                  JsonValues.readTree(goldenText(HTTP_GOLDEN)),
                  JsonValues.readTree(body),
                  HTTP_GOLDEN + " must match the live HTTP body");
            });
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

  /** 真实 CanvasFunctionWorker + ComfyUI 适配器：/prompt 4xx 证明未创建，Run 以公开固定原因 FAILED。 */
  @Test
  void prompt4xxFailsRunWithPublicNotCreatedReason() {
    promptRejectStatus.set(400);
    runner()
        .withUserConfiguration(
            OpenCliPluginPostgresIntegrationTest.SeedanceRecoveryRuntimeConfiguration.class)
        .withBean(JdbcClient.class, () -> jdbcClient)
        .withBean(
            PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
        .withBean(NotificationBus.class, () -> mock(NotificationBus.class))
        .run(
            context -> {
              context.getBean("canvasFunctionDispatcherLifecycle", SmartLifecycle.class).stop();
              context
                  .getBean("canvasFunctionDrainExecutor", ExecutorService.class)
                  .submit(() -> {})
                  .get(10, TimeUnit.SECONDS);
              PluginCatalogRuntime runtime = runtime(context);
              configurationService(context)
                  .configure(
                      OWNER_USER_ID,
                      COMFYUI,
                      1L,
                      enabledValues(GRAPH_OLD, "1", "value", "2"),
                      Map.of(),
                      false);
              CanvasFunctionVersion version;
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                CanvasFunctionDefinition definition =
                    PluginCanvasFunctionCatalog.of(lease.snapshot())
                        .catalog()
                        .find(FUNCTION)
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
              UUID canvasId = UUID.randomUUID();
              UUID nodeId = UUID.randomUUID();
              UUID requestId = UUID.randomUUID();
              canvasStore.addDocument(canvasId, "ComfyUI not created");
              canvasStore.addNode(
                  new NodeRecord(
                      nodeId,
                      canvasId,
                      "video",
                      new CanvasTransform(0, 0, 100, 100),
                      null,
                      new CanvasFunction(
                          FUNCTION, new JsonObject(Map.of(ARGUMENT, new JsonText("injected"))))));
              transactions.start(
                  canvasId,
                  nodeId,
                  requestId.toString(),
                  version,
                  new StudioPrincipal(OWNER_USER_ID, StudioRole.USER));
              ClaimedRun claim =
                  workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
              context.getBean(CanvasFunctionWorker.class).run(claim);

              CanvasFunctionRun terminal = runs.findByNodeId(nodeId).orElseThrow();
              assertEquals(CanvasFunctionRunStatus.FAILED, terminal.status());
              assertEquals("ComfyUI generation was not created: HTTP_400", terminal.error());
              assertTrue(saveNodeByPrompt.isEmpty());
            });
  }

  // ---------------------------------------------------------------- 运行期装配

  /** 真实启动链路：只加载运行期 JAR 上的 ComfyUI 自动配置，绝不 import 插件实现。 */
  private ApplicationContextRunner runner() {
    return new ApplicationContextRunner()
        .withUserConfiguration(
            PluginCatalogConfiguration.class,
            RegistryConfiguration.class,
            OutboundHttpConfiguration.class)
        .withConfiguration(AutoConfigurations.of(autoConfiguration()))
        .withBean(
            PluginContextFactory.class,
            () ->
                new PluginContextFactory(
                    credentialStore,
                    mock(PluginResourceGateway.class),
                    () -> mock(PluginPromptTasks.class),
                    mock(PluginPromptResources.class)))
        .withBean(
            "systemProxySelector", ProxySelector.class, () -> HttpProxySelector.fixed(null, ""))
        .withBean(
            SystemSettingsSnapshot.class, ComfyuiPluginPostgresIntegrationTest::outboundSettings)
        .withBean(PluginConfigurationRepository.class, () -> repository);
  }

  /** Admin-equivalent outbound settings for the local HTTP stub; no hostname lookup is needed. */
  private static SystemSettingsSnapshot outboundSettings() {
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    SystemSettings settings = mock(SystemSettings.class);
    SystemSettings.BackendNetwork backendNetwork = mock(SystemSettings.BackendNetwork.class);
    when(snapshot.get()).thenReturn(settings);
    when(settings.backendNetwork()).thenReturn(backendNetwork);
    when(backendNetwork.allowedPrivateDestinations()).thenReturn("127.0.0.1");
    return snapshot;
  }

  private static PluginCatalogRuntime runtime(ApplicationContext context) {
    return context.getBean(PluginCatalogRuntime.class);
  }

  /** 与生产一致的用户归属写入口。 */
  private PluginConfigurationService configurationService(ApplicationContext context) {
    PluginRegistry registry = context.getBean(PluginRegistry.class);
    return new PluginConfigurationService(
        registry,
        repository,
        new PluginCredentialRepository(jdbcClient),
        authAttemptRepository,
        context.getBean(PluginContextFactory.class),
        new PluginAgentDependencies(registry, repository, mock(AgentRepository.class)),
        new DataSourceTransactionManager(dataSource),
        mock(NotificationBus.class));
  }

  private static Class<?> autoConfiguration() {
    try {
      return Class.forName(AUTO_CONFIGURATION);
    } catch (ClassNotFoundException error) {
      throw new AssertionError(
          "the ComfyUI plugin must be on the web test runtime classpath", error);
    }
  }

  private PluginRegistry registry(ConfigurableApplicationContext context) {
    return context.getBean(PluginRegistry.class);
  }

  /**
   * 通过真实 runtime 目录取 adapter，跑一次真实 submit + history + materialize，返回物化字节的唯一值。
   *
   * <p>桩 ComfyUI 按提交图里唯一的 SaveVideo 节点回输出，因此返回值就等于该配置定义侧 selector 的目标节点 id。
   */
  private int executeOnce(PluginCatalogRuntime.Lease lease) {
    CanvasFunctionCatalog.RegisteredFunction registered =
        PluginCanvasFunctionCatalog.of(lease.snapshot()).catalog().find(FUNCTION).orElseThrow();
    CanvasFunctionDefinition definition = registered.function();
    CanvasFunctionAdapter adapter = registered.adapter();

    Map<String, CanvasJson> args = new LinkedHashMap<>();
    args.put(ARGUMENT, new JsonText("injected"));
    RecordingContext context = new RecordingContext();
    CanvasFunctionFrozenRun fresh =
        new CanvasFunctionFrozenRun(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "comfyui-node",
            UUID.randomUUID(),
            new CanvasFunctionBinding(definition),
            new JsonObject(args),
            List.of(),
            List.of(
                new CanvasFunctionFrozenOutput(
                    UUID.randomUUID(), 0, CanvasResourceKind.VIDEO, "video")),
            CanvasFunctionSubmitState.PENDING,
            "QUEUED",
            Map.of());
    Map<String, Object> submitted = adapter.prepare(context, fresh).orElseThrow().submit();
    adapter.execute(
        context,
        new CanvasFunctionFrozenRun(
            fresh.canvasId(),
            fresh.spaceId(),
            fresh.nodeId(),
            fresh.nodeName(),
            fresh.requestId(),
            fresh.binding(),
            fresh.args(),
            fresh.manifest(),
            fresh.outputs(),
            CanvasFunctionSubmitState.SUBMITTED,
            "SUBMITTED",
            submitted));
    assertEquals(1, context.materialized.size());
    return context.materialized.get(0);
  }

  // ---------------------------------------------------------------- 配置提交

  private String serverUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** 停用修订：以插件自己的 schema 默认值为基线，只改 baseUrl 与启用位。 */
  private String disabledValues() {
    ObjectNode defaults = (ObjectNode) JsonValues.readTree(schemaDefaults());
    defaults.put("baseUrl", serverUrl());
    defaults.put("enabled", false);
    return JsonValues.write(defaults);
  }

  /** 启用一个真实可执行的 DIRECT 工作流：参数绑定、0 引用策略与单一 selector 都由配置声明。 */
  private String enabledValues(String graph, String nodeId, String input, String selectorNode) {
    ObjectNode values = (ObjectNode) JsonValues.readTree(schemaDefaults());
    values.put("enabled", true);
    values.put("baseUrl", serverUrl());
    ArrayNode workflows = values.putArray("workflows");
    ObjectNode workflow = workflows.addObject();
    workflow.put("id", FUNCTION);
    workflow.put("description", "direct history workflow");
    workflow.put("strategy", "DIRECT");
    workflow.put("workflowJson", graph);
    workflow.put("argsSchemaJson", ARGS_SCHEMA);
    ObjectNode binding = workflow.putArray("parameterBindings").addObject();
    binding.put("argument", ARGUMENT);
    binding.put("nodeId", nodeId);
    binding.put("input", input);
    workflow.putArray("mediaBindings");
    ObjectNode output = workflow.putArray("outputs").addObject();
    output.put("kind", "VIDEO");
    output.put("nodeId", selectorNode);
    output.put("field", "videos");
    output.put("index", 0);
    ObjectNode policy = workflow.putObject("referencePolicy");
    policy.putArray("allowedKinds").add("IMAGE");
    policy.put("maxCount", 0);
    ObjectNode byKind = policy.putArray("maxCountByKind").addObject();
    byKind.put("kind", "IMAGE");
    byKind.put("maxCount", 0);
    return JsonValues.write(values);
  }

  /** 插件 schema 默认值经运行期反射取得：web 不 compile import 插件实现。 */
  private String schemaDefaults() {
    try {
      Class<?> pluginClass = Class.forName(PLUGIN_PREFIX + "comfyui.ComfyuiPlugin");
      PluginConfigSchema schema =
          (PluginConfigSchema) pluginClass.getField("CONFIGURATION_SCHEMA").get(null);
      return schema.defaultsJson();
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(
          "the ComfyUI plugin must be on the web test runtime classpath", error);
    }
  }

  // ---------------------------------------------------------------- 桩 ComfyUI

  private void handlePrompt(HttpExchange exchange) throws IOException {
    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    if (promptRejectStatus.get() > 0) {
      byte[] response = "{\"error\":\"rejected\"}".getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(promptRejectStatus.get(), response.length);
      try (var out = exchange.getResponseBody()) {
        out.write(response);
      }
      return;
    }
    String promptId = "p" + saveNodeByPrompt.size();
    saveNodeByPrompt.put(promptId, saveNode(body));
    respond(exchange, "{\"prompt_id\":\"" + promptId + "\",\"node_errors\":{}}");
  }

  private void handleHistory(HttpExchange exchange) throws IOException {
    String promptId = exchange.getRequestURI().getPath().substring("/history/".length());
    String saveNode = saveNodeByPrompt.get(promptId);
    if (saveNode == null) {
      respond(exchange, "{}");
      return;
    }
    respond(
        exchange,
        "{\""
            + promptId
            + "\":{\"status\":{\"status_str\":\"success\",\"completed\":true},\"outputs\":{\""
            + saveNode
            + "\":{\"videos\":[{\"filename\":\"node-"
            + saveNode
            + ".mp4\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}");
  }

  private void handleView(HttpExchange exchange) throws IOException {
    String filename = "";
    for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
      if (pair.startsWith("filename=")) {
        filename = pair.substring("filename=".length());
      }
    }
    // 桩文件名形如 node-<nodeId>.mp4：显式去掉前缀与后缀，绝不靠"删掉非数字"（.mp4 自带数字）。
    String nodeId = filename.substring("node-".length(), filename.length() - ".mp4".length());
    byte[] content = new byte[] {(byte) Integer.parseInt(nodeId)};
    exchange.getResponseHeaders().add("Content-Type", "video/mp4");
    exchange.sendResponseHeaders(200, content.length);
    try (var out = exchange.getResponseBody()) {
      out.write(content);
    }
  }

  /** 提交图里唯一的 SaveVideo 节点：桩输出因此总能匹配定义侧 selector 的目标节点。 */
  private static String saveNode(String body) {
    JsonNode prompt = JsonValues.readTree(body).get("prompt");
    for (String nodeId : prompt.propertyNames()) {
      if ("SaveVideo".equals(prompt.get(nodeId).path("class_type").asText())) {
        return nodeId;
      }
    }
    throw new IllegalArgumentException("submitted graph declares no SaveVideo node");
  }

  private void respond(HttpExchange exchange, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    try (var out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  /** 冻结 run 的宿主上下文：只记录物化结果。 */
  private static final class RecordingContext implements CanvasFunctionExecutionContext {

    private final List<Integer> materialized = new ArrayList<>();

    @Override
    public void checkpoint(String stage, Map<String, Object> adapterState) {}

    @Override
    public boolean isRunning() {
      return true;
    }

    @Override
    public CanvasFunctionResourceStream openOriginal(CanvasFunctionFrozenReference reference) {
      return new CanvasFunctionResourceStream(new ByteArrayInputStream(new byte[0]), 0L, () -> {});
    }

    @Override
    public UUID materializeOutput(CanvasFunctionFrozenOutput output, InputStream content) {
      try {
        materialized.add((int) content.readAllBytes()[0]);
      } catch (IOException error) {
        throw new IllegalStateException(error);
      }
      return output.resourceId();
    }

    @Override
    public UUID materializeTextOutput(CanvasFunctionFrozenOutput output, String text) {
      throw new UnsupportedOperationException("ComfyUI outputs are media slots");
    }
  }

  /** 测试自有注册表：只登记运行期 classpath 上真实存在的 Plugin。 */
  @Configuration
  static class RegistryConfiguration {

    @Bean
    PluginRegistry pluginRegistry(ObjectProvider<Plugin> plugins) {
      return new PluginRegistry(plugins.orderedStream().toList());
    }
  }
}
