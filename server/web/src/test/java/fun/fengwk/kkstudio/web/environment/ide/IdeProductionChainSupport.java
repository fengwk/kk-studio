package fun.fengwk.kkstudio.web.environment.ide;

import static org.eclipse.jetty.server.Request.getRemoteAddr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jetty.JettyServerCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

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

@Import(IdeProductionChainSupport.IdeOriginConnectorConfiguration.class)
@TestPropertySource(properties = "server.address=127.0.0.1")
abstract class IdeProductionChainSupport extends WebPostgresTestSupport {

  static final String CODE_SERVER_RELEASE_PROPERTY = "kk-studio.it.ide.code-server-release";
  static final String NODE_BINARY_PROPERTY = "kk-studio.it.ide.node";
  static final String PLAYWRIGHT_MODULE_PROPERTY = "kk-studio.it.ide.playwright-module";
  static final String RECORDS_DIR_PROPERTY = "kk-studio.it.ide.records-dir";
  private static final String STUDIO_UI_LAN_IPV4_PROPERTY = "kk-studio.it.ide.studio-ui.lan-ipv4";
  static final String STUDIO_UI_LAN_IPV4 = validatedStudioUiLanIpv4();

  private static final String CLUSTER_SECRET = "ide-production-chain-acceptance-secret";
  private static final int IDE_ORIGIN_PORT = reserveLoopbackPort();
  static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

  private static final Duration READY_TIMEOUT = Duration.ofSeconds(120);
  private static final Duration FRAME_TIMEOUT = Duration.ofSeconds(20);

  @DynamicPropertySource
  static void clusterProperties(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.cluster.secret", () -> CLUSTER_SECRET);
    registry.add("kk-studio.ide.origin", () -> ideOrigin());
  }

  @LocalServerPort private int port;

  @Autowired private EnvironmentDaemonServer daemonServer;

  @Autowired private IdeViewSnapshotStore snapshots;

  final OkHttpClient browser =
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

  ProductionDaemonFixture daemon;

  BrowserDriver browserDriver;

  final Map<UUID, String> daemonInstances = new ConcurrentHashMap<>();

  private final Map<UUID, Long> bindingEpochs = new ConcurrentHashMap<>();

  Path browserTempDir;

  private Path testRecordsDir;

  @BeforeEach
  void clearTestStorage() {
    assertTrue(port != IDE_ORIGIN_PORT, "Studio and IDE origins must use distinct ports");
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

  String startEnvironmentAndDaemon() throws Exception {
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

  record BrowserRelayIdentity(String publicKey, String privateKey) {}

  static BrowserRelayIdentity newBrowserRelayIdentity() throws GeneralSecurityException {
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

  Map<String, Object> browserConfiguration(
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

  String baseUrl() {
    return "http://localhost:" + port;
  }

  static String ideOrigin() {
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

  String webSocketUrl(String path) {
    return "ws://localhost:" + port + path;
  }

  EventChannel connectEventChannel(String url) throws Exception {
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

  void awaitReady(String environmentId, UUID viewId, long bindingEpoch) throws Exception {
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

  String openViewBody(
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId,
      String mode,
      Long expectedEpochOverride)
      throws IOException {
    return openViewBody(
        viewId,
        browserSessionId,
        identity,
        claimId,
        mode,
        expectedEpochOverride,
        daemon.workspaceDirectory());
  }

  private String openViewBody(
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

  JsonNode openView(
      String environmentId,
      UUID viewId,
      UUID browserSessionId,
      EventIdentity identity,
      UUID claimId)
      throws IOException {
    return openView(environmentId, viewId, browserSessionId, identity, claimId, "create");
  }

  JsonNode openView(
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

  JsonNode openView(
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

  Response postOpenView(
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

  Response postOpenView(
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
                            viewId, browserSessionId, identity, claimId, mode, null, directory),
                        JSON))
                .build())
        .execute();
  }

  private JsonNode managedWindows(String environmentId) throws IOException {
    Response response =
        browser
            .newCall(
                new Request.Builder()
                    .url(baseUrl() + "/api/ide/environments/" + environmentId + "/views")
                    .get()
                    .build())
            .execute();
    try (response) {
      String body = response.body().string();
      assertEquals(200, response.code(), "managed-window inventory must succeed: " + body);
      return JsonMapper.builder().build().readTree(body);
    }
  }

  IdeViewSnapshotStore.Snapshot currentSnapshot(String environmentId) throws IOException {
    managedWindows(environmentId);
    DaemonConnectionIdentity identity =
        daemonServer.connectionIdentity(EnvironmentId.parse(environmentId)).orElseThrow();
    return snapshots.snapshot(identity).orElseThrow();
  }

  void awaitViewReleased(String environmentId, UUID viewId, Duration timeout) throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    boolean released = false;
    while (System.nanoTime() < deadline) {
      assertTrue(
          daemon.alive(), "the daemon exited before releasing the view; see " + daemon.stderrLog());
      try {
        released = currentSnapshot(environmentId).find(viewId).isEmpty();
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

  void assertViewRejected(String environmentId, UUID viewId, String cookieValue, String message)
      throws IOException {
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

  JsonNode postJson(String path, String body, int expectedStatus) throws IOException {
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

  Path explicitPlaywrightModule() {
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

  Path nodeBinary() {
    String configured = System.getProperty(NODE_BINARY_PROPERTY);
    assertNotNull(
        configured,
        "explicit Node 24 binary path is required: -Dkk-studio.it.ide.node=<absolute-node-path>");
    assertFalse(configured.isBlank(), "the explicitly configured Node 24 binary path is blank");
    Path binary = Path.of(configured).toAbsolutePath().normalize();
    assertTrue(Files.isExecutable(binary), "the Node 24 binary is not executable: " + binary);
    return binary;
  }

  static Path repoRoot() {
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

  Path recordsDir() throws IOException {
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

  record EventIdentity(String eventNodeId, String connectionId) {}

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

  record IntentView(
      String environmentId,
      UUID viewId,
      UUID claimId,
      Long bindingEpoch,
      IdeOpenIntent openIntent) {
    IntentView(String environmentId, UUID viewId, UUID claimId, Long bindingEpoch) {
      this(
          environmentId,
          viewId,
          claimId,
          bindingEpoch,
          bindingEpoch == null ? new IdeOpenIntent.Create(null) : null);
    }

    static IntentView create(String environmentId, UUID viewId, UUID claimId, Path directory) {
      return new IntentView(
          environmentId,
          viewId,
          claimId,
          null,
          new IdeOpenIntent.Create(directory == null ? null : directory.toString()));
    }

    static IntentView resume(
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

  static final class EventChannel implements AutoCloseable {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private MuxWebSocketTestClient socket;
    EventIdentity identity;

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
  static final class BrowserDriver implements AutoCloseable {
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
