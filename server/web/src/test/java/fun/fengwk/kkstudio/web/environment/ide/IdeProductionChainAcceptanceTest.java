package fun.fengwk.kkstudio.web.environment.ide;

import static org.eclipse.jetty.server.Request.getRemoteAddr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jetty.JettyServerCustomizer;
import org.springframework.boot.jetty.JettyWebServer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;
import fun.fengwk.kkstudio.web.storage.StorageUploadTestSupport;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import javax.crypto.KeyAgreement;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 生产链路验收：真实 Server ↔ 生产 Daemon ↔ 已构建的受管 code-server。
 *
 * <p>本类自身不注入任何 mock 桩：Studio 是真实 Spring Boot 上下文（临时 PostgreSQL），Daemon 是本测试构建的 Go 二进制子进程，
 * code-server 是只读工作区里已构建的真实发行产物。
 *
 * <p><b>覆盖范围：</b>
 *
 * <ul>
 *   <li><b>浏览器入口用例</b>：走真实浏览器协议——事件通道 {@code /ws/client} 登记打开意图、REST {@code
 *       /api/ide/environments/{id}/views} 领取视图、一次性 bootstrap 票据换 view 级 cookie、view 基址取 workbench
 *       HTML、静态/worker 资源，并验证 IDE origin 明确拒绝直连 WebSocket 升级。
 *   <li><b>生命周期用例</b>：REST 关闭；resume 换代后旧 cookie/旧 epoch 失效；两个受管视图共用同一 code-server 实例、 各自持有独立
 *       workspace 文件；受管 code-server 崩溃后旧绑定判为 VIEW_GONE，新视图在替代实例上恢复服务；Daemon 正常关停后受管 code-server
 *       进程收敛。
 *   <li><b>真实 Chromium 用例</b>：页面不拦截网络，经 Studio
 *       网关加载真实工作台；在工作台中打开终端，执行一条命令并看到输出；修改文件并保存，在宿主机上断言文件内容已落盘；工作台在真实 code-server 中应用随包扩展的 {@code
 *       configurationDefaults}，显式用户值优先，Git 自动发现仓库不变；已归属 Session 的 HTTP 附件以只读虚拟文档显示，且不改变 Explorer
 *       项目。
 * </ul>
 */
@EnabledIfSystemProperty(
    named = IdeProductionChainAcceptanceTest.CODE_SERVER_RELEASE_PROPERTY,
    matches = ".*")
