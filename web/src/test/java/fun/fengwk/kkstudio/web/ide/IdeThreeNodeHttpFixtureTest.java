package fun.fengwk.kkstudio.web.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseView;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.cluster.ClusterEnvironmentIdeInternalController;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseInternalController;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUsePaths;
import fun.fengwk.kkstudio.ide.cluster.IdeClusterClient;
import fun.fengwk.kkstudio.ide.cluster.IdeOwnerRouter;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;
import fun.fengwk.kkstudio.ide.http.EnvironmentIdeController;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.HmacClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeOpenMode;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewSummary;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Actual controller/client integration across three loopback HTTP nodes; only node C's daemon
 * transport is fake.
 */
class IdeThreeNodeHttpFixtureTest {

  private static final UUID NODE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID NODE_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID NODE_C = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
  private static final UUID USER = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
  private static final UUID BROWSER_SESSION =
      UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID CONNECTION = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID VIEW = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID CLAIM = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID DAEMON = UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final EnvironmentId ENVIRONMENT =
      EnvironmentId.parse("66666666-6666-4666-8666-666666666666");
  private static final String SECRET = "three-node-fixture-cluster-secret-012345";
  private static final String STUDIO_SESSION_PROOF = "fixture-studio-session";
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(USER, "fixture-user", StudioRole.USER);
  private static final Duration TIMEOUT = Duration.ofSeconds(3);

  private final ObjectMapper mapper = StrictHttpJsonMapperTestSupport.strictHttp();
  private final ConnectionIdentity eventConnection = new ConnectionIdentity(NODE_A, CONNECTION);
  private final TestRegistry registryB = new TestRegistry();
  private final TestRegistry registryC = new TestRegistry();
  private final IdeBrowserUseRegistry browserRegistryA =
      new IdeBrowserUseRegistry((environmentId, identity) -> {});
  private final RecordingIdeTransport daemonTransport = new RecordingIdeTransport();

  private HttpServer serverA;
  private HttpServer serverB;
  private HttpServer serverC;
  private String ideOrigin;
  private ExecutorService serverExecutor;
  private long connectionGeneration;
  private final AtomicInteger admissionRequests = new AtomicInteger();

  @BeforeEach
  void setUp() throws Exception {
    serverExecutor = Executors.newCachedThreadPool();
    connectionGeneration = browserRegistryA.register(eventConnection, USER);
    browserRegistryA.accept(
        eventConnection,
        connectionGeneration,
        new IdeBrowserUse(
            BROWSER_SESSION,
            1,
            List.of(
                new IdeBrowserUseView(
                    ENVIRONMENT, VIEW, CLAIM, null, new IdeOpenIntent.Create(null)))));

    HmacClusterInternalAuthentication authA = authentication(NODE_A);
    HmacClusterInternalAuthentication authB = authentication(NODE_B);
    HmacClusterInternalAuthentication authC = authentication(NODE_C);
    serverA = server(mvc(new IdeBrowserUseInternalController(authA, browserRegistryA)), false);
    URI originA = origin(serverA);
    ideOrigin = originValue(originA);

    registryC.current = Optional.of(ClusterOwnerRoute.local(NODE_C));
    registryC.origins.put(NODE_A, originA);
    IdeBrowserUseClient browserClientC =
        new IdeBrowserUseClient(
            HttpClient.newHttpClient(),
            mapper,
            authC,
            registryC,
            new IdeBrowserUseRegistry((environmentId, identity) -> {}),
            NODE_C,
            TIMEOUT,
            64 * 1024);
    IdeViewService serviceC =
        new IdeViewService(
            daemonTransport,
            new IdeBootstrapTicketService(),
            new IdeBrowserUseAccess(browserClientC),
            new IdeViewSnapshotStore(daemonTransport),
            TIMEOUT,
            allowedChatSpaceAccess(),
            mock(SessionBlobAccess.class),
            mock(StorageBlobContentService.class));
    serverC =
        server(mvc(new ClusterEnvironmentIdeInternalController(serviceC, registryC, authC)), false);
    registryB.current = Optional.of(ClusterOwnerRoute.remote(NODE_C, origin(serverC)));

    IdeClusterClient clusterClientB =
        new IdeClusterClient(HttpClient.newHttpClient(), mapper, authB, TIMEOUT, 64 * 1024);
    IdeOwnerRouter ownerRouterB =
        new IdeOwnerRouter(registryB, clusterClientB, mock(IdeViewService.class));
    serverB =
        server(
            mvc(new EnvironmentIdeController(ownerRouterB, new IdeGatewayOrigins(ideOrigin))),
            true);
  }

