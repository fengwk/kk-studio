package fun.fengwk.kkstudio.ide.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthenticationException;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.HmacClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewSummary;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 意图：真实 HTTP 一跳验证 A→B 元数据路由与 HMAC 认证——A 只发一次已签名内部请求，B 校验认证后由 owner 本地执行，返回的 DTO 携带 B 铸造的 view 级
 * bootstrap 入口；带文档命令在 wire 上携带 document+epoch。路由失效、认证失败和响应超界都在交付前 fail-closed。
 */
class IdeOwnerRouterRemoteMetadataIntegrationTest {

  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(
          UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"), "alice", StudioRole.USER);
  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID NODE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID NODE_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final String VIEW = "11111111-2222-3333-4444-555555555555";
  private static final String DOCUMENT = "66666666-7777-8888-9999-aaaaaaaaaaaa";
  private static final String EVENT_NODE = "bbbbbbbb-cccc-dddd-eeee-ffffffffffff";
  private static final String CONNECTION = "12345678-1234-1234-1234-123456789abc";
  private static final String CLAIM = "87654321-4321-4321-4321-cba987654321";
  private static final String SECRET = "test-cluster-secret-0123456789abcdef";

  private static final List<String> AUTH_HEADER_NAMES =
      List.of(
          HmacClusterInternalAuthentication.HEADER_TARGET,
          HmacClusterInternalAuthentication.HEADER_TIMESTAMP,
          HmacClusterInternalAuthentication.HEADER_NONCE,
          HmacClusterInternalAuthentication.HEADER_SIGNATURE);

  private final ObjectMapper objectMapper = JsonMapper.builder().build();
  private final StubRegistry registryA = new StubRegistry();
  private final RecordingTransport localTransportA = new RecordingTransport();

  private HttpServer server;
  private HmacClusterInternalAuthentication nodeBAuthentication;
  private IdeViewService nodeBLocal;
  private RecordingTransport transportB;
  private AtomicInteger received;
  private final List<StudioPrincipal> forwardedPrincipals = new CopyOnWriteArrayList<>();
  private IdeOwnerRouter nodeAService;

  @BeforeEach
  void setUp() throws IOException {
    received = new AtomicInteger();
    forwardedPrincipals.clear();
    nodeBAuthentication =
        new HmacClusterInternalAuthentication(
            SECRET, NODE_B, Clock.systemUTC(), Duration.ofSeconds(30), 1024);
    transportB = new RecordingTransport();
    nodeBLocal =
        new IdeViewService(
            transportB,
            new IdeBootstrapTicketService(),
            new AllowGateway(),
            new IdeViewSnapshotStore(transportB),
            Duration.ofSeconds(1),
            allowedChatSpaceAccess(),
            mock(SessionBlobAccess.class),
            mock(StorageBlobContentService.class));

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/internal/ide/environments/", this::handle);
    server.start();
    int port = server.getAddress().getPort();
    registryA.current =
        Optional.of(ClusterOwnerRoute.remote(NODE_B, URI.create("http://127.0.0.1:" + port)));
    nodeAService = serviceWithSecret(SECRET);
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void firstCreateIsOneHopWithExactlyOneOpenAndTheOwnerIssuesTheViewScopedBootstrapEntry() {
    EnvironmentIdeViewDTO dto =
        nodeAService.openView(
            ENV,
            VIEW,
            openViewRequest("/home/dev/project"),
            PRINCIPAL,
            "studio-proof",
            "https://studio.example.com",
            "https://ide.example.com");

    assertEquals(VIEW, dto.getViewId());
    assertEquals(ENV.toString(), dto.getEnvironmentId());
    assertEquals(7L, dto.getBindingEpoch());
    assertEquals("/home/dev/project", dto.getDirectory());
    assertEquals("/daemon/workspaces/" + VIEW, dto.getWorkspacePath());
    assertFalse(dto.isRequiresResume());
    assertNotNull(dto.getEntryExpiresAt());
    assertTrue(
        dto.getEntryUrl()
            .startsWith(
                "https://ide.example.com/ide/" + ENV + "/" + VIEW + "/__ide/bootstrap?token="),
        () -> "unexpected entry url: " + dto.getEntryUrl());
    assertEquals(1, received.get());
    assertEquals(received.get(), forwardedPrincipals.size());
    assertTrue(forwardedPrincipals.stream().allMatch(PRINCIPAL::equals));
    assertTrue(localTransportA.commands.isEmpty());
    assertEquals(1, transportB.commands.size());
    assertEquals(IdeAction.OPEN_VIEW, transportB.commands.getFirst().getAction());
  }

  @Test
  void remoteBoundCommandsCarryDocumentAndEpochOverAuthenticatedHttp() {
    nodeAService.openView(ENV, VIEW, openViewRequest("/home/dev/project"), PRINCIPAL);
    EnvironmentIdeViewBindingDTO binding = binding(7L);

    nodeAService.focusTerminal(ENV, VIEW, binding, PRINCIPAL);

    assertEquals(2, received.get());
    assertEquals(received.get(), forwardedPrincipals.size());
    assertTrue(forwardedPrincipals.stream().allMatch(PRINCIPAL::equals));
    assertEquals(2, transportB.commands.size());
    IdeCommand focus = transportB.commands.getLast();
    assertEquals(IdeAction.FOCUS_TERMINAL, focus.getAction());
    assertEquals(DOCUMENT, focus.getBrowserSessionId());
    assertEquals(7L, focus.getBindingEpoch());
    assertTrue(localTransportA.commands.isEmpty());
  }

  /** 零根视图：目录在 wire 上缺省，workspacePath 与正 epoch 仍是绑定权威。 */
  @Test
  void remoteZeroRootOpenKeepsWorkspaceAuthorityWithoutDirectory() {
    EnvironmentIdeViewDTO dto =
        nodeAService.openView(
            ENV,
            VIEW,
            openViewRequest(null),
            PRINCIPAL,
            "studio-proof",
            "https://studio.example.com",
            "https://ide.example.com");

    assertEquals(VIEW, dto.getViewId());
    assertNull(dto.getDirectory(), "a zero-root view must not report a directory");
    assertEquals("/daemon/workspaces/" + VIEW, dto.getWorkspacePath());
    assertEquals(7L, dto.getBindingEpoch());
    assertTrue(
        dto.getEntryUrl()
            .startsWith(
                "https://ide.example.com/ide/" + ENV + "/" + VIEW + "/__ide/bootstrap?token="),
        () -> "unexpected entry url: " + dto.getEntryUrl());
    assertEquals(1, received.get());
    assertEquals(received.get(), forwardedPrincipals.size());
    assertTrue(forwardedPrincipals.stream().allMatch(PRINCIPAL::equals));
    IdeCommand sent = transportB.commands.getLast();
    assertEquals(IdeAction.OPEN_VIEW, sent.getAction());
    assertFalse(sent.hasDirectory(), "zero roots must not be sent as a directory");
  }

  /** 编码查询参与签名，远端按解码后的原始路径发送命令。 */
  @Test
  void mobileCommandReachesRemoteOwner() {
    nodeAService.openView(ENV, VIEW, openViewRequest(null), PRINCIPAL);
    nodeAService.collapseMobile(ENV, VIEW, binding(7L), PRINCIPAL);
    assertEquals(2, received.get());
    IdeCommand mobile = transportB.commands.getLast();
    assertEquals(IdeAction.COLLAPSE_MOBILE, mobile.getAction());
    assertEquals(VIEW, mobile.getViewId());
  }

  @Test
  void unavailableRouteFailsClosedWithoutContactingTheRemoteOwner() {
    registryA.current = Optional.empty();

    assertThrows(
        DomainException.class,
        () -> nodeAService.openView(ENV, VIEW, openViewRequest(null), PRINCIPAL));

    assertEquals(0, received.get());
    assertTrue(localTransportA.commands.isEmpty());
  }

  @Test
  void invalidSignatureIsRejectedBeforeTheOwnerExecutes() {
    IdeOwnerRouter bad = serviceWithSecret("wrong-cluster-secret-0123456789abcdef");

    assertThrows(
        DomainException.class, () -> bad.openView(ENV, VIEW, openViewRequest(null), PRINCIPAL));

    assertEquals(1, received.get());
    assertTrue(transportB.commands.isEmpty());
  }

  @Test
  void oversizedResponseBodyIsRejectedByTheTotalByteCap() throws IOException {
    HttpServer oversizeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    oversizeServer.createContext(
        "/internal/ide/environments/",
        exchange -> {
          String body =
              "{\"viewId\":\""
                  + VIEW
                  + "\",\"environmentId\":\""
                  + ENV
                  + "\",\"directory\":\""
                  + "a".repeat(4096)
                  + "\"}";
          respond(exchange, 200, body);
        });
    oversizeServer.start();
    try {
      IdeClusterClient smallClient =
          new IdeClusterClient(
              HttpClient.newHttpClient(),
              objectMapper,
              new HmacClusterInternalAuthentication(
                  SECRET, NODE_A, Clock.systemUTC(), Duration.ofSeconds(30), 1024),
              Duration.ofSeconds(5),
              1024);
      StubRegistry registry = new StubRegistry();
      registry.current =
          Optional.of(
              ClusterOwnerRoute.remote(
                  NODE_B, URI.create("http://127.0.0.1:" + oversizeServer.getAddress().getPort())));
      IdeOwnerRouter service = new IdeOwnerRouter(registry, smallClient, localService());

      assertThrows(
          DomainException.class,
          () -> service.openView(ENV, VIEW, openViewRequest(null), PRINCIPAL));
    } finally {
      oversizeServer.stop(0);
    }
  }

  /** 普通关闭的响应头和响应体都可等待确认。 */
  @Test
  void normalRemoteCloseWaitsForHeadersAndBody() throws Exception {
    CountDownLatch receivedRequest = new CountDownLatch(1);
    CountDownLatch sendHeaders = new CountDownLatch(1);
    CountDownLatch headersSent = new CountDownLatch(1);
    CountDownLatch finishBody = new CountDownLatch(1);
    HttpServer delayed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    delayed.createContext(
        "/internal/ide/environments/",
        exchange -> {
          receivedRequest.countDown();
          try {
            sendHeaders.await(5, TimeUnit.SECONDS);
            exchange.sendResponseHeaders(200, 0);
            headersSent.countDown();
            finishBody.await(5, TimeUnit.SECONDS);
            exchange.close();
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            exchange.close();
          }
        });
    delayed.start();
    try {
      IdeClusterClient client =
          new IdeClusterClient(
              HttpClient.newHttpClient(),
              objectMapper,
              new HmacClusterInternalAuthentication(
                  SECRET, NODE_A, Clock.systemUTC(), Duration.ofSeconds(30), 1024),
              Duration.ofMillis(200),
              1024);
      ClusterOwnerRoute owner =
          ClusterOwnerRoute.remote(
              NODE_B, URI.create("http://127.0.0.1:" + delayed.getAddress().getPort()));
      EnvironmentIdeCloseViewDTO close = new EnvironmentIdeCloseViewDTO();
      close.setDiscard(false);
      CompletableFuture<Void> waiting =
          CompletableFuture.runAsync(() -> client.closeView(ENV, owner, VIEW, close, PRINCIPAL));
      assertTrue(receivedRequest.await(2, TimeUnit.SECONDS));
      assertThrows(TimeoutException.class, () -> waiting.get(450, TimeUnit.MILLISECONDS));
      sendHeaders.countDown();
      assertTrue(headersSent.await(2, TimeUnit.SECONDS));
      assertThrows(TimeoutException.class, () -> waiting.get(450, TimeUnit.MILLISECONDS));
      finishBody.countDown();
      waiting.get(2, TimeUnit.SECONDS);
    } finally {
      sendHeaders.countDown();
      finishBody.countDown();
      delayed.stop(0);
    }
  }

  /** 等待时间无限不意味着响应体大小无限。 */
  @Test
  void normalRemoteCloseRejectsOversizedBody() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/internal/ide/environments/", exchange -> respond(exchange, 200, "x".repeat(2048)));
    server.start();
    try {
      IdeClusterClient client =
          new IdeClusterClient(
              HttpClient.newHttpClient(),
              objectMapper,
              new HmacClusterInternalAuthentication(
                  SECRET, NODE_A, Clock.systemUTC(), Duration.ofSeconds(30), 1024),
              Duration.ofMillis(200),
              1024);
      ClusterOwnerRoute owner =
          ClusterOwnerRoute.remote(
              NODE_B, URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
      EnvironmentIdeCloseViewDTO close = new EnvironmentIdeCloseViewDTO();
      close.setDiscard(false);
      assertThrows(
          DomainException.class, () -> client.closeView(ENV, owner, VIEW, close, PRINCIPAL));
    } finally {
      server.stop(0);
    }
  }

  /** discard 关闭保持超时限制，不进行无限等待。 */
  @Test
  void remoteDiscardCloseTimesOut() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    HttpServer delayed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    delayed.createContext(
        "/internal/ide/environments/",
        exchange -> {
          try {
            release.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          } finally {
            exchange.close();
          }
        });
    delayed.start();
    try {
      IdeClusterClient client =
          new IdeClusterClient(
              HttpClient.newHttpClient(),
              objectMapper,
              new HmacClusterInternalAuthentication(
                  SECRET, NODE_A, Clock.systemUTC(), Duration.ofSeconds(30), 1024),
              Duration.ofMillis(200),
              1024);
      ClusterOwnerRoute owner =
          ClusterOwnerRoute.remote(
              NODE_B, URI.create("http://127.0.0.1:" + delayed.getAddress().getPort()));
      EnvironmentIdeCloseViewDTO close = new EnvironmentIdeCloseViewDTO();
      close.setDiscard(true);
      assertThrows(
          DomainException.class, () -> client.closeView(ENV, owner, VIEW, close, PRINCIPAL));
    } finally {
      release.countDown();
      delayed.stop(0);
    }
  }

  @Test
  void stalledResponseBodyHitsTheClientDeadlineInsteadOfHanging() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    HttpServer stalledServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    stalledServer.createContext(
        "/internal/ide/environments/",
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, 0);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write("{\"viewId\":\"".getBytes(StandardCharsets.UTF_8));
            out.flush();
            release.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          }
        });
    stalledServer.start();
    try {
      IdeClusterClient shortDeadlineClient =
          new IdeClusterClient(
              HttpClient.newHttpClient(),
              objectMapper,
              new HmacClusterInternalAuthentication(
                  SECRET, NODE_A, Clock.systemUTC(), Duration.ofSeconds(30), 1024),
              Duration.ofMillis(300),
              64 * 1024);
      StubRegistry registry = new StubRegistry();
      registry.current =
          Optional.of(
              ClusterOwnerRoute.remote(
                  NODE_B, URI.create("http://127.0.0.1:" + stalledServer.getAddress().getPort())));
      IdeOwnerRouter service = new IdeOwnerRouter(registry, shortDeadlineClient, localService());

      long start = System.nanoTime();
      assertThrows(
          DomainException.class,
          () -> service.openView(ENV, VIEW, openViewRequest(null), PRINCIPAL));
      long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
      assertTrue(
          elapsedMillis < 2_000,
          () -> "client must not hang on a stalled response body, took " + elapsedMillis + "ms");
    } finally {
      release.countDown();
      stalledServer.stop(0);
    }
  }

  @Test
  void oversizedDirectoryIsRejectedBeforeAnyNetworkCall() {
    EnvironmentIdeOpenViewDTO request =
        new EnvironmentIdeOpenViewDTO.Create(
            DOCUMENT, EVENT_NODE, CONNECTION, CLAIM, "4", "x".repeat(20 * 1024));

    assertThrows(DomainException.class, () -> nodeAService.openView(ENV, VIEW, request, PRINCIPAL));
    assertEquals(0, received.get());
  }

  private IdeOwnerRouter serviceWithSecret(String secret) {
    IdeClusterClient client =
        new IdeClusterClient(
            HttpClient.newHttpClient(),
            objectMapper,
            new HmacClusterInternalAuthentication(
                secret, NODE_A, Clock.systemUTC(), Duration.ofSeconds(30), 1024));
    return new IdeOwnerRouter(registryA, client, localService());
  }

  private static ChatSpaceAccess allowedChatSpaceAccess() {
    ChatSpaceAccess access = mock(ChatSpaceAccess.class);
    when(access.canUseEnv(any(), any(), isNull())).thenReturn(true);
    return access;
  }

  private IdeViewService localService() {
    return new IdeViewService(
        localTransportA,
        new IdeBootstrapTicketService(),
        new AllowGateway(),
        new IdeViewSnapshotStore(localTransportA),
        Duration.ofSeconds(1),
        allowedChatSpaceAccess(),
        mock(SessionBlobAccess.class),
        mock(StorageBlobContentService.class));
  }

  private void handle(HttpExchange exchange) throws IOException {
    received.incrementAndGet();
    String path = exchange.getRequestURI().getPath();
    Map<String, String> headers = new HashMap<>();
    for (String name : AUTH_HEADER_NAMES) {
      String value = exchange.getRequestHeaders().getFirst(name);
      if (value != null) {
        headers.put(name, value);
      }
    }
    try {
      nodeBAuthentication.verify(
          exchange.getRequestMethod(), exchange.getRequestURI().toString(), headers);
    } catch (ClusterInternalAuthenticationException error) {
      respond(exchange, 401, "{\"message\":\"internal authentication failed\"}");
      return;
    }
    EnvironmentId environmentId = environmentIdFrom(path);
    Map<String, String> parameters = queryParameters(exchange.getRequestURI().getRawQuery());
    StudioPrincipal principal =
        new StudioPrincipal(
            UUID.fromString(parameters.get("principalUserId")),
            parameters.get("principalUsername"),
            StudioRole.valueOf(parameters.get("principalRole")));
    forwardedPrincipals.add(principal);
    String method = exchange.getRequestMethod();
    String[] segments = path.split("/");
    try {
      if ("PUT".equals(method) && segments.length == 7 && "views".equals(segments[5])) {
        IdeOpenViewCommand command =
            objectMapper.readValue(exchange.getRequestBody(), IdeOpenViewCommand.class);
        respond(
            exchange,
            200,
            objectMapper.writeValueAsString(
                nodeBLocal.openView(
                    environmentId,
                    segments[6],
                    command.request(),
                    principal,
                    command.studioSessionProof(),
                    command.studioOrigin(),
                    command.ideOrigin())));
        return;
      }
      if ("PUT".equals(method) && segments.length == 8 && "directory".equals(segments[7])) {
        EnvironmentIdeChangeDirectoryDTO request =
            objectMapper.readValue(
                exchange.getRequestBody(), EnvironmentIdeChangeDirectoryDTO.class);
        respond(
            exchange,
            200,
            objectMapper.writeValueAsString(
                nodeBLocal.changeDirectory(environmentId, segments[6], request, principal)));
        return;
      }
      if ("POST".equals(method) && segments.length == 8 && "focus-terminal".equals(segments[7])) {
        EnvironmentIdeViewBindingDTO request =
            objectMapper.readValue(exchange.getRequestBody(), EnvironmentIdeViewBindingDTO.class);
        nodeBLocal.focusTerminal(environmentId, segments[6], request, principal);
        respond(exchange, 204, "");
        return;
      }
      if ("POST".equals(method)
          && segments.length == 8
          && "apply-mobile-layout".equals(segments[7])) {
        EnvironmentIdeViewBindingDTO request =
            objectMapper.readValue(exchange.getRequestBody(), EnvironmentIdeViewBindingDTO.class);
        nodeBLocal.collapseMobile(environmentId, segments[6], request, principal);
        respond(exchange, 204, "");
        return;
      }
      if ("POST".equals(method) && segments.length == 8 && "close".equals(segments[7])) {
        EnvironmentIdeCloseViewDTO request =
            objectMapper.readValue(exchange.getRequestBody(), EnvironmentIdeCloseViewDTO.class);
        nodeBLocal.closeView(environmentId, segments[6], request, principal);
        respond(exchange, 204, "");
        return;
      }
      respond(exchange, 404, "{\"message\":\"unsupported internal IDE command\"}");
    } catch (IllegalArgumentException | IllegalStateException error) {
      respond(exchange, 400, "{\"message\":\"invalid internal IDE request\"}");
    }
  }

  private static EnvironmentId environmentIdFrom(String path) {
    String[] segments = path.split("/");
    return EnvironmentId.parse(segments[4]);
  }

  private static Map<String, String> queryParameters(String rawQuery) {
    Map<String, String> parameters = new HashMap<>();
    if (rawQuery == null || rawQuery.isEmpty()) {
      return parameters;
    }
    for (String pair : rawQuery.split("&")) {
      int equals = pair.indexOf('=');
      String key = equals < 0 ? pair : pair.substring(0, equals);
      String value = equals < 0 ? "" : pair.substring(equals + 1);
      parameters.put(
          URLDecoder.decode(key, StandardCharsets.UTF_8),
          URLDecoder.decode(value, StandardCharsets.UTF_8));
    }
    return parameters;
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(bytes);
      }
    }
  }

  private static EnvironmentIdeOpenViewDTO openViewRequest(String directory) {
    return new EnvironmentIdeOpenViewDTO.Create(
        DOCUMENT, EVENT_NODE, CONNECTION, CLAIM, "4", directory);
  }

  private static EnvironmentIdeViewBindingDTO binding(long epoch) {
    EnvironmentIdeViewBindingDTO binding = new EnvironmentIdeViewBindingDTO();
    binding.setBrowserSessionId(DOCUMENT);
    binding.setBindingEpoch(epoch);
    binding.setExpectedDaemonInstanceId("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    return binding;
  }

  private static final class StubRegistry implements ClusterNodeRegistry {

    private Optional<ClusterOwnerRoute> current = Optional.empty();

    @Override
    public Optional<ClusterOwnerRoute> runtimeRoute(EnvironmentId environmentId) {
      return current;
    }

    @Override
    public Optional<ClusterOwnerRoute> route(EnvironmentId environmentId) {
      return current;
    }

    @Override
    public Optional<URI> liveInternalOrigin(UUID nodeInstanceId) {
      return Optional.empty();
    }
  }

  private static final class RecordingTransport extends IdeCommandTransport {

    private RecordingTransport() {
      super(mock(EnvironmentDaemonServer.class));
    }

    private final List<IdeCommand> commands = new ArrayList<>();
    private final Map<String, IdeViewSummary> views = new HashMap<>();
    private long revision;

    @Override
    public IdeRequest requestIde(EnvironmentId environmentId, IdeCommand command) {
      commands.add(command);
      CompletableFuture<IdeResult> reply = new CompletableFuture<>();
      reply.complete(replyFor(command));
      return new IdeRequest(
          new DaemonConnectionIdentity(environmentId, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
          UUID.randomUUID(),
          reply);
    }

    private IdeResult replyFor(IdeCommand command) {
      if (command.getAction() == IdeAction.OPEN_VIEW) {
        views.put(
            command.getViewId(),
            summary(
                command.getViewId(),
                command.getBrowserSessionId(),
                command.getEventNodeId(),
                command.getConnectionId(),
                command.getClaimId(),
                command.hasDirectory() ? command.getDirectory() : null));
        revision++;
      } else if (command.getAction() == IdeAction.CHANGE_DIRECTORY) {
        IdeViewSummary current = views.get(command.getViewId());
        if (current != null) {
          views.put(
              command.getViewId(),
              current.toBuilder().setDirectory(command.getDirectory()).build());
          revision++;
        }
      } else if (command.getAction() == IdeAction.CLOSE_VIEW) {
        if (views.remove(command.getViewId()) != null) {
          revision++;
        }
      }
      return IdeResult.newBuilder()
          .setOk(true)
          .setRevision(revision)
          .addAllViews(views.values())
          .build();
    }

    private static IdeViewSummary summary(
        String viewId,
        String browserSessionId,
        String eventNodeId,
        String connectionId,
        String claimId,
        String directory) {
      IdeViewSummary.Builder builder =
          IdeViewSummary.newBuilder()
              .setViewId(viewId)
              .setBrowserSessionId(browserSessionId)
              .setEventNodeId(eventNodeId)
              .setConnectionId(connectionId)
              .setClaimId(claimId)
              .setBindingEpoch(7L)
              .setWorkspacePath("/daemon/workspaces/" + viewId)
              .setState(IdeViewState.OPEN);
      if (directory != null) {
        builder.setDirectory(directory);
      }
      return builder.build();
    }

    @Override
    public Optional<DaemonConnectionIdentity> connectionIdentity(EnvironmentId environmentId) {
      return Optional.of(
          new DaemonConnectionIdentity(environmentId, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"));
    }

    @Override
    public void sendIdeLease(
        EnvironmentId environmentId,
        DaemonConnectionIdentity expectedIdentity,
        DaemonIdeLease lease) {
      throw new AssertionError("unexpected lease");
    }

    @Override
    public void abandonIde(UUID invocationId) {}
  }

  private static final class AllowGateway extends IdeBrowserUseAccess {

    private AllowGateway() {
      super(mock(IdeBrowserUseClient.class));
    }

    @Override
    public IdeOpenAdmission.Result admit(IdeOpenAdmission.Request request) {
      return new IdeOpenAdmission.Result(
          IdeOpenAdmission.Decision.FIRST, request.candidateDaemonInstanceId());
    }

    @Override
    public boolean findExactIntent(
        UUID eventNodeId,
        UUID connectionId,
        UUID browserSessionId,
        EnvironmentId environmentId,
        UUID viewId,
        UUID claimId,
        UUID userId) {
      return true;
    }

    @Override
    public Optional<Proofs> activeBoundProofs(
        UUID eventNodeId, UUID connectionId, UUID browserSessionId, UUID userId) {
      return Optional.empty();
    }
  }
}