@Import({
  WebStorageS3TestConfiguration.class,
  IdeProductionChainAcceptanceTest.IdeOriginConnectorConfiguration.class
})
@TestPropertySource(
    properties = {
      "server.address=127.0.0.1",
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.public-endpoint=https://cdn.example.com",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IdeProductionChainAcceptanceTest extends WebPostgresTestSupport {

  static final String CODE_SERVER_RELEASE_PROPERTY = "kk-studio.it.ide.code-server-release";
  static final String NODE_BINARY_PROPERTY = "kk-studio.it.ide.node";
  static final String PLAYWRIGHT_MODULE_PROPERTY = "kk-studio.it.ide.playwright-module";
  static final String RECORDS_DIR_PROPERTY = "kk-studio.it.ide.records-dir";
  private static final String STUDIO_UI_LAN_IPV4_PROPERTY = "kk-studio.it.ide.studio-ui.lan-ipv4";
  private static final String STUDIO_UI_LAN_IPV4 = validatedStudioUiLanIpv4();

  private static final String CLUSTER_SECRET = "ide-production-chain-acceptance-secret";
  private static final int IDE_ORIGIN_PORT = reserveLoopbackPort();
  private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

  private static final Duration READY_TIMEOUT = Duration.ofSeconds(120);
  private static final Duration FRAME_TIMEOUT = Duration.ofSeconds(20);
  private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(120);

  @DynamicPropertySource
  static void clusterProperties(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.cluster.secret", () -> CLUSTER_SECRET);
    registry.add("kk-studio.ide.origin", () -> ideOrigin());
  }

  @LocalServerPort private int port;

  @Autowired private ServletWebServerApplicationContext webContext;

  @Autowired private EnvironmentDaemonServer daemonServer;

  @Autowired private IdeBootstrapTicketService bootstrapTickets;

  @Autowired private StorageUploadService storageUploadService;

  @Autowired private InMemoryS3StorageService s3Storage;

  @Autowired private JdbcTemplate jdbc;

  @Autowired private IdeViewService localIdeService;

  private final OkHttpClient browser =
      new OkHttpClient.Builder()
          .followRedirects(false)
          .addInterceptor(
              chain -> {
                Request request = chain.request();
                String url = request.url().toString();
                if (!url.startsWith(baseUrl() + "/") && !url.startsWith(ideOrigin() + "/")) {
                  throw new IOException("IDE acceptance requests must target the test Studio");
                }
                // Keep the view cookie separate from the account session shared with Chromium.
                String viewCookie = request.header("Cookie");
                Request.Builder authenticated =
                    request
                        .newBuilder()
                        .header(
                            "Cookie",
                            adminCookieHeader() + (viewCookie == null ? "" : "; " + viewCookie));
                if (!"GET".equals(request.method())
                    || "websocket".equals(request.header("Upgrade"))) {
                  authenticated.header(
                      "Origin", url.startsWith(ideOrigin() + "/") ? ideOrigin() : baseUrl());
                }
                return chain.proceed(authenticated.build());
              })
          .build();

  private ProductionDaemonFixture daemon;

  private BrowserDriver browserDriver;

  private final Map<UUID, String> daemonInstances = new ConcurrentHashMap<>();

  private final Map<UUID, Long> bindingEpochs = new ConcurrentHashMap<>();

  private Path browserTempDir;

  private Path testRecordsDir;

  @BeforeEach
  void clearTestStorage() {
    assertTrue(port != IDE_ORIGIN_PORT, "Studio and IDE origins must use distinct ports");
    s3Storage.clear();
  }

  @AfterEach
  void tearDown() {
    RuntimeException failure = null;
    try {
      if (browserDriver != null) {
        try {
          browserDriver.close();
        } catch (RuntimeException error) {
          failure = error;
        } finally {
          browserDriver = null;
        }
      }
      if (browserTempDir != null) {
        try {
          deleteTree(browserTempDir);
        } catch (IOException error) {
          RuntimeException cleanupFailure =
              new IllegalStateException("failed to remove browser temporary data", error);
          if (failure == null) {
            failure = cleanupFailure;
          } else {
            failure.addSuppressed(cleanupFailure);
          }
        } finally {
          browserTempDir = null;
        }
      }
      if (daemon != null) {
        daemon.close();
        daemon = null;
      }
      if (testRecordsDir != null) {
        // 日志只包含隔离测试数据并保持私有，保留到临时目录或操作者指定的记录目录。
        testRecordsDir = null;
      }
    } catch (RuntimeException error) {
      if (failure == null) {
        failure = error;
      } else {
        failure.addSuppressed(error);
      }
    } finally {
      browser.dispatcher().executorService().shutdown();
      browser.connectionPool().evictAll();
    }
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * 完整链路（浏览器入口口径）：注册意图 → REST 领取视图 → bootstrap → Path 限定 HttpOnly cookie → workbench HTML → 静态资源 →
   * Web Worker → 验证 IDE origin 拒绝直连 WebSocket → 双视图 → 关闭其中一个并确认另一个继续可用 → 关闭剩余视图。
   */
  @Test
  @Order(1)
  void servesRealManagedCodeServerViewsThroughTheProductionDataPlane() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    UUID browserSessionId = UUID.randomUUID();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID firstView = UUID.randomUUID();
      UUID firstClaim = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(
              IntentView.create(
                  environmentId, firstView, firstClaim, daemon.workspaceDirectory())));

      JsonNode first = openView(environmentId, firstView, browserSessionId, identity, firstClaim);
      long firstEpoch = Long.parseLong(first.path("bindingEpoch").asText("0"));
      String firstEntry = first.path("entryUrl").asText();
      assertTrue(firstEpoch > 0, "OPEN_VIEW must return a binding epoch");
      assertFalse(firstEntry.isBlank(), "OPEN_VIEW must return a bootstrap entry url");

      String firstCookie = bootstrap(environmentId, firstView, firstEntry);
      String firstHtml = fetchView(environmentId, firstView, firstCookie, "/");
      assertTrue(
          firstHtml.toLowerCase().contains("<html"),
          "the view base must return the code-server workbench HTML");

      String staticAsset =
          fetchView(
              environmentId, firstView, firstCookie, "/_static/src/browser/media/favicon.svg");
      assertTrue(
          staticAsset.contains("<svg"), "the view base must serve the code-server static tree");

      String worker =
          fetchView(environmentId, firstView, firstCookie, "/_static/out/browser/serviceWorker.js");
      assertFalse(worker.isBlank(), "the view base must serve the code-server worker script");

      // Direct WebSocket upgrades are intentionally rejected on the IDE origin.
      // The following view checks continue to exercise its HTTP data plane.
      assertIdeWebSocketUpgradeRejected(environmentId, firstView, firstCookie);

      // 第二个视图：同一 Environment、同一 Daemon、同一 code-server 进程
      UUID secondView = UUID.randomUUID();
      UUID secondClaim = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          2L,
          List.of(
              new IntentView(environmentId, firstView, firstClaim, firstEpoch),
              IntentView.create(
                  environmentId, secondView, secondClaim, daemon.workspaceDirectory())));
      JsonNode second =
          openView(environmentId, secondView, browserSessionId, identity, secondClaim);
      long secondEpoch = Long.parseLong(second.path("bindingEpoch").asText("0"));
      assertTrue(secondEpoch > 0, "the second OPEN_VIEW must return a binding epoch");
      String secondCookie = bootstrap(environmentId, secondView, second.path("entryUrl").asText());
      String secondHtml = fetchView(environmentId, secondView, secondCookie, "/");
      assertTrue(
          secondHtml.toLowerCase().contains("<html"),
          "the second view must return the code-server workbench HTML");
      // 同一 Daemon 的两个受管视图共用一个 code-server 进程，但各自持有独立 workspace 文件
      String firstWorkspace = first.path("workspacePath").asText();
      String secondWorkspace = second.path("workspacePath").asText();
      assertFalse(firstWorkspace.isBlank(), "the first view must expose its workspace file");
      assertFalse(secondWorkspace.isBlank(), "the second view must expose its workspace file");
      assertFalse(
          firstWorkspace.equals(secondWorkspace),
          "each managed view must own a distinct workspace file");
      assertEquals(
          daemon.workspaceDirectory().toRealPath().toString(),
          JsonMapper.builder()
              .build()
              .readTree(Files.readString(Path.of(firstWorkspace)))
              .path("folders")
              .get(0)
              .path("path")
              .asText(),
          "the first workspace file must point at the view directory");
      assertEquals(
          daemon.workspaceDirectory().toRealPath().toString(),
          JsonMapper.builder()
              .build()
              .readTree(Files.readString(Path.of(secondWorkspace)))
              .path("folders")
              .get(0)
              .path("path")
              .asText(),
          "the second workspace file must point at the view directory");
      assertEquals(
          1,
          daemon.codeServerProcesses().size(),
          "both views must share one managed code-server process");

      // 关闭第一个视图：第一个视图必须立即失效，第二个视图必须继续可用
      closeView(environmentId, firstView, browserSessionId, firstEpoch);
      assertTrue(
          Files.notExists(Path.of(firstWorkspace)),
          "closing the first view must remove its workspace file");
      assertTrue(
          Files.isRegularFile(Path.of(secondWorkspace)),
          "closing the first view must keep the second workspace file");
      assertViewRejected(environmentId, firstView, firstCookie, "a closed view must stop serving");
      String survivingSecond = fetchView(environmentId, secondView, secondCookie, "/");
      assertTrue(
          survivingSecond.toLowerCase().contains("<html"),
          "closing one view must not take the other view down");

      closeView(environmentId, secondView, browserSessionId, secondEpoch);
      assertViewRejected(
          environmentId, secondView, secondCookie, "the second closed view must stop serving");
    }
  }

  /** 零根受管视图：未指定目录时 workspace 文件声明空 folders，绑定仍由 workspacePath 与正 epoch 确认，工作台按该登记文件加载。 */
  @Test
  @Order(13)
  void servesAZeroRootManagedViewWithoutAnyDirectory() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    UUID browserSessionId = UUID.randomUUID();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID claimId = UUID.randomUUID();
      events.registerUsage(
          browserSessionId, 1L, List.of(IntentView.create(environmentId, viewId, claimId, null)));

      JsonNode opened =
          openView(environmentId, viewId, browserSessionId, identity, claimId, "create", null);

      assertFalse(opened.hasNonNull("directory"), "a zero-root view must not report a directory");
      long epoch = Long.parseLong(opened.path("bindingEpoch").asText());
      assertTrue(epoch > 0, "a zero-root view still receives its binding epoch");
      String workspacePath = opened.path("workspacePath").asText();
      assertFalse(
          workspacePath.isBlank(), "a zero-root view still receives its managed workspace file");
      JsonNode workspaceFile =
          JsonMapper.builder().build().readTree(Files.readString(Path.of(workspacePath)));
      assertTrue(
          workspaceFile.path("folders").isArray(), "the workspace file must declare folders");
      assertEquals(0, workspaceFile.path("folders").size(), "a zero-root workspace has no folders");

      String cookie = bootstrap(environmentId, viewId, opened.path("entryUrl").asText());
      assertTrue(
          fetchView(environmentId, viewId, cookie, "/").toLowerCase().contains("<html"),
          "the zero-root workbench must load from the registered workspace file");

      closeView(environmentId, viewId, browserSessionId, epoch);
      assertTrue(
          Files.notExists(Path.of(workspacePath)),
          "closing a zero-root view must remove its workspace file");
    }
  }

  /**
   * Session-owned attachment requests must open ordinary UTF-8 as immutable virtual content without
   * a workspace file.
   *
   * <p>The HTTP request is authorized against an actually owned Harness Session and traverses the
   * real daemon and workbench.
   */
  @Test
  @Order(12)
  void opensSessionAttachmentAsReadOnlyVirtualWorkbenchContent() throws Exception {
    byte[] attachment = "Résumé — 東京 🚀 — café".getBytes(StandardCharsets.UTF_8);
    StorageUploadTestSupport uploads =
        new StorageUploadTestSupport(storageUploadService, s3Storage, jdbc);
    String uploadPath = "/api/platform/storage/uploads";
    String uploadId =
        postJson(
                uploadPath,
                """
                {"filename":"source.txt","mediaType":"text/plain","sizeBytes":"%d","sha256":"%s"}
                """
                    .formatted(attachment.length, uploads.sha256Hex(attachment)),
                201)
            .get("id")
            .asText();
    uploads.putUploadContent(uploadId, attachment, "text/plain");
    postJson(uploadPath + "/" + uploadId + "/complete", "", 200);
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));
    String environmentId = startEnvironmentAndDaemon();
    String cwd = daemon.workspaceDirectory().toString();
    UUID agentId = defaultAgentId();
    String chatSpaceId = createChatSpace("IDE attachment", environmentId, agentId);
    UUID sessionId =
        UUID.fromString(
            postJson(
                    "/api/chat-spaces/" + chatSpaceId + "/sessions",
                    JsonMapper.builder()
                        .build()
                        .writeValueAsString(
                            Map.of(
                                "title",
                                "IDE attachment",
                                "environmentId",
                                environmentId,
                                "cwd",
                                cwd,
                                "agentId",
                                agentId,
                                "contents",
                                List.of(Map.of("type", "ATTACHMENT", "uploadId", uploadId)))),
                    200)
                .path("sessionId")
                .asText());
    UUID resourceId =
        jdbc.queryForObject(
            "select blob_id from session_blob_ref where session_id = ?", UUID.class, sessionId);

    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID claimId = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, claimId, daemon.workspaceDirectory())),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, claimId);
      long bindingEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      Path workspace = daemon.workspaceDirectory();

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              claimId,
              relayIdentity,
              Map.of(
                  "scenario",
                  "attachment",
                  "attachmentText",
                  new String(attachment, StandardCharsets.UTF_8))));
      browserDriver.await("workbench-ready");

      Request request =
          new Request.Builder()
              .url(
                  baseUrl()
                      + "/api/ide/environments/"
                      + environmentId
                      + "/views/"
                      + viewId
                      + "/attachments/"
                      + sessionId
                      + "/"
                      + resourceId)
              .post(
                  RequestBody.create(
                      "{\"browserSessionId\":\""
                          + browserSessionId
                          + "\",\"bindingEpoch\":\""
                          + bindingEpoch
                          + "\",\"expectedDaemonInstanceId\":\""
                          + expectedDaemonInstance(viewId)
                          + "\"}",
                      JSON))
              .build();
      try (Response response =
          browser
              .newBuilder()
              .readTimeout(30, TimeUnit.SECONDS)
              .build()
              .newCall(request)
              .execute()) {
        if (response.code() != 204) {
          JsonNode problem = JsonMapper.builder().build().readTree(response.body().string());
          String reason = problem.path("reason").asText();
          assertEquals(
              204,
              response.code(),
              "an owned Session attachment must open via HTTP ("
                  + (reason.matches("[A-Z_]{1,60}") ? reason : "no structured reason")
                  + ")");
        }
      }
      browserDriver.await("attachment-ready");
      browserDriver.send(Map.of("continue", true));
      browserDriver.await("done");
      browserDriver.finish();
      browserDriver = null;

      assertFalse(
          Files.exists(workspace.resolve("attachment-" + resourceId + ".txt")),
          "the virtual attachment must not create a workspace file");
      assertFalse(
          Files.exists(workspace.resolve("source.txt")),
          "the uploaded attachment filename must not be created in the workspace");
      assertFalse(
          Files.exists(workspace.resolve(resourceId.toString())),
          "the resource identity must not be materialized in the workspace");
    }
  }

  /**
   * IDE-T-153 默认情形：真实工作台必须应用随包扩展的 {@code configurationDefaults} 和受管运行时的 KK Studio Dark 主题。
   *
   * <p>在真实 DOM 观察首个编辑器表面与实际主题；关闭 watcher 时，固定命令刷新可见 Explorer，但不能抢编辑器或 Search 的焦点。探针也验证 Git
   * 仍能自动发现仓库。
   */
  @Test
  @Order(10)
  void appliesBundledConfigurationDefaultsInTheRealWorkbench() throws Exception {
    ConfigurationObservation observation =
        observeManagedWorkbenchConfiguration(null, "kk-studio-dark");
    JsonNode snapshots = observation.probe().path("snapshots");

    assertDefaultValue(snapshots, "workbench.colorTheme", "KK Studio Dark");
    assertContributedDefault(snapshots, "window.density.editorTabHeight", "compact");
    assertContributedBooleanDefault(snapshots, "chat.disableAIFeatures", true);
    assertContributedBooleanDefault(snapshots, "extensions.ignoreRecommendations", true);
    assertTrue(
        snapshots.path("files.watcherExclude").path("defaultValue").path("**").asBoolean(),
        "the bridge must contribute files.watcherExclude['**']=true");
    assertTrue(
        snapshots.path("files.watcherExclude").path("effective").path("**").asBoolean(),
        "the contributed watcher exclusion must be effective");
    assertFalse(
        snapshots.path("files.watcherExclude").has("globalValue"),
        "watcher exclusions must not be recorded as an explicit user value");
    assertContributedDefault(snapshots, "task.autoDetect", "off");
    assertContributedDefault(snapshots, "npm.autoDetect", "off");
    assertContributedBooleanDefault(snapshots, "npm.fetchOnlinePackageInfo", false);
    assertContributedBooleanDefault(snapshots, "typescript.disableAutomaticTypeAcquisition", true);

    JsonNode autoDetection = snapshots.path("git.autoRepositoryDetection");
    assertTrue(
        autoDetection.path("defaultValue").asBoolean(),
        "git.autoRepositoryDetection must keep its built-in default true");
    assertTrue(
        autoDetection.path("effective").asBoolean(),
        "git.autoRepositoryDetection must stay effective");
    assertFalse(
        autoDetection.has("globalValue"),
        "the bridge must not override git.autoRepositoryDetection");
    assertGitDiscoveryUnchanged(observation.probe(), observation.workspace());
  }

  /**
   * IDE-T-153 显式值情形：用户设置必须胜过随包默认值，且不改变已注册的默认值。
   *
   * <p>显式 {@code User/settings.json} 在 code-server 启动前写入；真实工作台应用 Light Modern 后，等浏览器持久化主题，再检查重载首屏仍为
   * Light Modern。
   */
  @Test
  @Order(11)
  void honorsExplicitUserSettingsAboveBundledConfigurationDefaults() throws Exception {
    ConfigurationObservation observation =
        observeManagedWorkbenchConfiguration(explicitUserSettings(), "light_modern");
    JsonNode snapshots = observation.probe().path("snapshots");

    assertExplicitUserValue(snapshots, "workbench.colorTheme", "KK Studio Dark", "Light Modern");
    assertExplicitUserValue(snapshots, "window.density.editorTabHeight", "compact", "default");
    assertExplicitUserBoolean(snapshots, "chat.disableAIFeatures", true, false);
    assertExplicitUserBoolean(snapshots, "extensions.ignoreRecommendations", true, false);
    JsonNode watcherExclude = snapshots.path("files.watcherExclude");
    assertTrue(
        watcherExclude.path("defaultValue").path("**").asBoolean(),
        "the contributed watcher exclusion must stay registered");
    assertFalse(
        watcherExclude.path("globalValue").path("**").asBoolean(),
        "the explicit user watcher exclusion must be recorded as globalValue");
    assertFalse(
        watcherExclude.path("effective").path("**").asBoolean(),
        "the explicit user watcher exclusion must win");
    assertExplicitUserValue(snapshots, "task.autoDetect", "off", "on");
    assertExplicitUserValue(snapshots, "npm.autoDetect", "off", "on");
    assertExplicitUserBoolean(snapshots, "npm.fetchOnlinePackageInfo", false, true);
    assertExplicitUserBoolean(snapshots, "typescript.disableAutomaticTypeAcquisition", true, false);

    JsonNode autoDetection = snapshots.path("git.autoRepositoryDetection");
    assertTrue(
        autoDetection.path("effective").asBoolean(),
        "git.autoRepositoryDetection must stay effective under an explicit user settings file");
    assertFalse(
        autoDetection.has("globalValue"),
        "the explicit user settings must not disable Git repository detection");
    assertGitDiscoveryUnchanged(observation.probe(), observation.workspace());
  }

  /** 关闭受管视图：REST 关闭必须成功。 */
  @Test
  @Order(2)
  void closesTheManagedViewThroughTheRestApi() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    UUID browserSessionId = UUID.randomUUID();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID claimId = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, claimId, daemon.workspaceDirectory())));

      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, claimId);
      long bindingEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      String cookie = bootstrap(environmentId, viewId, opened.path("entryUrl").asText());
      assertTrue(
          fetchView(environmentId, viewId, cookie, "/").toLowerCase().contains("<html"),
          "the opened view must serve the workbench before close");

      closeView(environmentId, viewId, browserSessionId, bindingEpoch);
      assertViewRejected(
          environmentId, viewId, cookie, "the closed view must reject further requests");

      boolean existsInSnapshot =
          localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews().stream()
              .anyMatch(view -> viewId.toString().equals(view.getViewId()));
      assertFalse(
          existsInSnapshot, "the authoritative snapshot must no longer include the closed view");
    }
  }

  /** 同文档恢复换代：旧 cookie / 旧 epoch 必须失效，新 epoch 必须可服务。 */
  @Test
  @Order(3)
  void resumeIssuesANewBindingAndInvalidatesTheOldEpoch() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    UUID browserSessionId = UUID.randomUUID();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID firstClaim = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(
              IntentView.create(environmentId, viewId, firstClaim, daemon.workspaceDirectory())));

      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, firstClaim);
      long firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      String firstCookie = bootstrap(environmentId, viewId, opened.path("entryUrl").asText());
      assertTrue(
          fetchView(environmentId, viewId, firstCookie, "/").toLowerCase().contains("<html"),
          "the freshly opened view must serve the workbench");

      UUID secondClaim = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          2L,
          List.of(
              IntentView.resume(
                  environmentId, viewId, secondClaim, daemonInstances.get(viewId), firstEpoch)));
      JsonNode resumed =
          openView(environmentId, viewId, browserSessionId, identity, secondClaim, "resume");
      long secondEpoch = Long.parseLong(resumed.path("bindingEpoch").asText());
      assertTrue(
          secondEpoch > firstEpoch,
          "resume must allocate a newer binding epoch (" + firstEpoch + " -> " + secondEpoch + ")");
      String secondCookie = bootstrap(environmentId, viewId, resumed.path("entryUrl").asText());
      assertTrue(
          fetchView(environmentId, viewId, secondCookie, "/").toLowerCase().contains("<html"),
          "the resumed epoch must serve the workbench");

      Response staleClose = deleteView(environmentId, viewId, browserSessionId, firstEpoch);
      try (staleClose) {
        assertEquals(409, staleClose.code(), "closing with the old epoch must be rejected");
      }
      assertViewRejected(
          environmentId, viewId, firstCookie, "the old epoch cookie must be rejected");

      closeView(environmentId, viewId, browserSessionId, secondEpoch);
      assertViewRejected(
          environmentId, viewId, secondCookie, "the closed resumed view must stop serving");
    }
  }

  /** 受管 code-server 崩溃后：daemon 必须恢复出新的可绑定实例，旧绑定必须判为 VIEW_GONE。 */
  @Test
  @Order(4)
  void invalidatesTheOldBindingAfterTheManagedCodeServerCrashes() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    UUID browserSessionId = UUID.randomUUID();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID firstClaim = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(
              IntentView.create(environmentId, viewId, firstClaim, daemon.workspaceDirectory())));

      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, firstClaim);
      long firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      String firstCookie = bootstrap(environmentId, viewId, opened.path("entryUrl").asText());
      assertTrue(
          fetchView(environmentId, viewId, firstCookie, "/").toLowerCase().contains("<html"),
          "the opened view must serve the workbench before the crash");

      daemon.crashCodeServer();
      awaitViewReleased(environmentId, viewId);

      Response staleClose = deleteView(environmentId, viewId, browserSessionId, firstEpoch);
      try (staleClose) {
        String text = staleClose.body().string();
        assertEquals(
            409, staleClose.code(), "the crashed binding must be gone, not still closable");
        assertTrue(
            text.contains("IDE view is gone"),
            "the pre-crash binding must be reported as VIEW_GONE");
      }
      assertViewRejected(
          environmentId, viewId, firstCookie, "the pre-crash cookie must stop authorizing");

      UUID freshView = UUID.randomUUID();
      UUID freshClaim = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          2L,
          List.of(
              IntentView.create(
                  environmentId, freshView, freshClaim, daemon.workspaceDirectory())));
      JsonNode reopened =
          openView(environmentId, freshView, browserSessionId, identity, freshClaim);
      long freshEpoch = Long.parseLong(reopened.path("bindingEpoch").asText("0"));
      assertTrue(freshEpoch > 0, "a new view after the crash must carry a binding epoch");
      assertTrue(
          daemon.hasCodeServer(),
          "the daemon must have started a replacement code-server for the new view");
      String freshCookie = bootstrap(environmentId, freshView, reopened.path("entryUrl").asText());
      assertTrue(
          fetchView(environmentId, freshView, freshCookie, "/").toLowerCase().contains("<html"),
          "the replacement code-server must serve the new view");
      closeView(environmentId, freshView, browserSessionId, freshEpoch);
    }
  }

  /** Chromium 真实工作台验收：首屏、内置终端、Monaco 编辑保存与 Ctrl+P 文件搜索。 */
  @Test
  @Order(5)
  void drivesRealManagedCodeServerWorkbenchInChromium() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();

    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));

    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    Files.writeString(
        workspace.resolve("editable.txt"), "initial text in workspace\n", StandardCharsets.UTF_8);

    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID claimId = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, claimId, daemon.workspaceDirectory())),
          relayIdentity.publicKey());

      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, claimId);
      long bindingEpoch = Long.parseLong(opened.path("bindingEpoch").asText());

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              claimId,
              relayIdentity,
              Map.of()));

      browserDriver.await("workbench-ready");
      // TRN-T-077：生产 ide-data stream 必须成功传输非空数据到双向。
      JsonNode duplex = browserDriver.await("websocket-duplex");
      assertTrue(
          duplex.path("ideDataStream").asBoolean(),
          "the counters must observe the ide-data stream");
      assertTrue(
          duplex.path("sent").asInt() > 0,
          "the workbench must send nonempty chunks through the ide-data stream: " + duplex);
      assertTrue(
          duplex.path("received").asInt() > 0,
          "the workbench must receive nonempty chunks through the ide-data stream: " + duplex);
      browserDriver.await("terminal-success");

      // 宿主文件系统强断言：终端执行输出与退出码
      Path outputPath = workspace.resolve("test-output.txt");
      Path exitCodePath = workspace.resolve("exit-code.txt");
      assertTrue(Files.isRegularFile(outputPath), "test-output.txt must be generated by terminal");
      assertEquals(
          "hello from terminal",
          Files.readString(outputPath, StandardCharsets.UTF_8).trim(),
          "test-output.txt must contain the command output");
      assertTrue(Files.isRegularFile(exitCodePath), "exit-code.txt must be generated by terminal");
      assertEquals(
          "EXIT_CODE=0",
          Files.readString(exitCodePath, StandardCharsets.UTF_8).trim(),
          "exit-code.txt must confirm successful exit code");

      browserDriver.await("file-saved");

      // 宿主文件系统强断言：Monaco UI 编辑并保存的内容
      Path editablePath = workspace.resolve("editable.txt");
      String saved = Files.readString(editablePath, StandardCharsets.UTF_8);
      assertTrue(
          saved.contains("initial text in workspace"),
          "saved file must retain initial text: " + saved);
      assertTrue(
          saved.contains("appended by playwright in monaco editor"),
          "saved file must contain appended text from Monaco UI: " + saved);
      browserDriver.await("quick-open-found-file");

      // Editing uses the data plane. Native close also requires the extension host for this epoch.
      awaitReady(environmentId, viewId, bindingEpoch);
      // 保存后的编辑器已无未保存修改：正常关闭必须直接成功，不等待原生对话框也不取消。
      CloseResult savedClose =
          normalCloseStatus(environmentId, viewId, browserSessionId, bindingEpoch);
      assertTrue(
          savedClose.status() == 200 || savedClose.status() == 204,
          "normal close of the saved view must succeed: "
              + savedClose.status()
              + " "
              + savedClose.body());

      browserDriver.proceed();
      browserDriver.await("done");
      browserDriver.finish();
    }
  }

  /**
   * IDE-T-137：真实 native supervisor 下的两个私有视图与关停收敛。
   *
   * <p>两个视图必须产生不同 workspace 文件并分别指向各自目录；同一 code-server 进程存活；关闭视图一后其 workspace 文件消失、 视图二仍存在；Daemon
   * 收到 SIGTERM 后必须自行退出并带走受管 code-server。
   */
  @Test
  @Order(9)
  void convergesTheNativeCodeServerScopeOnGracefulShutdown() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    Path dirOne = Files.createDirectory(daemon.workspaceDirectory().resolve("native-one"));
    Path dirTwo = Files.createDirectory(daemon.workspaceDirectory().resolve("native-two"));
    UUID browserSessionId = UUID.randomUUID();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewOne = UUID.randomUUID();
      UUID viewTwo = UUID.randomUUID();
      UUID claimOne = UUID.randomUUID();
      UUID claimTwo = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewOne, claimOne, dirOne)));
      JsonNode one =
          openView(environmentId, viewOne, browserSessionId, identity, claimOne, "create", dirOne);
      long oneEpoch = Long.parseLong(one.path("bindingEpoch").asText());

      // 浏览器同时持有两个视图意图；第二个快照必须保留视图一的 epoch，否则关闭视图一会被判为 STALE_BINDING。
      events.registerUsage(
          browserSessionId,
          2L,
          List.of(
              new IntentView(environmentId, viewOne, claimOne, oneEpoch),
              IntentView.create(environmentId, viewTwo, claimTwo, dirTwo)));
      JsonNode two =
          openView(environmentId, viewTwo, browserSessionId, identity, claimTwo, "create", dirTwo);
      long twoEpoch = Long.parseLong(two.path("bindingEpoch").asText());

      String oneWorkspace = one.path("workspacePath").asText();
      String twoWorkspace = two.path("workspacePath").asText();
      assertFalse(oneWorkspace.isBlank(), "the first native view must expose a workspace file");
      assertFalse(twoWorkspace.isBlank(), "the second native view must expose a workspace file");
      assertFalse(
          oneWorkspace.equals(twoWorkspace), "each native view must own a distinct workspace file");
      assertEquals(
          dirOne.toRealPath().toString(),
          JsonMapper.builder()
              .build()
              .readTree(Files.readString(Path.of(oneWorkspace)))
              .path("folders")
              .get(0)
              .path("path")
              .asText(),
          "the first workspace file must point at the first directory");
      assertEquals(
          dirTwo.toRealPath().toString(),
          JsonMapper.builder()
              .build()
              .readTree(Files.readString(Path.of(twoWorkspace)))
              .path("folders")
              .get(0)
              .path("path")
              .asText(),
          "the second workspace file must point at the second directory");
      assertEquals(
          1,
          daemon.codeServerProcesses().size(),
          "two native views must run one managed code-server process");
      ProcessHandle managed = daemon.codeServerProcesses().stream().findFirst().orElseThrow();

      closeView(environmentId, viewOne, browserSessionId, oneEpoch);
      assertTrue(
          Files.notExists(Path.of(oneWorkspace)),
          "closing the first view must remove its workspace file");
      assertTrue(
          Files.isRegularFile(Path.of(twoWorkspace)),
          "closing the first view must keep the second workspace file");
      assertTrue(managed.isAlive(), "closing one view must keep the shared code-server alive");

      closeView(environmentId, viewTwo, browserSessionId, twoEpoch);
      assertTrue(managed.isAlive(), "an idle code-server must outlive the last closed view");

      // Daemon 收到 SIGTERM 后必须自行收敛，并在关闭后带走受管 code-server 进程边界
      assertTrue(
          daemon.stopGracefully(Duration.ofSeconds(30)),
          "the daemon must exit after SIGTERM; see " + daemon.stderrLog());
      assertFalse(daemon.alive(), "the daemon must have exited");
      long deadline = System.nanoTime() + RECOVERY_TIMEOUT.toNanos();
      while (managed.isAlive()) {
        assertTrue(
            System.nanoTime() < deadline,
            "the managed code-server must exit after the daemon shuts down");
        Thread.sleep(200);
      }
    }
  }

  /** 不打开视图时不产生视图，再以真实工作台的原生对话框验证取消和正常关闭。 */
  @Test
  @Order(6)
  void closesDirtyViewThroughNativeDialog() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    Files.writeString(workspace.resolve("editable.txt"), "initial text in workspace\n");
    assertTrue(localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews().isEmpty());
    Files.createDirectory(workspace.resolve(".vscode"));
    Files.writeString(workspace.resolve(".vscode/settings.json"), "{\"files.autoSave\":\"off\"}\n");

    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID claimId = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, claimId, daemon.workspaceDirectory())),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, claimId);
      long epoch = Long.parseLong(opened.path("bindingEpoch").asText());
      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              claimId,
              relayIdentity,
              Map.of("scenario", "dirty-close")));
      browserDriver.await("workbench-ready");
      browserDriver.await("editor-ready");
      String binding =
          "{\"browserSessionId\":\""
              + browserSessionId
              + "\",\"bindingEpoch\":\""
              + epoch
              + "\",\"expectedDaemonInstanceId\":\""
              + expectedDaemonInstance(viewId)
              + "\"}";
      Request mobile =
          new Request.Builder()
              .url(
                  baseUrl()
                      + "/api/ide/environments/"
                      + environmentId
                      + "/views/"
                      + viewId
                      + "/apply-mobile-layout")
              .post(RequestBody.create(binding, JSON))
              .build();
      try (Response response =
          browser
              .newBuilder()
              .readTimeout(90, TimeUnit.SECONDS)
              .build()
              .newCall(mobile)
              .execute()) {
        String text = response.body().string();
        assertTrue(
            response.code() == 200 || response.code() == 204,
            "mobile layout: " + response.code() + " " + text);
      }
      browserDriver.proceed();
      String cookie = browserDriver.await("dirty-ready").path("cookie").asText();
      assertFalse(cookie.isBlank());
      assertEquals(
          "initial text in workspace\n", Files.readString(workspace.resolve("editable.txt")));
      ExecutorService executor = Executors.newSingleThreadExecutor();
      try {
        Future<CloseResult> first =
            executor.submit(
                () -> normalCloseStatus(environmentId, viewId, browserSessionId, epoch));
        try {
          browserDriver.await("close-prompt");
        } catch (AssertionError failure) {
          if (first.isDone()) {
            throw new AssertionError(
                "close returned before native prompt: " + first.get(), failure);
          }
          throw failure;
        }
        // The production HTTP, control and bridge layers must all outlive the former 20/30s
        // budgets.
        assertThrows(TimeoutException.class, () -> first.get(32, TimeUnit.SECONDS));
        assertTrue(fetchView(environmentId, viewId, cookie, "/").toLowerCase().contains("<html"));
        browserDriver.proceed();
        browserDriver.await("dialog-answered");
        CloseResult cancelled = first.get(90, TimeUnit.SECONDS);
        assertEquals(400, cancelled.status(), "Cancel must reject the close");
        JsonNode problem = JsonMapper.builder().build().readTree(cancelled.body());
        assertEquals("validation", problem.path("code").asText());
        assertEquals("IDE_CLOSE_CANCELLED", problem.path("reason").asText());
        assertTrue(fetchView(environmentId, viewId, cookie, "/").toLowerCase().contains("<html"));
        assertTrue(
            localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews().stream()
                .anyMatch(view -> viewId.toString().equals(view.getViewId())));
        Future<CloseResult> second =
            executor.submit(
                () -> normalCloseStatus(environmentId, viewId, browserSessionId, epoch));
        browserDriver.await("close-prompt");
        browserDriver.proceed();
        browserDriver.await("dialog-answered");
        int status = second.get(90, TimeUnit.SECONDS).status();
        assertTrue(status == 200 || status == 204, "normal close must succeed: " + status);
        awaitViewReleased(environmentId, viewId);
        assertViewRejected(environmentId, viewId, cookie, "closed view must reject its cookie");
        assertEquals(
            "initial text in workspace\n", Files.readString(workspace.resolve("editable.txt")));
        browserDriver.proceed();
        browserDriver.await("done");
        browserDriver.finish();
      } finally {
        executor.shutdownNow();
      }
    }
  }

  /** 新事件通道不能 RESUME 仍在有效期内的 binding；原 binding 身份保持不变。 */
  @Test
  @Order(7)
  void newEventChannelCannotTakeOverAnActiveBinding() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    UUID browserSessionId = UUID.randomUUID();
    try (EventChannel oldEvents = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity oldIdentity = oldEvents.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID oldClaim = UUID.randomUUID();
      oldEvents.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, oldClaim, daemon.workspaceDirectory())));

      JsonNode opened = openView(environmentId, viewId, browserSessionId, oldIdentity, oldClaim);
      long firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      String daemonInstance = opened.path("daemonInstanceId").asText();
      String workspacePath = opened.path("workspacePath").asText();
      String directory = opened.path("directory").asText();
      // A still-live old event connection must not permit a second binding to replace the view.
      oldEvents.registerUsage(
          browserSessionId,
          2L,
          List.of(new IntentView(environmentId, viewId, oldClaim, firstEpoch)));

      try (EventChannel newEvents =
          connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
        EventIdentity newIdentity = newEvents.awaitConnected();
        UUID newClaim = UUID.randomUUID();
        long discoveryStart = System.nanoTime();
        JsonNode discovered =
            recoverView(
                environmentId,
                viewId,
                browserSessionId,
                newEvents,
                1L,
                oldIdentity,
                oldClaim,
                daemonInstance,
                firstEpoch);
        long discoveryMillis = Duration.ofNanos(System.nanoTime() - discoveryStart).toMillis();
        assertTrue(
            discoveryMillis < 20_000,
            "authorized view discovery must not wait for the old channel to close ("
                + discoveryMillis
                + "ms)");
        assertCurrentSnapshot(
            discovered, viewId, browserSessionId, firstEpoch, workspacePath, directory);

        newEvents.registerUsage(
            browserSessionId,
            2L,
            List.of(
                IntentView.resume(environmentId, viewId, newClaim, daemonInstance, firstEpoch)));
        try (Response rejectedResume =
            postOpenView(
                environmentId,
                viewId,
                browserSessionId,
                newIdentity,
                newClaim,
                "resume",
                daemon.workspaceDirectory())) {
          String body = rejectedResume.body().string();
          assertEquals(409, rejectedResume.code(), "an active binding must reject RESUME: " + body);
          assertEquals(
              "VIEW_IN_USE", JsonMapper.builder().build().readTree(body).path("reason").asText());
        }

        var currentView =
            localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews().stream()
                .filter(view -> viewId.toString().equals(view.getViewId()))
                .findFirst()
                .orElseThrow();
        assertEquals(viewId.toString(), currentView.getViewId());
        assertEquals(browserSessionId.toString(), currentView.getBrowserSessionId());
        assertEquals(firstEpoch, currentView.getBindingEpoch());
        assertEquals(workspacePath, currentView.getWorkspacePath());
        assertEquals(directory, currentView.getDirectory());
        assertEquals("OPEN", currentView.getState().name());
        assertEquals(oldIdentity.eventNodeId(), currentView.getEventNodeId());
        assertEquals(oldIdentity.connectionId(), currentView.getConnectionId());
        assertEquals(oldClaim.toString(), currentView.getClaimId());
        closeView(environmentId, viewId, browserSessionId, firstEpoch);
      }
    }
  }

  /** A top-level refresh replaces the event connection and restores the editor and terminal. */
  @Test
  @Order(17)
  void resumesTheOriginalViewAndTerminalAfterTopLevelRefresh() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));

    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    Files.writeString(workspace.resolve("editable.txt"), "original refresh workspace\n");
    Files.writeString(workspace.resolve("alternate.txt"), "editor active at pagehide\n");
    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    UUID viewId = UUID.randomUUID();
    UUID firstClaim = UUID.randomUUID();
    String terminalMarker = "KK_REFRESH_TERMINAL_" + UUID.randomUUID();
    EventChannel oldEvents = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH));
    boolean oldEventsClosed = false;
    try {
      EventIdentity oldIdentity = oldEvents.awaitConnected();
      oldEvents.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, firstClaim, workspace)),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, viewId, browserSessionId, oldIdentity, firstClaim);
      long firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      String daemonInstance = opened.path("daemonInstanceId").asText();
      String workspacePath = opened.path("workspacePath").asText();
      String directory = opened.path("directory").asText();
      String firstCookie = bootstrap(environmentId, viewId, opened.path("entryUrl").asText());
      String firstEntryUrl =
          reissueOpenEntry(
              environmentId,
              viewId,
              browserSessionId,
              oldIdentity,
              firstClaim,
              firstEpoch,
              daemonInstance);
      oldEvents.registerUsage(
          browserSessionId,
          2L,
          List.of(new IntentView(environmentId, viewId, firstClaim, firstEpoch)),
          relayIdentity.publicKey());

      browserDriver = BrowserDriver.start(node, recordsDir());
      Map<String, Object> browserConfig =
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              firstClaim,
              relayIdentity,
              Map.of("scenario", "top-level-refresh", "terminalMarker", terminalMarker));
      browserConfig.put("entryUrl", firstEntryUrl);
      browserDriver.send(browserConfig);
      browserDriver.await("workbench-ready");
      JsonNode startedTerminal = browserDriver.await("terminal-ready");

      // The real browser parent drops its event connection before the authoritative release.
      browserDriver.send(Map.of("disconnectParent", true));
      // Closing the physical event carrier is the authoritative release trigger; no lease wait or
      // state mutation is simulated.
      oldEventsClosed = true;
      oldEvents.close();
      try (EventChannel newEvents =
          connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
        EventIdentity newIdentity = newEvents.awaitConnected();
        assertFalse(
            oldIdentity.connectionId().equals(newIdentity.connectionId()),
            "a top-level refresh must use a new physical event connection");

        JsonNode resumed = null;
        long newEpoch = 0;
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long revision = 0;
        while (System.nanoTime() < deadline) {
          UUID claimId = UUID.randomUUID();
          newEvents.registerUsage(
              browserSessionId,
              ++revision,
              List.of(
                  IntentView.resume(environmentId, viewId, claimId, daemonInstance, firstEpoch)),
              relayIdentity.publicKey());
          try (Response response =
              postOpenView(
                  environmentId,
                  viewId,
                  browserSessionId,
                  newIdentity,
                  claimId,
                  "resume",
                  workspace)) {
            String body = response.body().string();
            if (response.code() == 200) {
              resumed = JsonMapper.builder().build().readTree(body);
              newEpoch = Long.parseLong(resumed.path("bindingEpoch").asText());
              break;
            }
            assertEquals(
                409,
                response.code(),
                "only a transient active-binding conflict may be retried: " + body);
            assertEquals(
                "VIEW_IN_USE", JsonMapper.builder().build().readTree(body).path("reason").asText());
          }
          Thread.sleep(100);
        }
        assertNotNull(
            resumed, "the closed event connection must release its view for RESUME within seconds");
        assertTrue(newEpoch > firstEpoch, "RESUME must issue a new binding epoch");
        assertCurrentSnapshot(
            resumed, viewId, browserSessionId, newEpoch, workspacePath, directory);
        assertEquals(daemonInstance, resumed.path("daemonInstanceId").asText());
        assertEquals(oldIdentity.eventNodeId(), newIdentity.eventNodeId());
        var reboundView =
            localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews().stream()
                .filter(view -> viewId.toString().equals(view.getViewId()))
                .findFirst()
                .orElseThrow();
        assertEquals(newIdentity.eventNodeId(), reboundView.getEventNodeId());
        assertEquals(newIdentity.connectionId(), reboundView.getConnectionId());
        assertEquals(newEpoch, reboundView.getBindingEpoch());

        try (Response staleEpoch =
            deleteView(environmentId, viewId, browserSessionId, firstEpoch)) {
          assertEquals(
              409, staleEpoch.code(), "a request carrying the previous epoch must be rejected");
        }
        assertViewRejected(
            environmentId, viewId, firstCookie, "the previous epoch cookie must be rejected");

        String newEntryUrl = resumed.path("entryUrl").asText();
        assertFalse(
            newEntryUrl.isBlank(), "the resumed binding must issue a fresh bootstrap entry");
        newEvents.registerUsage(
            browserSessionId,
            ++revision,
            List.of(
                new IntentView(
                    environmentId, viewId, UUID.fromString(reboundView.getClaimId()), newEpoch)),
            relayIdentity.publicKey());
        browserDriver.send(
            Map.of(
                "entryUrl", newEntryUrl,
                "viewId", viewId.toString(),
                "bindingEpoch", Long.toString(newEpoch),
                "claimId", reboundView.getClaimId()));
        assertEquals(
            "alternate.txt",
            browserDriver.await("rebound-editor-restored").path("editor").asText());
        JsonNode restoredTerminal = browserDriver.await("terminal-restored");
        assertEquals(
            startedTerminal.path("terminalPid").asLong(),
            restoredTerminal.path("terminalPid").asLong(),
            "the refreshed workbench must reconnect to the original terminal process");
        browserDriver.await("done");
        browserDriver.finish();
        browserDriver = null;

        assertEquals(workspacePath, resumed.path("workspacePath").asText());
        assertEquals(directory, resumed.path("directory").asText());
        assertEquals(
            "original refresh workspace\n",
            Files.readString(workspace.resolve("editable.txt")),
            "refresh and rebind must preserve the original workspace contents");
        // The per-test Daemon teardown owns cleanup of the running terminal and its view.
      }
    } finally {
      if (!oldEventsClosed) {
        oldEvents.close();
      }
      if (browserDriver != null) {
        browserDriver.close();
        browserDriver = null;
      }
    }
  }

  /** Raw reload restores the newly active tab through the real gateway without rebinding. */
  @Test
  @Order(16)
  void restoresActiveEditorAcrossBrowserReloadsThroughGateway() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));
    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    Files.writeString(workspace.resolve("editable.txt"), "first editor\n");
    Files.writeString(workspace.resolve("alternate.txt"), "second editor\n");

    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    UUID viewId = UUID.randomUUID();
    UUID claim = UUID.randomUUID();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, claim, workspace)),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, claim);
      long epoch = Long.parseLong(opened.path("bindingEpoch").asText());
      events.registerUsage(
          browserSessionId,
          2L,
          List.of(new IntentView(environmentId, viewId, claim, epoch)),
          relayIdentity.publicKey());

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              claim,
              relayIdentity,
              Map.of("scenario", "active-editor-reload")));
      browserDriver.await("workbench-ready");
      for (int i = 1; i <= 20; i++) {
        browserDriver.proceed();
        assertEquals(i, browserDriver.await("active-editor-restored").path("iteration").asInt());
      }
      browserDriver.await("done");
      browserDriver.finish();
      var view =
          localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews().stream()
              .filter(candidate -> candidate.getViewId().equals(viewId.toString()))
              .findFirst()
              .orElseThrow();
      assertEquals(epoch, view.getBindingEpoch());
      closeView(environmentId, viewId, browserSessionId, epoch);
    }
  }

  /** 真正到期后，编辑器草稿应有本机备份，旧视图和 Cookie 均不可复用。 */
  @Test
  @Order(8)
  @EnabledIfSystemProperty(named = "kk-studio.it.ide.lease-expiry", matches = "true")
  void preservesDirtyTextForLocalRecoveryWhenLeaseReclaimsView() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();

    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));

    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    String initialText = "initial text in workspace";
    Files.writeString(workspace.resolve("editable.txt"), initialText, StandardCharsets.UTF_8);
    Files.createDirectory(workspace.resolve(".vscode"));
    Files.writeString(
        workspace.resolve(".vscode/settings.json"),
        "{\"files.autoSave\":\"off\"}\n",
        StandardCharsets.UTF_8);

    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    try (EventChannel oldEvents = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity oldIdentity = oldEvents.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID firstClaim = UUID.randomUUID();
      oldEvents.registerUsage(
          browserSessionId,
          1L,
          List.of(
              IntentView.create(environmentId, viewId, firstClaim, daemon.workspaceDirectory())),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, viewId, browserSessionId, oldIdentity, firstClaim);
      long firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      String daemonInstance = opened.path("daemonInstanceId").asText();

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              firstClaim,
              relayIdentity,
              Map.of("scenario", "lease-expiry-dirty")));

      browserDriver.await("workbench-ready");
      browserDriver.await("editor-ready");
      browserDriver.proceed();
      JsonNode dirty = browserDriver.await("dirty-ready");
      String oldCookie = dirty.path("cookie").asText();
      assertFalse(oldCookie.isBlank(), "the dirty browser session must expose its real cookie");
      assertEquals(
          initialText,
          Files.readString(workspace.resolve("editable.txt"), StandardCharsets.UTF_8),
          "the browser must not save the dirty editor before refresh");

      // Simulate loss of the document's usage proof, but keep the actual workbench connected
      // until expiry so its extension host can provide a complete snapshot before it is stopped.
      oldEvents.registerUsage(browserSessionId, 2L, List.of(), relayIdentity.publicKey());
      awaitViewReleased(environmentId, viewId, Duration.ofMinutes(11));
      JsonNode backup =
          JsonMapper.builder().build().readTree(Files.readString(daemon.ideRecoveryBackup(viewId)));
      assertTrue(backup.path("complete").asBoolean());
      assertEquals(Long.toString(firstEpoch), backup.path("bindingEpoch").asText());
      assertEquals(1, backup.path("documents").size());
      JsonNode document = backup.path("documents").get(0);
      assertEquals(workspace.resolve("editable.txt").toString(), document.path("path").asText());
      assertEquals(initialText + " lease-expiry-dirty", document.path("text").asText());
      assertEquals(initialText, Files.readString(workspace.resolve("editable.txt")));
      assertViewRejected(environmentId, viewId, oldCookie, "an expired cookie must not authorize");

      try (EventChannel newEvents =
          connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
        EventIdentity newIdentity = newEvents.awaitConnected();
        UUID newClaim = UUID.randomUUID();
        newEvents.registerUsage(
            browserSessionId,
            1L,
            List.of(IntentView.resume(environmentId, viewId, newClaim, daemonInstance, firstEpoch)),
            relayIdentity.publicKey());
        try (Response response =
            postOpenView(
                environmentId, viewId, browserSessionId, newIdentity, newClaim, "resume")) {
          assertEquals(409, response.code());
          JsonNode problem = JsonMapper.builder().build().readTree(response.body().string());
          assertEquals("VIEW_GONE", problem.path("reason").asText());
        }
      }
      browserDriver.proceed();
      browserDriver.await("done");
      browserDriver.finish();
    }
  }

  /** 从真实 iframe 接收原生 ready；第二窗新建视图，原窗以新 epoch 恢复同一视图。 */
  @Test
  @Order(14)
  void observesNativeReadyForColdOpenSecondWindowAndOriginalWindowResume() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));
    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    assertFalse(daemon.hasCodeServer(), "cold open must begin before code-server starts");

    UUID session = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    UUID firstView = UUID.randomUUID();
    UUID secondView = UUID.randomUUID();
    UUID firstClaim = UUID.randomUUID();
    UUID secondClaim = UUID.randomUUID();
    UUID resumeClaim = UUID.randomUUID();
    List<Map<String, Object>> timings = new ArrayList<>();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      long started = System.nanoTime();
      events.registerUsage(
          session,
          1L,
          List.of(IntentView.create(environmentId, firstView, firstClaim, workspace)),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, firstView, session, identity, firstClaim);
      long bindingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      long firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      List<ProcessHandle> codeServer = daemon.codeServerProcesses();
      assertEquals(1, codeServer.size());

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              session,
              workspace,
              opened,
              firstView,
              firstClaim,
              relayIdentity,
              Map.of("scenario", "native-ready", "nativeReady", true)));
      timings.add(awaitNativeTiming("cold-open", bindingMs));

      started = System.nanoTime();
      events.registerUsage(
          session,
          2L,
          List.of(
              new IntentView(environmentId, firstView, firstClaim, firstEpoch),
              IntentView.create(environmentId, secondView, secondClaim, workspace)),
          relayIdentity.publicKey());
      JsonNode second = openView(environmentId, secondView, session, identity, secondClaim);
      bindingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      long secondEpoch = Long.parseLong(second.path("bindingEpoch").asText());
      browserDriver.send(nativeEntry(second, secondView, secondEpoch, secondClaim));
      timings.add(awaitNativeTiming("warm-second-window", bindingMs));
      assertEquals(
          codeServer, daemon.codeServerProcesses(), "the second view must reuse code-server");

      started = System.nanoTime();
      events.registerUsage(
          session,
          3L,
          List.of(
              IntentView.resume(
                  environmentId,
                  firstView,
                  resumeClaim,
                  expectedDaemonInstance(firstView),
                  firstEpoch),
              new IntentView(environmentId, secondView, secondClaim, secondEpoch)),
          relayIdentity.publicKey());
      JsonNode resumed =
          openView(environmentId, firstView, session, identity, resumeClaim, "resume");
      bindingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      long resumedEpoch = Long.parseLong(resumed.path("bindingEpoch").asText());
      assertTrue(resumedEpoch > firstEpoch, "resume must replace the original binding");
      browserDriver.send(nativeEntry(resumed, firstView, resumedEpoch, resumeClaim));
      timings.add(awaitNativeTiming("warm-original-window-resume", bindingMs));
      assertEquals(codeServer, daemon.codeServerProcesses(), "resume must reuse code-server");
      browserDriver.await("done");
      browserDriver.finish();
    }
    Path evidence = Files.createTempFile(recordsDir(), "native-workbench-timing-", ".json");
    JsonMapper.builder()
        .build()
        .writerWithDefaultPrettyPrinter()
        .writeValue(evidence.toFile(), timings);
  }

  /**
   * Measures the built Studio UI, not the protocol-only driver or the frontend pane harness. Before
   * opting in, build the distribution and copy {@code web/target/classes/static} into {@code
   * web/target/test-classes/static} so the normal Studio SPA resolver serves that build.
   */
  @Test
  @Order(15)
  @EnabledIfSystemProperty(named = "kk-studio.it.ide.studio-ui", matches = "true")
  void observesStudioUiForColdOpenSecondWindowAndOriginalWindowResume() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    String environmentId = startEnvironmentAndDaemon();
    String firstSpace = createBrowserChatSpace("IDE benchmark", environmentId);
    String otherSpace = createBrowserChatSpace("IDE other scope", environmentId);
    assertFalse(daemon.hasCodeServer(), "cold open must begin before code-server starts");
    Path nativeActionDirectory =
        Files.createDirectory(daemon.workspaceDirectory().resolve("r4-ide-native-action-folder"));
    // A visible child distinguishes the target listing from a stale or temporarily empty list.
    Files.createDirectory(nativeActionDirectory.resolve("picker-target-child"));

    ServerConnector lan = openStudioUiLanConnector();
    try {
      String uiOrigin =
          lan == null ? baseUrl() : "http://" + lan.getHost() + ":" + lan.getLocalPort();
      observeStudioUi(
          node,
          playwright,
          environmentId,
          firstSpace,
          otherSpace,
          nativeActionDirectory,
          uiOrigin,
          lan != null);
    } finally {
      if (lan != null) {
        try {
          lan.stop();
        } finally {
          lan.getServer().removeConnector(lan);
        }
      }
    }
  }

  private void observeStudioUi(
      Path node,
      Path playwright,
      String environmentId,
      String firstSpace,
      String otherSpace,
      Path nativeActionDirectory,
      String uiOrigin,
      boolean lanHttp)
      throws Exception {
    browserDriver = BrowserDriver.start(node, recordsDir(), "ide-studio-ui-browser.mjs");
    browserDriver.send(
        Map.of(
            "playwrightModule",
            playwright.toString(),
            "recordsDir",
            recordsDir().toString(),
            "baseUrl",
            uiOrigin,
            "ideOrigin",
            ideOrigin(),
            "lanHttp",
            lanHttp,
            "accountCookie",
            adminCookieHeader(),
            "environmentId",
            environmentId,
            "workspaceId",
            firstSpace,
            "otherWorkspaceId",
            otherSpace,
            "nativeActionDirectory",
            nativeActionDirectory.toString()));
    List<Map<String, Object>> timings = new ArrayList<>();
    List<ProcessHandle> initialProcesses = null;
    for (String scenario :
        List.of(
            "cold-open",
            "warm-second-window",
            "warm-original-window-resume",
            "warm-second-resume",
            "reload-original-window-resume",
            "reload-second-window-resume")) {
      JsonNode timing = browserDriver.await("studio-ui-timing").path("metrics");
      boolean reloaded = scenario.startsWith("reload-");
      int putCount = timing.path("putCount").asInt();
      if (reloaded) {
        assertTrue(putCount >= 1, "refresh must send a resume request");
      } else {
        assertEquals(1, putCount, "each same-Document scenario must execute one PUT");
      }
      assertEquals(putCount, timing.path("intentCount").asInt(), "one intent per PUT");
      assertEquals(putCount, timing.path("intentAckCount").asInt(), "one ACK per PUT");
      int expectedDocuments = reloaded ? 2 : 1;
      assertEquals(expectedDocuments, timing.path("eventsSocketCount").asInt());
      assertEquals(expectedDocuments, timing.path("documentLoadCount").asInt());
      assertEquals(
          0, timing.path("viewGetCount").asInt(), "open/resume must not issue view pre-read GET");
      List<ProcessHandle> processes = daemon.codeServerProcesses();
      assertEquals(1, processes.size(), "each Studio view must use one managed code-server");
      if (initialProcesses == null) {
        initialProcesses = processes;
      } else {
        assertEquals(initialProcesses, processes, "warm views must reuse code-server");
      }
      timings.add(
          Map.of(
              "scenario",
              scenario,
              "codeServerPid",
              processes.getFirst().pid(),
              "metrics",
              timing));
      browserDriver.proceed();
    }
    JsonNode nativeActions = browserDriver.await("native-actions");
    assertStudioNativeActions(nativeActions, environmentId, nativeActionDirectory);
    browserDriver.proceed();
    browserDriver.await("done");
    browserDriver.finish();
    Path evidence = Files.createTempFile(recordsDir(), "studio-ui-timing-", ".json");
    JsonMapper.builder()
        .build()
        .writerWithDefaultPrettyPrinter()
        .writeValue(evidence.toFile(), timings);
  }

  private void assertStudioNativeActions(
      JsonNode frame, String environmentId, Path nativeActionDirectory) throws Exception {
    JsonNode refreshed = frame.path("refreshed");
    UUID originalViewId = UUID.fromString(refreshed.path("viewId").asText());
    UUID browserSessionId = UUID.fromString(refreshed.path("browserSessionId").asText());
    String bindingEpoch = refreshed.path("bindingEpoch").asText();
    String daemonInstanceId = refreshed.path("daemonInstanceId").asText();
    assertTrue(Long.parseLong(bindingEpoch) > 1, "native actions must use the post-reload binding");
    assertEquals(3, frame.path("actions").size(), "all three workbench actions must execute");
    assertTrue(frame.path("effects").path("originalViewRemoved").asBoolean());
    assertTrue(frame.path("effects").path("newViewReady").asBoolean());
    assertEquals(
        nativeActionDirectory.toRealPath().toString(),
        frame.path("effects").path("directory").asText());

    JsonNode change = frame.path("actions").get(0);
    JsonNode changeRequest = change.path("request");
    assertEquals("open-folder", change.path("action").asText());
    assertEquals("PUT", changeRequest.path("method").asText());
    assertEquals(
        "/api/ide/environments/" + environmentId + "/views/" + originalViewId + "/directory",
        changeRequest.path("path").asText());
    assertEquals(200, changeRequest.path("status").asInt());
    JsonNode changeBody = changeRequest.path("body");
    assertEquals(browserSessionId.toString(), changeBody.path("browserSessionId").asText());
    assertEquals(bindingEpoch, changeBody.path("bindingEpoch").asText());
    assertEquals(daemonInstanceId, changeBody.path("expectedDaemonInstanceId").asText());
    assertEquals(
        nativeActionDirectory.toRealPath().toString(), changeBody.path("directory").asText());
    assertEquals(
        nativeActionDirectory.toRealPath().toString(),
        changeRequest.path("response").path("directory").asText());

    JsonNode newWindow = frame.path("actions").get(1);
    JsonNode createRequest = newWindow.path("request");
    assertEquals("new-window", newWindow.path("action").asText());
    assertEquals("PUT", createRequest.path("method").asText());
    assertEquals(200, createRequest.path("status").asInt());
    JsonNode createBody = createRequest.path("body");
    JsonNode createResponse = createRequest.path("response");
    UUID newViewId = UUID.fromString(createResponse.path("viewId").asText());
    assertEquals(
        "/api/ide/environments/" + environmentId + "/views/" + newViewId,
        createRequest.path("path").asText());
    UUID newClaimId = UUID.fromString(createBody.path("claimId").asText());
    assertFalse(originalViewId.equals(newViewId), "New Window must create a distinct view");
    assertFalse(
        refreshed.path("claimId").asText().equals(newClaimId.toString()),
        "New Window must use a new claim");
    assertEquals("create", createBody.path("action").asText());
    assertEquals(browserSessionId.toString(), createBody.path("browserSessionId").asText());
    assertEquals(newViewId.toString(), createResponse.path("viewId").asText());
    assertEquals(daemonInstanceId, createResponse.path("daemonInstanceId").asText());
    assertEquals(browserSessionId.toString(), createResponse.path("browserSessionId").asText());

    JsonNode close = frame.path("actions").get(2);
    JsonNode closeRequest = close.path("request");
    assertEquals("close-workspace", close.path("action").asText());
    assertEquals("POST", closeRequest.path("method").asText());
    assertEquals(
        "/api/ide/environments/" + environmentId + "/views/" + originalViewId + "/close",
        closeRequest.path("path").asText());
    assertTrue(
        closeRequest.path("status").asInt() == 200 || closeRequest.path("status").asInt() == 204,
        "Close Workspace must succeed");
    JsonNode closeBody = closeRequest.path("body");
    assertEquals(browserSessionId.toString(), closeBody.path("browserSessionId").asText());
    assertEquals(bindingEpoch, closeBody.path("bindingEpoch").asText());
    assertEquals(daemonInstanceId, closeBody.path("expectedDaemonInstanceId").asText());
    assertFalse(closeBody.path("discard").asBoolean(), "Close Workspace must use normal close");

    List<EnvironmentIdeViewDTO> remainingViews =
        localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews();
    var original =
        remainingViews.stream()
            .filter(view -> originalViewId.toString().equals(view.getViewId()))
            .findFirst()
            .orElse(null);
    var created =
        remainingViews.stream()
            .filter(view -> newViewId.toString().equals(view.getViewId()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("New Window must remain in the Daemon snapshot"));
    assertTrue(
        original == null || "CLOSING".equals(original.getState().name()),
        "Close Workspace must remove or close the original managed view");
    assertEquals("OPEN", created.getState().name(), "the new managed view must remain open");
    assertEquals(daemonInstanceId, created.getDaemonInstanceId());
  }

  /** Open private Studio and IDE origins only for this LAN acceptance scenario. */
  private ServerConnector openStudioUiLanConnector() throws Exception {
    String host = STUDIO_UI_LAN_IPV4;
    if (host == null) {
      return null;
    }

    var server = ((JettyWebServer) webContext.getWebServer()).getServer();
    var http = new HttpConfiguration();
    // The browser runs on this host too. Do not expose the fixture to other LAN clients.
    http.addCustomizer(
        (request, headers) -> {
          if (!host.equals(getRemoteAddr(request))) {
            throw new HttpException.RuntimeException(403, "Local acceptance browser only");
          }
          return request;
        });
    var connector = new ServerConnector(server, new HttpConnectionFactory(http));
    connector.setHost(host);
    connector.setPort(0);
    server.addConnector(connector);
    try {
      connector.start();
      return connector;
    } catch (Exception e) {
      server.removeConnector(connector);
      throw e;
    }
  }

  private String createBrowserChatSpace(String title, String environmentId) throws IOException {
    return createChatSpace(title, environmentId, defaultAgentId());
  }

  private String createChatSpace(String title, String environmentId, UUID agentId)
      throws IOException {
    String chatSpaceId =
        postJson(
                "/api/chat-spaces",
                JsonMapper.builder().build().writeValueAsString(Map.of("title", title)),
                200)
            .path("id")
            .asText();
    shareChatSpaceAsset(chatSpaceId, "environments", environmentId);
    shareChatSpaceAsset(chatSpaceId, "agents", agentId.toString());
    return chatSpaceId;
  }

  private UUID defaultAgentId() {
    UUID adminId =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            UUID.class,
            WebAccountTestFixture.ADMIN_USERNAME);
    return jdbc.queryForObject(
        "select id from agent where owner_user_id = ? and name = 'default-assistant'",
        UUID.class,
        adminId);
  }

  private void shareChatSpaceAsset(String chatSpaceId, String assetPath, String assetId)
      throws IOException {
    Request request =
        new Request.Builder()
            .url(baseUrl() + "/api/chat-spaces/" + chatSpaceId + "/" + assetPath + "/" + assetId)
            .put(RequestBody.create("", JSON))
            .build();
    try (Response response = browser.newCall(request).execute()) {
      assertEquals(200, response.code(), "fixture must share ChatSpace " + assetPath);
    }
  }

  private static Map<String, String> nativeEntry(
      JsonNode opened, UUID viewId, long epoch, UUID claimId) {
    return Map.of(
        "entryUrl",
        opened.path("entryUrl").asText(),
        "viewId",
        viewId.toString(),
        "bindingEpoch",
        Long.toString(epoch),
        "claimId",
        claimId.toString());
  }

  private Map<String, Object> awaitNativeTiming(String scenario, long bindingMs) throws Exception {
    long navigationMs =
        browserDriver.await("native-workbench-ready").path("navigationToReadyMs").asLong(-1);
    assertTrue(navigationMs > 0, "native ready must include a positive navigation duration");
    return Map.of(
        "scenario",
        scenario,
        "claimToBindingMs",
        bindingMs,
        "navigationToNativeReadyMs",
        navigationMs);
  }

  private record CloseResult(int status, String body) {}

  private CloseResult normalCloseStatus(
      String environmentId, UUID viewId, UUID browserSessionId, long epoch) throws IOException {
    String body =
        "{\"browserSessionId\":\""
            + browserSessionId
            + "\",\"bindingEpoch\":\""
            + epoch
            + "\",\"expectedDaemonInstanceId\":\""
            + expectedDaemonInstance(viewId)
            + "\",\"discard\":false}";
    Request request =
        new Request.Builder()
            .url(
                baseUrl()
                    + "/api/ide/environments/"
                    + environmentId
                    + "/views/"
                    + viewId
                    + "/close")
            .post(RequestBody.create(body, JSON))
            .build();
    try (Response response =
        browser.newBuilder().readTimeout(90, TimeUnit.SECONDS).build().newCall(request).execute()) {
      return new CloseResult(response.code(), response.body().string());
    }
  }

  private String startEnvironmentAndDaemon() throws Exception {
    Path release = explicitCodeServerRelease();
    JsonNode created =
        postJson(
            "/api/platform/environments",
            "{\"name\":\"ide-acceptance-" + suffix() + "\",\"daemonConfig\":{}}",
            201);
    JsonNode card = created;
    String environmentId = card.path("id").asText();
    String version = card.path("version").asText();
    assertFalse(environmentId.isBlank(), "environment creation must return an id");
    assertFalse(version.isBlank(), "environment creation must return a version");
    DaemonBinary.BoundCard boundCard =
        DaemonBinary.bind(
            HttpClient.newHttpClient(),
            URI.create("http://127.0.0.1:" + port),
            adminCookieHeader(),
            environmentId,
            version);

    daemon = ProductionDaemonFixture.start(repoRoot(), release, boundCard, recordsDir());
    awaitReady(environmentId);
    return environmentId;
  }

  /** 在一次全新受管实例上观察真实工作台的随包配置；显式用户设置必须在 code-server 启动前写入。 */
  private ConfigurationObservation observeManagedWorkbenchConfiguration(
      String userSettings, String expectedTheme) throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));

    String environmentId = startEnvironmentAndDaemon();
    daemon.installConfigurationProbe(repoRoot());
    if (userSettings != null) {
      daemon.writeUserSettings(userSettings);
    }
    Path workspace = daemon.workspaceDirectory();
    initializeGitRepository(workspace);
    if (userSettings == null) {
      Files.writeString(workspace.resolve("editable.txt"), "initial text in workspace\n");
    }

    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    try (EventChannel events = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity identity = events.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID claimId = UUID.randomUUID();
      events.registerUsage(
          browserSessionId,
          1L,
          List.of(IntentView.create(environmentId, viewId, claimId, daemon.workspaceDirectory())),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, viewId, browserSessionId, identity, claimId);
      long bindingEpoch = Long.parseLong(opened.path("bindingEpoch").asText());

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              claimId,
              relayIdentity,
              Map.of("scenario", "configuration", "expectedTheme", expectedTheme)));
      browserDriver.await("workbench-ready");
      browserDriver.await("configuration-ready");
      JsonNode probe = readConfigurationProbe(workspace);
      browserDriver.proceed();
      if (userSettings == null) {
        browserDriver.await("explorer-ready-for-disk-write");
        // An out-of-band write does not notify the Workbench's file service.
        Files.writeString(
            workspace.resolve("refresh-from-disk.txt"), "created outside Workbench\n");
        browserDriver.proceed();
      }
      browserDriver.await("done");
      browserDriver.finish();
      browserDriver = null;
      return new ConfigurationObservation(probe, workspace);
    }
  }

  /** 读取真实扩展宿主导出的探针快照；文件和内容都在超时内等到。 */
  private JsonNode readConfigurationProbe(Path workspace) throws Exception {
    Path probeFile = workspace.resolve("config-probe.json");
    long deadline = System.nanoTime() + RECOVERY_TIMEOUT.toNanos();
    while (System.nanoTime() < deadline) {
      if (Files.isRegularFile(probeFile)) {
        JsonNode probe = JsonMapper.builder().build().readTree(Files.readString(probeFile));
        if (probe.path("snapshots").isObject() && probe.path("git").isObject()) {
          return probe;
        }
      }
      Thread.sleep(100);
    }
    throw new AssertionError("the configuration probe did not report a snapshot in time");
  }

  /** 在 workspace 中构造一个空仓库，供内置 Git 扩展自动发现；无需提交。 */
  private static void initializeGitRepository(Path workspace) throws IOException {
    Path git = Files.createDirectory(workspace.resolve(".git"));
    Files.createDirectories(git.resolve("refs/heads"));
    Files.createDirectories(git.resolve("refs/tags"));
    Files.createDirectories(git.resolve("objects/info"));
    Files.createDirectories(git.resolve("objects/pack"));
    Files.createDirectories(git.resolve("info"));
    Files.writeString(git.resolve("HEAD"), "ref: refs/heads/main\n", StandardCharsets.UTF_8);
    Files.writeString(
        git.resolve("config"),
        "[core]\n\trepositoryformatversion = 0\n\tfilemode = true\n\tbare = false\n"
            + "\tlogallrefupdates = true\n",
        StandardCharsets.UTF_8);
  }

  /** 显式用户设置：与随包默认值相反，且不触碰 git.autoRepositoryDetection。 */
  private static String explicitUserSettings() {
    return """
        {
          "workbench.colorTheme": "Light Modern",
          "window.density.editorTabHeight": "default",
          "chat.disableAIFeatures": false,
          "extensions.ignoreRecommendations": false,
          "files.watcherExclude": { "**": false },
          "task.autoDetect": "on",
          "npm.autoDetect": "on",
          "npm.fetchOnlinePackageInfo": true,
          "typescript.disableAutomaticTypeAcquisition": false
        }
        """;
  }

  private static void assertDefaultValue(JsonNode snapshots, String key, String expected) {
    JsonNode snapshot = snapshots.path(key);
    assertEquals(expected, snapshot.path("defaultValue").asText(), key + " defaultValue");
    assertEquals(expected, snapshot.path("effective").asText(), key + " effective value");
    assertFalse(snapshot.has("globalValue"), key + " must not have an explicit user value");
  }

  private static void assertContributedDefault(JsonNode snapshots, String key, String expected) {
    assertDefaultValue(snapshots, key, expected);
  }

  private static void assertContributedBooleanDefault(
      JsonNode snapshots, String key, boolean expected) {
    JsonNode snapshot = snapshots.path(key);
    assertEquals(expected, snapshot.path("defaultValue").asBoolean(), key + " defaultValue");
    assertEquals(expected, snapshot.path("effective").asBoolean(), key + " effective value");
    assertFalse(snapshot.has("globalValue"), key + " must not have an explicit user value");
  }

  private static void assertExplicitUserValue(
      JsonNode snapshots, String key, String defaultValue, String userValue) {
    JsonNode snapshot = snapshots.path(key);
    assertEquals(defaultValue, snapshot.path("defaultValue").asText(), key + " defaultValue");
    assertEquals(userValue, snapshot.path("globalValue").asText(), key + " explicit user value");
    assertEquals(userValue, snapshot.path("effective").asText(), key + " effective value");
  }

  private static void assertExplicitUserBoolean(
      JsonNode snapshots, String key, boolean defaultValue, boolean userValue) {
    JsonNode snapshot = snapshots.path(key);
    assertEquals(defaultValue, snapshot.path("defaultValue").asBoolean(), key + " defaultValue");
    assertEquals(userValue, snapshot.path("globalValue").asBoolean(), key + " explicit user value");
    assertEquals(userValue, snapshot.path("effective").asBoolean(), key + " effective value");
  }

  /** 内置 Git 扩展必须在两种配置情形下都自动发现真实仓库。 */
  private static void assertGitDiscoveryUnchanged(JsonNode probe, Path workspace)
      throws IOException {
    JsonNode git = probe.path("git");
    assertTrue(git.path("present").asBoolean(), "the built-in Git extension must be available");
    assertTrue(
        git.path("discovered").asBoolean(),
        "the built-in Git extension must discover the workspace");
    String root = workspace.toRealPath().toString();
    List<String> repositories = new ArrayList<>();
    git.path("repositories").forEach(repository -> repositories.add(repository.asText()));
    assertTrue(
        repositories.contains(root),
        "Git must report the opened workspace " + root + " but reported " + repositories);
  }

  private record ConfigurationObservation(JsonNode probe, Path workspace) {}

  private record BrowserRelayIdentity(String publicKey, String privateKey) {}

  private static BrowserRelayIdentity newBrowserRelayIdentity() throws GeneralSecurityException {
    byte[] scalar = new byte[32];
    new SecureRandom().nextBytes(scalar);
    NamedParameterSpec parameters = NamedParameterSpec.X25519;
    KeyFactory keyFactory = KeyFactory.getInstance("XDH");
    PrivateKey privateKey = keyFactory.generatePrivate(new XECPrivateKeySpec(parameters, scalar));
    PublicKey basePoint =
        keyFactory.generatePublic(new XECPublicKeySpec(parameters, BigInteger.valueOf(9)));
    KeyAgreement agreement = KeyAgreement.getInstance("XDH");
    agreement.init(privateKey);
    agreement.doPhase(basePoint, true);
    byte[] publicKey = agreement.generateSecret();
    Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
    return new BrowserRelayIdentity(
        encoder.encodeToString(publicKey), encoder.encodeToString(scalar));
  }

  private static String daemonWireConfig(JsonNode environmentConfig) throws IOException {
    Map<String, JsonNode> config = new LinkedHashMap<>();
    for (String key : List.of("bashExecutable", "lsp", "proxyUrl")) {
      JsonNode value = environmentConfig.path(key);
      if (!value.isMissingNode() && !value.isNull()) {
        config.put(key, value);
      }
    }
    return JsonMapper.builder().build().writeValueAsString(config);
  }

  private Map<String, Object> browserConfiguration(
      Path playwright,
      String environmentId,
      UUID browserSessionId,
      Path workspace,
      JsonNode opened,
      UUID viewId,
      UUID claimId,
      BrowserRelayIdentity relayIdentity,
      Map<String, Object> extra)
      throws IOException {
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("playwrightModule", playwright.toString());
    config.put("baseUrl", baseUrl());
    config.put("accountCookie", adminCookieHeader());
    config.put("environmentId", environmentId);
    config.put("browserSessionId", browserSessionId.toString());
    config.put("workspaceDirectory", workspace.toString());
    config.put("browserTempDirectory", browserTempDir.toString());
    config.put("entryUrl", opened.path("entryUrl").asText());
    config.put("viewId", viewId.toString());
    config.put("bindingEpoch", opened.path("bindingEpoch").asText());
    config.put("claimId", claimId.toString());
    config.put("browserPublicKey", relayIdentity.publicKey());
    config.put("browserPrivateKey", relayIdentity.privateKey());
    config.put(
        "eventUrl",
        MuxWebSocketTestClient.withCurrentBuild(
                URI.create(webSocketUrl(ClientWebSocketHandler.PATH)))
            .toString());
    Map<String, Object> daemonTarget = new LinkedHashMap<>();
    daemonTarget.put("environmentId", environmentId);
    daemonTarget.put("daemonInstanceId", opened.path("daemonInstanceId").asText());
    daemonTarget.put("daemonPublicKey", opened.path("daemonPublicKey").asText());
    if (!opened.path("p2p").isNull()) {
      daemonTarget.put("p2p", opened.path("p2p"));
    }
    config.put("daemonTarget", daemonTarget);
    config.putAll(extra);
    return config;
  }

  private String baseUrl() {
    return "http://localhost:" + port;
  }

  private static String ideOrigin() {
    String host = STUDIO_UI_LAN_IPV4 == null ? "localhost" : STUDIO_UI_LAN_IPV4;
    return "http://" + host + ":" + IDE_ORIGIN_PORT;
  }

  private static String validatedStudioUiLanIpv4() {
    String host = System.getProperty(STUDIO_UI_LAN_IPV4_PROPERTY);
    if (host == null) {
      return null;
    }
    if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
      throw new ExceptionInInitializerError("LAN IPv4 must be a literal");
    }
    try {
      InetAddress address = InetAddress.getByName(host);
      if (!(address instanceof Inet4Address)
          || !host.equals(address.getHostAddress())
          || !address.isSiteLocalAddress()
          || NetworkInterface.getByInetAddress(address) == null) {
        throw new ExceptionInInitializerError(
            "LAN IPv4 must be an RFC1918 address assigned to this host");
      }
    } catch (IOException failure) {
      throw new ExceptionInInitializerError("LAN IPv4 is not assigned to this host");
    }
    return host;
  }

  private String webSocketUrl(String path) {
    return "ws://localhost:" + port + path;
  }

  private EventChannel connectEventChannel(String url) throws Exception {
    return EventChannel.connect(HttpClient.newHttpClient(), url, adminCookieHeader(), baseUrl());
  }

  private static int reserveLoopbackPort() {
    try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    } catch (IOException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static String suffix() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private void awaitReady(String environmentId) throws Exception {
    awaitReady(environmentId, null, 0);
  }

  private void awaitReady(String environmentId, UUID viewId, long bindingEpoch) throws Exception {
    long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
    String lastStatus = "unknown";
    boolean ideCapabilityReady = false;
    EnvironmentId id = EnvironmentId.parse(environmentId);
    while (System.nanoTime() < deadline) {
      assertTrue(
          daemon.alive(), "the daemon process exited before READY; see " + daemon.stderrLog());
      JsonNode card = getJson("/api/platform/environments/" + environmentId);
      lastStatus = card.path("status").asText("unknown");
      ideCapabilityReady = daemonServer.local(id).isPresent();
      if ("READY".equals(lastStatus)
          && ideCapabilityReady
          && (viewId == null || daemon.bridgeAttached(viewId, bindingEpoch))) {
        return;
      }
      Thread.sleep(200);
    }
    throw new AssertionError(
        "the daemon did not reach IDE readiness (last status: "
            + lastStatus
            + ", IDE capability ready: "
            + ideCapabilityReady
            + ", required bridge view: "
            + viewId
            + "); daemon logs: "
            + daemon.stdoutLog()
            + " / "
            + daemon.stderrLog());
  }

  private String expectedDaemonInstance(UUID viewId) {
    String daemonInstance = daemonInstances.get(viewId);
    assertFalse(
        daemonInstance == null || daemonInstance.isBlank(),
        "close/change must use the daemon instance returned by OPEN_VIEW");
    return daemonInstance;
  }

  private String openViewBody(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode)
      throws IOException {
    return openViewBody(environmentId, viewId, browserSessionId, identity, claimId, mode, null);
  }

  private String openViewBody(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode,
      Long expectedEpochOverride)
      throws IOException {
    return openViewBody(
        environmentId,
        viewId,
        browserSessionId,
        identity,
        claimId,
        mode,
        expectedEpochOverride,
        daemon.workspaceDirectory());
  }

  private String openViewBody(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode,
      Long expectedEpochOverride,
      Path directory)
      throws IOException {
    AcknowledgedIntent acknowledged = IntentRevisions.require(identity, viewId, claimId);
    IntentView registered = acknowledged.view();
    if (registered.bindingEpoch() != null) {
      throw new AssertionError("open requires a pending action in the WebSocket acknowledgement");
    }
    StringBuilder body =
        new StringBuilder("{\"browserSessionId\":\"")
            .append(browserSessionId)
            .append("\",\"eventNodeId\":\"")
            .append(identity.eventNodeId())
            .append("\",\"connectionId\":\"")
            .append(identity.connectionId())
            .append("\",\"claimId\":\"")
            .append(claimId)
            .append("\",\"intentRevision\":\"")
            .append(acknowledged.revision())
            .append('"');
    if (registered.openIntent() instanceof IdeOpenIntent.Create create) {
      assertEquals("create", mode, "action must match its frozen WebSocket intent");
      assertEquals(directory == null ? null : directory.toString(), create.directory());
      body.append(",\"action\":\"create\"");
      if (create.directory() != null) {
        body.append(",\"directory\":\"").append(create.directory()).append('"');
      }
    } else if (registered.openIntent() instanceof IdeOpenIntent.Resume resume) {
      assertEquals("resume", mode, "action must match its frozen WebSocket intent");
      if (expectedEpochOverride != null) {
        assertEquals(expectedEpochOverride.longValue(), resume.expectedBindingEpoch());
      }
      body.append(",\"action\":\"resume\",\"expectedDaemonInstanceId\":\"")
          .append(resume.expectedDaemonInstanceId())
          .append("\",\"expectedBindingEpoch\":\"")
          .append(resume.expectedBindingEpoch())
          .append('"');
    } else if (registered.openIntent() instanceof IdeOpenIntent.Recover recover) {
      assertEquals("recover", mode, "action must match its frozen WebSocket intent");
      appendRecoverFields(body, recover);
    } else {
      throw new AssertionError("unsupported frozen open intent: " + registered.openIntent());
    }
    return body.append('}').toString();
  }

  private static void appendRecoverFields(StringBuilder body, IdeOpenIntent.Recover recover) {
    body.append(",\"action\":\"recover\",\"originalClaimId\":\"")
        .append(recover.originalClaimId())
        .append("\",\"originalEventNodeId\":\"")
        .append(recover.originalConnection().eventNodeId())
        .append("\",\"originalConnectionId\":\"")
        .append(recover.originalConnection().connectionId())
        .append("\",\"expectedDaemonInstanceId\":\"")
        .append(recover.expectedDaemonInstanceId())
        .append("\",\"expectedBindingEpoch\":\"")
        .append(recover.expectedBindingEpoch())
        .append('"');
  }

  /** Uses the caller's ACK and the original binding fence; recovery must not issue an entry. */
  private JsonNode recoverView(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventChannel caller,
      long revision,
      EventIdentity original,
      UUID originalClaim,
      String daemonInstance,
      long bindingEpoch)
      throws Exception {
    UUID recoverClaim = UUID.randomUUID();
    var intent =
        new IdeOpenIntent.Recover(
            originalClaim,
            new ConnectionIdentity(
                UUID.fromString(original.eventNodeId()), UUID.fromString(original.connectionId())),
            UUID.fromString(daemonInstance),
            bindingEpoch);
    caller.registerUsage(
        browserSessionId,
        revision,
        List.of(new IntentView(environmentId, viewId, recoverClaim, null, intent)));
    try (Response response =
        postOpenView(
            environmentId,
            viewId,
            browserSessionId,
            caller.identity,
            recoverClaim,
            "recover",
            daemon.workspaceDirectory())) {
      String text = response.body().string();
      assertEquals(200, response.code(), "recover PUT must succeed: " + text);
      JsonNode view = JsonMapper.builder().build().readTree(text);
      assertTrue(view.path("requiresResume").asBoolean());
      assertTrue(view.path("entryUrl").isNull(), "cross-channel recovery must not issue an entry");
      return view;
    }
  }

  private static void assertCurrentSnapshot(
      JsonNode view,
      UUID viewId,
      UUID browserSessionId,
      long bindingEpoch,
      String workspacePath,
      String directory) {
    assertEquals(viewId.toString(), view.path("viewId").asText(), "snapshot viewId");
    assertEquals(
        browserSessionId.toString(),
        view.path("browserSessionId").asText(),
        "snapshot browserSessionId");
    assertEquals(Long.toString(bindingEpoch), view.path("bindingEpoch").asText(), "snapshot epoch");
    assertEquals(workspacePath, view.path("workspacePath").asText(), "snapshot workspacePath");
    assertEquals(directory, view.path("directory").asText(), "snapshot directory");
    assertEquals("OPEN", view.path("state").asText(), "snapshot state");
  }

  private JsonNode openView(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId)
      throws IOException {
    return openView(environmentId, viewId, browserSessionId, identity, claimId, "create");
  }

  private JsonNode openView(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode)
      throws IOException {
    return openView(
        environmentId,
        viewId,
        browserSessionId,
        identity,
        claimId,
        mode,
        daemon.workspaceDirectory());
  }

  private JsonNode openView(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode,
      Path directory)
      throws IOException {
    Response response =
        postOpenView(environmentId, viewId, browserSessionId, identity, claimId, mode, directory);
    try (response) {
      String text = response.body().string();
      assertEquals(200, response.code(), "OPEN_VIEW (" + mode + ") must succeed: " + text);
      JsonNode result = JsonMapper.builder().build().readTree(text);
      String daemonInstanceId = result.path("daemonInstanceId").asText();
      daemonInstances.put(viewId, daemonInstanceId);
      if (daemon != null) {
        daemon.recordView(viewId, daemonInstanceId);
      }
      bindingEpochs.put(viewId, Long.parseLong(result.path("bindingEpoch").asText()));
      return result;
    }
  }

  /**
   * 用同一 claim/原请求重放一次 CREATE：Daemon 不得分配新 epoch，但会签发新的旧 epoch 入口票据。
   *
   * <p>保留该票据而不消费，用于验证接管后未消费的旧 token 也不能再授权。
   */
  private String reissueOpenEntry(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      long expectedEpoch,
      String expectedDaemonInstance)
      throws IOException {
    String body =
        openViewBody(environmentId, viewId, browserSessionId, identity, claimId, "create", 0L);
    Response response =
        browser
            .newCall(
                new Request.Builder()
                    .url(baseUrl() + "/api/ide/environments/" + environmentId + "/views/" + viewId)
                    .put(RequestBody.create(body, JSON))
                    .build())
            .execute();
    try (response) {
      String text = response.body().string();
      assertEquals(200, response.code(), "an OPEN_VIEW replay must succeed: " + text);
      JsonNode replay = JsonMapper.builder().build().readTree(text);
      assertEquals(
          Long.toString(expectedEpoch),
          replay.path("bindingEpoch").asText(),
          "same-claim replay must not allocate a new binding epoch");
      assertEquals(expectedDaemonInstance, replay.path("daemonInstanceId").asText());
      String entryUrl = replay.path("entryUrl").asText();
      assertFalse(entryUrl.isBlank(), "an OPEN_VIEW replay must issue a fresh entry ticket");
      return entryUrl;
    }
  }

  private Response postOpenView(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode)
      throws IOException {
    return postOpenView(
        environmentId,
        viewId,
        browserSessionId,
        identity,
        claimId,
        mode,
        daemon.workspaceDirectory());
  }

  private Response postOpenView(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode,
      Path directory)
      throws IOException {
    return browser
        .newCall(
            new Request.Builder()
                .url(baseUrl() + "/api/ide/environments/" + environmentId + "/views/" + viewId)
                .put(
                    RequestBody.create(
                        openViewBody(
                            environmentId,
                            viewId,
                            browserSessionId,
                            identity,
                            claimId,
                            mode,
                            null,
                            directory),
                        JSON))
                .build())
        .execute();
  }

  private void closeView(
      String environmentId, UUID viewId, UUID browserSessionId, long bindingEpoch)
      throws IOException {
    String body =
        "{\"browserSessionId\":\""
            + browserSessionId
            + "\",\"bindingEpoch\":\""
            + bindingEpoch
            + "\",\"expectedDaemonInstanceId\":\""
            + expectedDaemonInstance(viewId)
            + "\",\"discard\":true}";
    Response response =
        browser
            .newCall(
                new Request.Builder()
                    .url(
                        baseUrl()
                            + "/api/ide/environments/"
                            + environmentId
                            + "/views/"
                            + viewId
                            + "/close")
                    .post(RequestBody.create(body, JSON))
                    .build())
            .execute();
    try (response) {
      String text = response.body().string();
      assertTrue(
          response.code() == 200 || response.code() == 204,
          "closing the view must succeed (status " + response.code() + "): " + text);
    }
  }

  private Response deleteView(
      String environmentId, UUID viewId, UUID browserSessionId, long bindingEpoch)
      throws IOException {
    String body =
        "{\"browserSessionId\":\""
            + browserSessionId
            + "\",\"bindingEpoch\":\""
            + bindingEpoch
            + "\",\"expectedDaemonInstanceId\":\""
            + expectedDaemonInstance(viewId)
            + "\",\"discard\":true}";
    return browser
        .newCall(
            new Request.Builder()
                .url(
                    baseUrl()
                        + "/api/ide/environments/"
                        + environmentId
                        + "/views/"
                        + viewId
                        + "/close")
                .post(RequestBody.create(body, JSON))
                .build())
        .execute();
  }

  private void awaitViewReleased(String environmentId, UUID viewId) throws Exception {
    awaitViewReleased(environmentId, viewId, RECOVERY_TIMEOUT);
  }

  private void awaitViewReleased(String environmentId, UUID viewId, Duration timeout)
      throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    boolean released = false;
    while (System.nanoTime() < deadline) {
      assertTrue(
          daemon.alive(), "the daemon exited before releasing the view; see " + daemon.stderrLog());
      try {
        released =
            localIdeService.listViews(EnvironmentId.parse(environmentId)).getViews().stream()
                .noneMatch(view -> viewId.toString().equals(view.getViewId()));
      } catch (RuntimeException unavailable) {
        released = false;
      }
      if (released) {
        return;
      }
      Thread.sleep(200);
    }
    throw new AssertionError("the daemon never released view " + viewId);
  }

  private void assertViewRejected(
      String environmentId, UUID viewId, String cookieValue, String message) throws IOException {
    Response response =
        browser
            .newCall(
                new Request.Builder()
                    .url(ideOrigin() + "/ide/" + environmentId + "/" + viewId + "/")
                    .header("Cookie", "kk_ide_session=" + cookieValue)
                    .header("Sec-Fetch-Site", "same-origin")
                    .get()
                    .build())
            .execute();
    try (response) {
      assertTrue(response.code() >= 400, message + " (status " + response.code() + ")");
    }
  }

  /** 旧 epoch 的入口票据不能在接管后换取新 cookie。 */
  private void assertEntryRejected(String entryUrl) throws IOException {
    Response response =
        browser.newCall(new Request.Builder().url(entryUrl).get().build()).execute();
    try (response) {
      assertTrue(
          response.code() >= 400,
          "the old bootstrap ticket must be rejected (status " + response.code() + ")");
      assertNull(
          response.header("Set-Cookie"),
          "the old bootstrap ticket must not issue another session cookie");
    }
  }

  /** 消费一次性 bootstrap 票据，断言 Path 限定的 HttpOnly cookie，并返回 cookie 值。 */
  private String bootstrap(String environmentId, UUID viewId, String entryUrl) throws IOException {
    Response response;
    try {
      response = browser.newCall(new Request.Builder().url(entryUrl).get().build()).execute();
    } catch (IOException error) {
      throw new IOException(
          "the bootstrap request failed (" + error.getClass().getSimpleName() + ")");
    }
    try (response) {
      assertEquals(303, response.code(), "the bootstrap entry must return 303 redirect");
      String expectedPath = "/ide/" + environmentId + "/" + viewId + "/";
      String setCookie = response.header("Set-Cookie");
      assertNotNull(setCookie, "the bootstrap entry must set a session cookie");
      assertTrue(setCookie.startsWith("kk_ide_session="), "cookie name must be kk_ide_session");
      assertTrue(
          setCookie.contains("Path=" + expectedPath),
          "the cookie must be path-scoped to " + expectedPath);
      assertTrue(
          setCookie.toLowerCase().contains("httponly"), "the cookie must be marked HttpOnly");

      int separator = setCookie.indexOf('=');
      int end = setCookie.indexOf(';', separator);
      String value = setCookie.substring(separator + 1, end < 0 ? setCookie.length() : end);
      assertFalse(value.isBlank(), "the bootstrap cookie must carry a non-blank value");
      return value;
    }
  }

  private String fetchView(String environmentId, UUID viewId, String cookieValue, String suffix)
      throws IOException {
    Response response = fetchViewResponse(environmentId, viewId, cookieValue, suffix);
    try (response) {
      String text = response.body().string();
      assertEquals(200, response.code(), "the view data plane must serve " + suffix);
      return text;
    }
  }

  private Response fetchViewResponse(
      String environmentId, UUID viewId, String cookieValue, String suffix) throws IOException {
    return browser
        .newCall(
            new Request.Builder()
                .url(ideOrigin() + "/ide/" + environmentId + "/" + viewId + suffix)
                .header("Cookie", "kk_ide_session=" + cookieValue)
                .header("Sec-Fetch-Site", "same-origin")
                .get()
                .build())
        .execute();
  }

  private void assertIdeWebSocketUpgradeRejected(
      String environmentId, UUID viewId, String cookieValue) throws IOException {
    Request request =
        new Request.Builder()
            .url(ideOrigin() + "/ide/" + environmentId + "/" + viewId + "/")
            .header("Cookie", "kk_ide_session=" + cookieValue)
            .header("Origin", ideOrigin())
            .header("Connection", "Upgrade")
            .header("Upgrade", "websocket")
            .header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
            .header("Sec-WebSocket-Version", "13")
            .get()
            .build();
    try (Response response = browser.newCall(request).execute()) {
      assertEquals(404, response.code(), "the IDE origin must reject direct WebSocket upgrades");
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class IdeOriginConnectorConfiguration {

    @Bean
    JettyServerCustomizer ideOriginConnector() {
      return server -> {
        String host = STUDIO_UI_LAN_IPV4 == null ? "127.0.0.1" : STUDIO_UI_LAN_IPV4;
        ServerConnector connector;
        if (STUDIO_UI_LAN_IPV4 == null) {
          connector = new ServerConnector(server);
        } else {
          var http = new HttpConfiguration();
          http.addCustomizer(
              (request, headers) -> {
                if (!host.equals(getRemoteAddr(request))) {
                  throw new HttpException.RuntimeException(403, "Local acceptance browser only");
                }
                return request;
              });
          connector = new ServerConnector(server, new HttpConnectionFactory(http));
        }
        connector.setHost(host);
        connector.setPort(IDE_ORIGIN_PORT);
        server.addConnector(connector);
      };
    }
  }

  private JsonNode getJson(String path) throws IOException {
    Response response =
        browser.newCall(new Request.Builder().url(baseUrl() + path).get().build()).execute();
    try (response) {
      return JsonMapper.builder().build().readTree(response.body().string());
    }
  }

  private JsonNode postJson(String path, String body, int expectedStatus) throws IOException {
    Response response =
        browser
            .newCall(
                new Request.Builder()
                    .url(baseUrl() + path)
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .post(RequestBody.create(body, JSON))
                    .build())
            .execute();
    try (response) {
      String text = response.body().string();
      assertEquals(expectedStatus, response.code(), "POST " + path + ": " + text);
      return JsonMapper.builder().build().readTree(text);
    }
  }

  private Path explicitPlaywrightModule() {
    String configured = System.getProperty(PLAYWRIGHT_MODULE_PROPERTY);
    assumeTrue(
        configured != null && !configured.isBlank(),
        "Playwright acceptance is opt-in: configure -D"
            + PLAYWRIGHT_MODULE_PROPERTY
            + "=<path-to-@playwright/test>");
    Path module = Path.of(configured).toAbsolutePath().normalize();
    assertTrue(
        Files.isDirectory(module) || Files.isRegularFile(module),
        "the configured Playwright module path does not exist: " + module);
    return module;
  }

  private Path explicitCodeServerRelease() {
    String configured = System.getProperty(CODE_SERVER_RELEASE_PROPERTY);
    assertNotNull(configured, "explicit code-server release path is required");
    Path release = Path.of(configured).toAbsolutePath().normalize();
    assertTrue(
        Files.isDirectory(release),
        "the explicitly configured code-server release directory is missing: " + release);
    assertTrue(
        Files.isRegularFile(release.resolve("out").resolve("node").resolve("entry.js")),
        "the configured code-server release has no out/node/entry.js: " + release);
    assertTrue(
        Files.isExecutable(release.resolve("lib").resolve("node")),
        "the configured code-server release has no executable lib/node: " + release);
    return release;
  }

  private Path nodeBinary() {
    String configured = System.getProperty(NODE_BINARY_PROPERTY);
    assertNotNull(
        configured,
        "explicit Node 24 binary path is required: -Dkk-studio.it.ide.node=<absolute-node-path>");
    assertFalse(configured.isBlank(), "the explicitly configured Node 24 binary path is blank");
    Path binary = Path.of(configured).toAbsolutePath().normalize();
    assertTrue(Files.isExecutable(binary), "the Node 24 binary is not executable: " + binary);
    return binary;
  }

  private static Path repoRoot() {
    Path current = Path.of("").toAbsolutePath().normalize();
    while (current != null) {
      if (Files.isDirectory(current.resolve("environment"))
          && Files.isDirectory(current.resolve("server/web"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new IllegalStateException("cannot locate the repository root from the module directory");
  }

  private Path recordsDir() throws IOException {
    if (testRecordsDir == null) {
      String configured = System.getProperty(RECORDS_DIR_PROPERTY);
      if (configured != null && !configured.isBlank()) {
        Path records = Path.of(configured).toAbsolutePath().normalize();
        Files.createDirectories(records);
        Files.setPosixFilePermissions(records, PosixFilePermissions.fromString("rwx------"));
        testRecordsDir = records;
      } else {
        testRecordsDir = Files.createTempDirectory("kk-ide-records-");
        Files.setPosixFilePermissions(testRecordsDir, PosixFilePermissions.fromString("rwx------"));
      }
    }
    return testRecordsDir;
  }

  private record EventIdentity(String eventNodeId, String connectionId) {}

  private record IntentRevisionKey(
      String eventNodeId, String connectionId, UUID viewId, UUID claimId) {}

  private record AcknowledgedIntent(long revision, IntentView view) {}

  private static final class IntentRevisions {
    private static final Map<IntentRevisionKey, AcknowledgedIntent> ACKNOWLEDGED =
        new ConcurrentHashMap<>();

    private static void clear(EventIdentity identity) {
      ACKNOWLEDGED
          .keySet()
          .removeIf(
              key ->
                  key.eventNodeId().equals(identity.eventNodeId())
                      && key.connectionId().equals(identity.connectionId()));
    }

    private static void accept(EventIdentity identity, IntentView view, long revision) {
      if (view.openIntent() != null) {
        ACKNOWLEDGED.put(
            new IntentRevisionKey(
                identity.eventNodeId(), identity.connectionId(), view.viewId(), view.claimId()),
            new AcknowledgedIntent(revision, view));
      }
    }

    private static AcknowledgedIntent require(EventIdentity identity, UUID viewId, UUID claimId) {
      AcknowledgedIntent acknowledged =
          ACKNOWLEDGED.get(
              new IntentRevisionKey(
                  identity.eventNodeId(), identity.connectionId(), viewId, claimId));
      assertNotNull(
          acknowledged,
          "open requires the exact acknowledged frozen action for this physical event connection");
      return acknowledged;
    }
  }

  private record IntentView(
      String environmentId,
      UUID viewId,
      UUID claimId,
      Long bindingEpoch,
      IdeOpenIntent openIntent) {
    private IntentView(String environmentId, UUID viewId, UUID claimId, Long bindingEpoch) {
      this(
          environmentId,
          viewId,
          claimId,
          bindingEpoch,
          bindingEpoch == null ? new IdeOpenIntent.Create(null) : null);
    }

    private static IntentView create(
        String environmentId, UUID viewId, UUID claimId, Path directory) {
      return new IntentView(
          environmentId,
          viewId,
          claimId,
          null,
          new IdeOpenIntent.Create(directory == null ? null : directory.toString()));
    }

    private static IntentView resume(
        String environmentId,
        UUID viewId,
        UUID claimId,
        String daemonInstanceId,
        long bindingEpoch) {
      return new IntentView(
          environmentId,
          viewId,
          claimId,
          null,
          new IdeOpenIntent.Resume(UUID.fromString(daemonInstanceId), bindingEpoch));
    }
  }

  private static final class EventChannel implements AutoCloseable {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private MuxWebSocketTestClient socket;
    private EventIdentity identity;

    static EventChannel connect(HttpClient client, String url, String cookie, String origin)
        throws Exception {
      EventChannel channel = new EventChannel();
      channel.socket = MuxWebSocketTestClient.connect(client, URI.create(url), cookie, origin);
      return channel;
    }

    EventIdentity awaitConnected() throws Exception {
      JsonNode frame = awaitFrame();
      assertEquals("connected", frame.path("type").asText(), "the first event frame must connect");
      identity =
          new EventIdentity(
              frame.path("eventNodeId").asText(), frame.path("connectionId").asText());
      return identity;
    }

    void registerUsage(UUID browserSessionId, long revision, List<IntentView> views)
        throws Exception {
      registerUsage(browserSessionId, revision, views, "A".repeat(43));
    }

    void registerUsage(
        UUID browserSessionId, long revision, List<IntentView> views, String publicKey)
        throws Exception {
      assertNotNull(identity, "the physical event connection must be established before usage");
      IntentRevisions.clear(identity);
      StringBuilder builder = new StringBuilder();
      builder.append("{\"type\":\"ide-use\",\"browserSessionId\":\"").append(browserSessionId);
      builder
          .append("\",\"revision\":\"")
          .append(revision)
          .append("\",\"publicKey\":\"")
          .append(publicKey)
          .append("\",\"views\":[");
      for (int index = 0; index < views.size(); index++) {
        IntentView view = views.get(index);
        if (index > 0) {
          builder.append(',');
        }
        builder
            .append("{\"environmentId\":\"")
            .append(view.environmentId())
            .append("\",\"viewId\":\"")
            .append(view.viewId())
            .append("\",\"claimId\":\"")
            .append(view.claimId())
            .append('"');
        if (view.bindingEpoch() != null) {
          builder.append(",\"bindingEpoch\":\"").append(view.bindingEpoch()).append('"');
        } else if (view.openIntent() instanceof IdeOpenIntent.Create create) {
          builder.append(",\"action\":\"create\"");
          if (create.directory() != null) {
            builder.append(",\"directory\":\"").append(create.directory()).append('"');
          }
        } else if (view.openIntent() instanceof IdeOpenIntent.Resume resume) {
          builder
              .append(",\"action\":\"resume\",\"expectedDaemonInstanceId\":\"")
              .append(resume.expectedDaemonInstanceId())
              .append("\",\"expectedBindingEpoch\":\"")
              .append(resume.expectedBindingEpoch())
              .append('"');
        } else if (view.openIntent() instanceof IdeOpenIntent.Recover recover) {
          appendRecoverFields(builder, recover);
        } else {
          throw new AssertionError(
              "unsupported frozen WebSocket open intent: " + view.openIntent());
        }
        builder.append('}');
      }
      builder.append("]}");
      socket.sendText(builder.toString());
      JsonNode ack = awaitUsageAck();
      assertEquals(
          "ide-use-accepted",
          ack.path("type").asText(),
          "the ide-use frame must be accepted: " + ack);
      assertEquals(Long.toString(revision), ack.path("revision").asText());
      JsonNode acknowledged = ack.path("intents");
      long expectedIntentCount = views.stream().filter(view -> view.openIntent() != null).count();
      assertEquals(
          expectedIntentCount, acknowledged.size(), "ack must identify all pending actions");
      for (JsonNode intent : acknowledged) {
        UUID viewId = UUID.fromString(intent.path("viewId").asText());
        UUID claimId = UUID.fromString(intent.path("claimId").asText());
        IntentView registered =
            views.stream()
                .filter(view -> view.viewId().equals(viewId) && view.claimId().equals(claimId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("ack named an unregistered open intent"));
        assertNotNull(registered.openIntent(), "ack entries must refer to pending frozen actions");
        IntentRevisions.accept(
            identity, registered, Long.parseLong(intent.path("intentRevision").asText()));
      }
    }

    private JsonNode awaitUsageAck() throws Exception {
      long deadline = System.nanoTime() + FRAME_TIMEOUT.toNanos();
      JsonNode frame;
      do {
        long remaining = deadline - System.nanoTime();
        assertTrue(remaining > 0, "the event channel produced no ide-use acknowledgement");
        frame = mapper.readTree(socket.nextText());
      } while ("heartbeat".equals(frame.path("type").asText()));
      return frame;
    }

    private JsonNode awaitFrame() throws Exception {
      return mapper.readTree(socket.nextText());
    }

    @Override
    public void close() throws Exception {
      socket.close();
    }
  }

  /** 拥有 Node/Chromium 进程并使用不含敏感数据的行协议同步执行状态。 */
  private static final class BrowserDriver implements AutoCloseable {
    private final Process process;
    private final BufferedReader output;
    private final BufferedWriter input;
    private final Path stderrLog;
    private final Set<ProcessHandle> owned = new LinkedHashSet<>();
    private final ExecutorService reader =
        Executors.newSingleThreadExecutor(
            task -> {
              Thread thread = new Thread(task, "ide-browser-events");
              thread.setDaemon(true);
              return thread;
            });
    private final JsonMapper mapper = JsonMapper.builder().build();
    private String stage = "starting";

    private BrowserDriver(Process process, Path stderrLog) {
      this.process = process;
      this.stderrLog = stderrLog;
      this.output =
          new BufferedReader(
              new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
      this.input =
          new BufferedWriter(
              new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
    }

    static BrowserDriver start(Path node, Path records) throws IOException {
      return start(node, records, "ide-production-browser.mjs");
    }

    static BrowserDriver start(Path node, Path records, String driver) throws IOException {
      Path script =
          repoRoot()
              .resolve("server/web/src/test/resources/fun/fengwk/kkstudio/web/environment/ide")
              .resolve(driver);
      Path log = Files.createTempFile(records, "ide-browser-", ".err.log");
      Files.setPosixFilePermissions(log, PosixFilePermissions.fromString("rw-------"));
      ProcessBuilder builder = new ProcessBuilder(node.toString(), script.toString());
      builder.redirectError(log.toFile());
      builder.environment().put("no_proxy", "127.0.0.1,localhost,::1");
      builder.environment().put("NO_PROXY", "127.0.0.1,localhost,::1");
      return new BrowserDriver(builder.start(), log);
    }

    void send(Object value) throws IOException {
      input.write(mapper.writeValueAsString(value));
      input.newLine();
      input.flush();
    }

    void proceed() throws IOException {
      send(Map.of("continue", true));
    }

    JsonNode await(String expected) throws Exception {
      while (true) {
        Future<String> line = reader.submit(output::readLine);
        String event = line.get(120, TimeUnit.SECONDS);
        captureDescendants();
        if (event == null) {
          throw new AssertionError("browser driver exited during " + stage + "; see " + stderrLog);
        }
        JsonNode frame;
        try {
          frame = mapper.readTree(event);
        } catch (RuntimeException error) {
          throw new AssertionError("invalid browser driver event at " + stage);
        }
        String type = safeLabel(frame.path("event").asText());
        if ("stage".equals(type)) {
          stage = safeLabel(frame.path("stage").asText());
          continue;
        }
        if ("failure".equals(type)) {
          String detail = safeLabel(frame.path("detail").asText());
          String stagingHint =
              "StudioSpaNotStaged".equals(detail)
                  ? ": Build the Studio SPA with the distribution profile, then run "
                      + "`cp -a web/target/classes/static/. web/target/test-classes/static/` "
                      + "from the repository root"
                  : "";
          throw new AssertionError(
              "browser driver failed at "
                  + safeLabel(frame.path("stage").asText())
                  + " ("
                  + detail
                  + ")"
                  + stagingHint
                  + "; see "
                  + stderrLog);
        }
        assertEquals(expected, type, "unexpected browser driver event at " + stage);
        return frame;
      }
    }

    private static String safeLabel(String value) {
      return value.matches("[A-Za-z0-9_-]{1,60}") ? value : "invalid";
    }

    void finish() throws Exception {
      input.close();
      assertTrue(process.waitFor(30, TimeUnit.SECONDS), "browser driver must exit after closing");
      assertEquals(0, process.exitValue(), "browser driver must exit cleanly; see " + stderrLog);
    }

    private void captureDescendants() {
      owned.addAll(process.toHandle().descendants().toList());
    }

    @Override
    public void close() {
      List<String> unresolved = new ArrayList<>();
      try {
        captureDescendants();
      } catch (RuntimeException failure) {
        unresolved.add("browser descendant snapshot failed");
      }
      // 先终止进程解除 readLine 的管道读取，再关闭持有同一锁的 BufferedReader。
      if (ProductionDaemonFixture.stopProcess(process)
          != ProductionDaemonFixture.ExitOutcome.EXITED) {
        unresolved.add("browser driver exit is unconfirmed");
      }
      unresolved.addAll(ProductionDaemonFixture.terminateOwnedDescendants(new ArrayList<>(owned)));
      reader.shutdownNow();
      try {
        input.close();
      } catch (IOException failure) {
        unresolved.add("browser command pipe close failed");
      }
      if (!process.isAlive()) {
        try {
          output.close();
        } catch (IOException failure) {
          unresolved.add("browser event pipe close failed");
        }
      }
      if (!unresolved.isEmpty()) {
        throw new IllegalStateException(
            "browser resources were not fully released: " + String.join("; ", unresolved));
      }
    }
  }

  private static void deleteTree(Path path) throws IOException {
    if (Files.notExists(path)) {
      return;
    }
    try (var stream = Files.walk(path)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
              });
    }
  }
}