  private static ChatSpaceAccess allowedChatSpaceAccess() {
    ChatSpaceAccess access = mock(ChatSpaceAccess.class);
    when(access.canUseEnv(USER, ENVIRONMENT.value(), null)).thenReturn(true);
    return access;
  }

  @AfterEach
  void tearDown() {
    stop(serverB);
    stop(serverC);
    stop(serverA);
    if (serverExecutor != null) {
      serverExecutor.shutdownNow();
    }
  }

  /** B 转发给 C，C 向 A 申请许可；丢失 resume 回执后，重放和跨连接 recover 都仅 LIST。 */
  @Test
  void threeNodesReadOnlyReplayAndRecoverCommittedResume() throws Exception {
    HttpResponse<String> first = openAtB(createRequest(CLAIM));
    assertEquals(200, first.statusCode(), first.body());
    EnvironmentIdeViewDTO opened = mapper.readValue(first.body(), EnvironmentIdeViewDTO.class);
    assertEquals(VIEW.toString(), opened.getViewId());
    assertNull(opened.getDirectory());
    assertEquals(5L, opened.getBindingEpoch());
    assertFalse(opened.isRequiresResume());
    assertTrue(opened.getEntryUrl().startsWith(ideOrigin + "/ide/"));
    assertTrue(mapper.readTree(first.body()).path("entryExpiresAt").isIntegralNumber());
    assertEquals(1, daemonTransport.actions.size());
    assertEquals(IdeAction.OPEN_VIEW, daemonTransport.actions.get(0));
    assertEquals(1, admissionRequests.get());

    HttpResponse<String> replay = openAtB(createRequest(CLAIM));
    assertEquals(200, replay.statusCode(), replay.body());
    assertEquals(2, daemonTransport.actions.size());
    assertEquals(IdeAction.LIST_VIEWS, daemonTransport.actions.get(1));
    assertEquals(2, admissionRequests.get());

    UUID resumeClaim = UUID.fromString("77777777-1111-4777-8777-777777777777");
    browserRegistryA.accept(
        eventConnection,
        connectionGeneration,
        new IdeBrowserUse(
            BROWSER_SESSION,
            2,
            List.of(
                new IdeBrowserUseView(
                    ENVIRONMENT, VIEW, resumeClaim, null, new IdeOpenIntent.Resume(DAEMON, 5L)))));
    var resume = resumeRequest(eventConnection, "2", resumeClaim, "5");
    // Treat the original HTTP response as lost: the daemon transport has already committed epoch 8.
    assertEquals(200, openAtB(resume).statusCode());
    HttpResponse<String> resumeReplay = openAtB(resume);
    assertEquals(200, resumeReplay.statusCode(), resumeReplay.body());
    var replayed = mapper.readValue(resumeReplay.body(), EnvironmentIdeViewDTO.class);
    assertEquals(8L, replayed.getBindingEpoch());
    assertEquals(resumeClaim.toString(), replayed.getClaimId());
    assertFalse(replayed.isRequiresResume());
    assertTrue(replayed.getEntryUrl().startsWith(ideOrigin + "/ide/"));

    UUID recoveryClaim = UUID.fromString("77777777-7777-4777-8777-777777777777");
    ConnectionIdentity reconnected =
        new ConnectionIdentity(NODE_A, UUID.fromString("11111111-2222-4333-8444-555555555555"));
    browserRegistryA.unregister(eventConnection, connectionGeneration);
    long reconnectedGeneration = browserRegistryA.register(reconnected, USER);
    IdeOpenIntent.Recover recover =
        new IdeOpenIntent.Recover(resumeClaim, eventConnection, DAEMON, null);
    browserRegistryA.accept(
        reconnected,
        reconnectedGeneration,
        new IdeBrowserUse(
            BROWSER_SESSION,
            1,
            List.of(new IdeBrowserUseView(ENVIRONMENT, VIEW, recoveryClaim, null, recover))));
    HttpResponse<String> recovered =
        openAtB(recoverRequest(reconnected, "1", recoveryClaim, recover));
    assertEquals(200, recovered.statusCode(), recovered.body());
    var recoveredView = mapper.readTree(recovered.body());
    assertTrue(recoveredView.path("requiresResume").asBoolean());
    assertTrue(recoveredView.path("entryUrl").isNull());
    assertTrue(recoveredView.path("entryExpiresAt").isNull());
    assertEquals(CONNECTION.toString(), recoveredView.path("connectionId").asText());
    assertEquals(resumeClaim.toString(), recoveredView.path("claimId").asText());
    assertEquals(DAEMON.toString(), recoveredView.path("daemonInstanceId").asText());
    assertEquals("8", recoveredView.path("bindingEpoch").asText());
    List<IdeAction> readOnlyRecoveryActions =
        List.of(
            IdeAction.OPEN_VIEW,
            IdeAction.LIST_VIEWS,
            IdeAction.OPEN_VIEW,
            IdeAction.LIST_VIEWS,
            IdeAction.LIST_VIEWS);
    assertEquals(readOnlyRecoveryActions, daemonTransport.actions);
    assertEquals(5, admissionRequests.get());

    UUID newResumeClaim = UUID.fromString("77777777-2222-4777-8777-777777777777");
    browserRegistryA.accept(
        reconnected,
        reconnectedGeneration,
        new IdeBrowserUse(
            BROWSER_SESSION,
            2,
            List.of(
                new IdeBrowserUseView(
                    ENVIRONMENT,
                    VIEW,
                    newResumeClaim,
                    null,
                    new IdeOpenIntent.Resume(DAEMON, 8L)))));
    HttpResponse<String> newResume = openAtB(resumeRequest(reconnected, "2", newResumeClaim, "8"));
    assertEquals(200, newResume.statusCode(), newResume.body());
    var rebound = mapper.readValue(newResume.body(), EnvironmentIdeViewDTO.class);
    assertEquals(11L, rebound.getBindingEpoch());
    assertEquals(reconnected.connectionId().toString(), rebound.getConnectionId());
    assertEquals(newResumeClaim.toString(), rebound.getClaimId());
    assertEquals(IdeAction.OPEN_VIEW, daemonTransport.actions.getLast());
    assertEquals(readOnlyRecoveryActions.size() + 1, daemonTransport.actions.size());
  }

  /** 清单从 B 单跳到 C，只发 LIST_VIEWS，且 HTTP JSON 不携带任何绑定字段。 */
  @Test
  void inventoryUsesOneOwnerHopAndReturnsOnlyPublicFields() throws Exception {
    assertEquals(200, openAtB(createRequest(CLAIM)).statusCode());
    HttpClient client = HttpClient.newHttpClient();
    HttpRequest request =
        HttpRequest.newBuilder(
                origin(serverB)
                    .resolve(
                        "/api/ide/environments/"
                            + ENVIRONMENT
                            + "/views?principalUserId="
                            + NODE_A))
            .timeout(TIMEOUT)
            .GET()
            .build();
    HttpResponse<String> result = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, result.statusCode(), result.body());
    assertEquals(
        mapper.readTree(
            "[{\"viewId\":\""
                + VIEW
                + "\",\"directoryName\":null,\"state\":\"OPEN\",\"releaseDeferred\":false}]"),
        mapper.readTree(result.body()));
    assertEquals(1, admissionRequests.get());

    registryC.current = Optional.empty();
    HttpResponse<String> rejected = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(409, rejected.statusCode(), rejected.body());
    assertEquals("DAEMON_NOT_READY", mapper.readTree(rejected.body()).path("reason").asText());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.LIST_VIEWS), daemonTransport.actions);
  }

  /** A 已关连接拒绝许可，C 不发送任何命令。 */
  @Test
  void closedEventConnectionFailsBeforeAnyDaemonCommand() throws Exception {
    browserRegistryA.unregister(eventConnection, connectionGeneration);
    HttpResponse<String> disconnected = openAtB(createRequest(CLAIM));
    assertEquals(409, disconnected.statusCode(), disconnected.body());
    assertEquals(1, admissionRequests.get());
    assertTrue(daemonTransport.actions.isEmpty());
  }

  /** 非登记 claim 不获许可；许可过的 recover 也不能越过原 epoch 围栏。 */
  @Test
  void wrongClaimAndWrongRecoveryEpochFailClosed() throws Exception {
    HttpResponse<String> wrongClaim =
        openAtB(createRequest(UUID.fromString("99999999-9999-4999-8999-999999999999")));
    assertEquals(409, wrongClaim.statusCode(), wrongClaim.body());
    assertEquals(0, daemonTransport.actions.size());
    assertEquals(200, openAtB(createRequest(CLAIM)).statusCode());
    UUID recoveryClaim = UUID.fromString("88888888-8888-4888-8888-888888888888");
    IdeOpenIntent.Recover wrongEpoch =
        new IdeOpenIntent.Recover(CLAIM, eventConnection, DAEMON, 8L);
    browserRegistryA.accept(
        eventConnection,
        connectionGeneration,
        new IdeBrowserUse(
            BROWSER_SESSION,
            2,
            List.of(new IdeBrowserUseView(ENVIRONMENT, VIEW, recoveryClaim, null, wrongEpoch))));
    HttpResponse<String> failedRecovery =
        openAtB(recoverRequest(eventConnection, "2", recoveryClaim, wrongEpoch));
    assertEquals(409, failedRecovery.statusCode(), failedRecovery.body());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.LIST_VIEWS), daemonTransport.actions);
  }

  private HttpResponse<String> openAtB(EnvironmentIdeOpenViewDTO request) throws Exception {
    String path = "/api/ide/environments/" + ENVIRONMENT + "/views/" + VIEW;
    HttpRequest httpRequest =
        HttpRequest.newBuilder(origin(serverB).resolve(path))
            .timeout(TIMEOUT)
            .header("Content-Type", "application/json")
            .header("Origin", originValue(origin(serverB)))
            .header("Cookie", StudioBrowserSession.COOKIE + "=" + STUDIO_SESSION_PROOF)
            .PUT(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(request)))
            .build();
    return HttpClient.newHttpClient().send(httpRequest, HttpResponse.BodyHandlers.ofString());
  }

  private static EnvironmentIdeOpenViewDTO createRequest(UUID claim) {
    return new EnvironmentIdeOpenViewDTO.Create(
        BROWSER_SESSION.toString(),
        NODE_A.toString(),
        CONNECTION.toString(),
        claim.toString(),
        "1",
        null);
  }

  private static EnvironmentIdeOpenViewDTO resumeRequest(
      ConnectionIdentity connection, String revision, UUID claim, String epoch) {
    return new EnvironmentIdeOpenViewDTO.Resume(
        BROWSER_SESSION.toString(),
        connection.eventNodeId().toString(),
        connection.connectionId().toString(),
        claim.toString(),
        revision,
        DAEMON.toString(),
        epoch);
  }

  private static EnvironmentIdeOpenViewDTO recoverRequest(
      ConnectionIdentity connection, String revision, UUID claim, IdeOpenIntent.Recover recover) {
    return new EnvironmentIdeOpenViewDTO.Recover(
        BROWSER_SESSION.toString(),
        connection.eventNodeId().toString(),
        connection.connectionId().toString(),
        claim.toString(),
        revision,
        recover.originalClaimId().toString(),
        recover.originalConnection().eventNodeId().toString(),
        recover.originalConnection().connectionId().toString(),
        recover.expectedDaemonInstanceId() == null
            ? null
            : recover.expectedDaemonInstanceId().toString(),
        recover.expectedBindingEpoch() == null
            ? null
            : Long.toString(recover.expectedBindingEpoch()));
  }

  private HmacClusterInternalAuthentication authentication(UUID node) {
    return new HmacClusterInternalAuthentication(
        SECRET, node, Clock.systemUTC(), Duration.ofSeconds(30), 1024);
  }

  private MockMvc mvc(Object controller) {
    return MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(new ProblemAdvice(new MessageService()))
        .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
        .build();
  }

  private HttpServer server(MockMvc mvc, boolean injectPrincipal) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(serverExecutor);
    server.createContext("/", exchange -> bridge(exchange, mvc, injectPrincipal));
    server.start();
    return server;
  }

  private void bridge(HttpExchange exchange, MockMvc mvc, boolean injectPrincipal)
      throws IOException {
    if (exchange.getRequestURI().getPath().equals(IdeBrowserUsePaths.OPEN_ADMISSION_PATH)) {
      admissionRequests.incrementAndGet();
    }
    try {
      URI uri = URI.create("http://127.0.0.1" + exchange.getRequestURI());
      var builder =
          MockMvcRequestBuilders.request(HttpMethod.valueOf(exchange.getRequestMethod()), uri);
      exchange
          .getRequestHeaders()
          .forEach(
              (name, values) -> {
                if (!"Cookie".equalsIgnoreCase(name)) {
                  values.forEach(value -> builder.header(name, value));
                }
              });
      String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
      if (cookieHeader != null) {
        String expectedCookie = StudioBrowserSession.COOKIE + "=" + STUDIO_SESSION_PROOF;
        if (!expectedCookie.equals(cookieHeader)) {
          throw new IOException("Unexpected Studio cookie fixture");
        }
        builder.cookie(new Cookie(StudioBrowserSession.COOKIE, STUDIO_SESSION_PROOF));
      }
      byte[] body = exchange.getRequestBody().readAllBytes();
      if (body.length > 0) {
        builder.content(body).contentType(MediaType.APPLICATION_JSON);
      }
      if (injectPrincipal) {
        builder.requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL);
      }
      MvcResult result = mvc.perform(builder).andReturn();
      byte[] response = result.getResponse().getContentAsByteArray();
      exchange
          .getResponseHeaders()
          .set(
              "Content-Type",
              Optional.ofNullable(result.getResponse().getContentType())
                  .orElse("application/json"));
      exchange.sendResponseHeaders(
          result.getResponse().getStatus(), response.length == 0 ? -1 : response.length);
      if (response.length > 0) {
        exchange.getResponseBody().write(response);
      }
    } catch (Exception error) {
      byte[] response = error.toString().getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(500, response.length);
      exchange.getResponseBody().write(response);
    } finally {
      exchange.close();
    }
  }

  private static URI origin(HttpServer server) {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
  }

  private static String originValue(URI origin) {
    return origin.getScheme() + "://" + origin.getRawAuthority();
  }

  private static void stop(HttpServer server) {
    if (server != null) {
      server.stop(0);
    }
  }

  private static final class TestRegistry implements ClusterNodeRegistry {
    private volatile Optional<ClusterOwnerRoute> current = Optional.empty();
    private final Map<UUID, URI> origins = new ConcurrentHashMap<>();

    @Override
    public Optional<ClusterOwnerRoute> route(EnvironmentId environmentId) {
      return current;
    }

    @Override
    public Optional<ClusterOwnerRoute> runtimeRoute(EnvironmentId environmentId) {
      return current;
    }

    @Override
    public Optional<URI> liveInternalOrigin(UUID nodeInstanceId) {
      return Optional.ofNullable(origins.get(nodeInstanceId));
    }
  }

  private static final class RecordingIdeTransport extends IdeCommandTransport {
    private final List<IdeAction> actions = new CopyOnWriteArrayList<>();
    private IdeViewSummary view;
    private long revision;

    private RecordingIdeTransport() {
      super(mock(EnvironmentDaemonServer.class));
    }

    @Override
    public IdeRequest requestIde(EnvironmentId environmentId, IdeCommand command) {
      actions.add(command.getAction());
      if (command.getAction() == IdeAction.OPEN_VIEW) {
        long epoch = 5L;
        if (command.getMode() == IdeOpenMode.RESUME) {
          assertEquals(view.getBindingEpoch(), command.getExpectedBindingEpoch());
          epoch = view.getBindingEpoch() + 3L;
        }
        view =
            IdeViewSummary.newBuilder()
                .setViewId(command.getViewId())
                .setBrowserSessionId(command.getBrowserSessionId())
                .setEventNodeId(command.getEventNodeId())
                .setConnectionId(command.getConnectionId())
                .setClaimId(command.getClaimId())
                .setBindingEpoch(epoch)
                .setWorkspacePath("/daemon/workspaces/" + command.getViewId())
                .setState(IdeViewState.OPEN)
                .build();
        revision++;
      }
      IdeResult result =
          IdeResult.newBuilder()
              .setOk(true)
              .setRevision(revision)
              .addAllViews(view == null ? List.of() : List.of(view))
              .build();
      return new IdeRequest(
          new DaemonConnectionIdentity(environmentId, DAEMON.toString()),
          UUID.randomUUID(),
          CompletableFuture.completedFuture(result));
    }

    @Override
    public Optional<DaemonConnectionIdentity> connectionIdentity(EnvironmentId environmentId) {
      return Optional.of(new DaemonConnectionIdentity(environmentId, DAEMON.toString()));
    }

    @Override
    public void sendIdeLease(
        EnvironmentId environmentId,
        DaemonConnectionIdentity expectedIdentity,
        DaemonIdeLease lease) {
      throw new AssertionError("unexpected daemon lease");
    }

    @Override
    public void abandonIde(UUID invocationId) {}
  }
}
