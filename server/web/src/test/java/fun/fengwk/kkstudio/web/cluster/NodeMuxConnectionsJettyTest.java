package fun.fengwk.kkstudio.web.cluster;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.getField;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.ee11.websocket.server.config.JettyWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.component.AbstractLifeCycle;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.filter.ForwardedHeaderFilter;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimePayloadUnavailableException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.cluster.IdeClusterClient;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpcHandlers;
import fun.fengwk.kkstudio.ide.cluster.IdeOwnerRouter;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryRequestDTO;
import fun.fengwk.kkstudio.ide.view.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeDataGrantService;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.cluster.DaemonGrantRpc;
import fun.fengwk.kkstudio.platform.cluster.HmacClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeOpenMode;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeRecoveryResponse;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewSummary;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentNodeRpcAssertions;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentRuntimeRoutingService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateCommandStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.realtime.ClusterRealtimePayloadClient;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimePayloadBuffer;
import fun.fengwk.kkstudio.platform.orchestration.relay.NodeRelayWssAssertions;
import fun.fengwk.kkstudio.web.WebTestIds;
import fun.fengwk.kkstudio.web.events.RealtimePayloadRpcHandler;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

class NodeMuxConnectionsJettyTest {
  private static final String SECRET = "cluster-mux-test-secret-0123456789";
  private static final String RELEASE_VERSION = "test-release";
  private static final String STORE_PASSWORD = "test-store";
  private static final UUID NODE_A = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID NODE_B = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final Duration IDLE = Duration.ofMillis(300);
  private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(4);
  private static final NodeRpc.Procedure<String, String> RPC_ECHO =
      new NodeRpc.Procedure<>("test.echo", String.class, String.class, 64, 64);
  private static final NodeRpc.Procedure<String, String> RPC_FAILURE =
      new NodeRpc.Procedure<>("test.failure", String.class, String.class, 64, 64);
  private static final NodeRpc.Procedure<String, String> RPC_UNKNOWN =
      new NodeRpc.Procedure<>("test.missing", String.class, String.class, 64, 64);

  @TempDir Path temp;

  private TestNode a;
  private TestNode b;
  private HttpClient httpA;
  private HttpClient httpB;
  private HmacClusterInternalAuthentication authA;
  private HmacClusterInternalAuthentication authB;

  @BeforeEach
  void setUp() throws Exception {
    Path serverStore = temp.resolve("node.p12");
    Path certificate = temp.resolve("node.cer");
    keytool(
        serverStore,
        "-genkeypair",
        "-alias",
        "node",
        "-keyalg",
        "EC",
        "-dname",
        "CN=127.0.0.1",
        "-ext",
        "san=ip:127.0.0.1");
    keytool(serverStore, "-exportcert", "-alias", "node", "-file", certificate.toString());
    SSLContext trust = trustContext(certificate);
    httpA = httpClient(trust);
    httpB = httpClient(trust);

    authA = authentication(NODE_A, Clock.systemUTC());
    authB = authentication(NODE_B, Clock.systemUTC());
    a = new TestNode(NODE_A, authA, httpA, serverStore);
    b = new TestNode(NODE_B, authB, httpB, serverStore);
    a.start();
    b.start();
    a.registry.origin(NODE_A, a.origin());
    a.registry.origin(NODE_B, b.origin());
    b.registry.origin(NODE_A, a.origin());
    b.registry.origin(NODE_B, b.origin());
  }

  @AfterEach
  void tearDown() throws Exception {
    if (a != null) {
      a.connections.close();
    }
    if (b != null) {
      b.connections.close();
    }
    if (a != null) {
      a.stop();
    }
    if (b != null) {
      b.stop();
    }
    if (httpA != null) {
      httpA.close();
    }
    if (httpB != null) {
      httpB.close();
    }
  }

  @Test
  @Timeout(35)
  void typedIdeOwnerOpenTraversesRealNodeRpc() throws Exception {
    EnvironmentId environment = EnvironmentId.parse("9007199254740993");
    UUID daemonId = UUID.fromString("44444444-4444-4444-8444-444444444444");
    Long userId = 9007199254741210L;
    UUID browserSessionId = UUID.fromString("66666666-6666-4666-8666-666666666666");
    UUID eventNodeId = UUID.fromString("77777777-7777-4777-8777-777777777777");
    UUID connectionId = UUID.fromString("88888888-8888-4888-8888-888888888888");
    StudioSessionDigest digest = new StudioSessionDigest("0123456789abcdef".repeat(4));
    String studioOrigin = "https://studio.example.com";
    String ideOrigin = "https://ide.example.com";
    StudioPrincipal principal = new StudioPrincipal(userId, StudioRole.USER);
    b.ownerRoutes.setRoute(environment, ClusterOwnerRoute.local(NODE_B));
    a.ownerRoutes.setRoute(environment, ClusterOwnerRoute.remote(NODE_B));

    try (NodeRpc clientRpc = new NodeRpc(a.connections, JsonMapper.builder().build());
        NodeRpc ownerRpc = new NodeRpc(b.connections, JsonMapper.builder().build())) {
      RecordingIdeTransport ownerTransport = new RecordingIdeTransport(environment, daemonId);
      CapturingIdeViewService ownerService =
          new CapturingIdeViewService(ownerTransport, allowedIdeBrowserUse());
      new IdeNodeRpcHandlers(
          ownerRpc, b.ownerRoutes, NODE_B, ownerService, mock(IdeBrowserUseRegistry.class));
      IdeViewService localService = mock(IdeViewService.class);
      IdeOwnerRouter router =
          new IdeOwnerRouter(a.ownerRoutes, new IdeClusterClient(clientRpc), localService);
      var recovery =
          router.recovery(
              environment, new IdeRecoveryRequestDTO("", "", "", 0, 0, false), principal);
      assertTrue(recovery.entries().isEmpty());
      IdeCommand query = ownerTransport.commands.getLast();
      assertEquals(IdeAction.RECOVERY, query.getAction());
      assertEquals(userId.longValue(), query.getActorId());
      assertTrue(query.hasRecovery());

      String firstView = "aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa";
      String firstClaim = "99999999-9999-4999-8999-999999999999";
      EnvironmentIdeViewDTO first =
          router.openView(
              environment,
              firstView,
              createRequest(
                  browserSessionId, eventNodeId, connectionId, firstClaim, "/fixtures/project"),
              principal,
              digest,
              studioOrigin,
              ideOrigin);
      assertEquals(1, countAction(ownerTransport.commands, IdeAction.OPEN_VIEW));
      assertEquals(1, ownerService.openRequests.size(), "the owner executes the typed RPC once");
      assertEquals("/fixtures/project", first.getDirectory());
      assertAbsoluteIdeEntry(first, ideOrigin, environment, firstView);

      String zeroRootView = "bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb";
      EnvironmentIdeViewDTO zeroRoot =
          router.openView(
              environment,
              zeroRootView,
              createRequest(
                  browserSessionId,
                  eventNodeId,
                  connectionId,
                  "aaaaaaaa-9999-4999-8999-999999999999",
                  null),
              principal,
              digest,
              studioOrigin,
              ideOrigin);
      assertEquals(2, countAction(ownerTransport.commands, IdeAction.OPEN_VIEW));
      assertNull(zeroRoot.getDirectory());
      assertAbsoluteIdeEntry(zeroRoot, ideOrigin, environment, zeroRootView);
      IdeCommand zeroRootCommand =
          ownerTransport.commands.stream()
              .filter(command -> command.getAction() == IdeAction.OPEN_VIEW)
              .filter(command -> command.getViewId().equals(zeroRootView))
              .findFirst()
              .orElseThrow();
      assertFalse(zeroRootCommand.hasDirectory(), "zero-root views have no synthetic directory");

      EnvironmentIdeViewDTO resumed =
          router.openView(
              environment,
              firstView,
              new EnvironmentIdeOpenViewDTO.Resume(
                  browserSessionId.toString(),
                  eventNodeId.toString(),
                  connectionId.toString(),
                  firstClaim,
                  "1",
                  daemonId.toString(),
                  "7"),
              principal,
              digest,
              studioOrigin,
              ideOrigin);
      assertEquals(3, countAction(ownerTransport.commands, IdeAction.OPEN_VIEW));
      assertEquals("RESUME", ownerTransport.commands.getLast().getMode().name());
      assertAbsoluteIdeEntry(resumed, ideOrigin, environment, firstView);

      String uncertainView = "dddddddd-4444-4444-8444-dddddddddddd";
      ownerTransport.outcomeUnknownOnNextOpen = true;
      EnvironmentIdeViewDTO reconciled =
          router.openView(
              environment,
              uncertainView,
              createRequest(
                  browserSessionId,
                  eventNodeId,
                  connectionId,
                  "bbbbbbbb-9999-4999-8999-999999999999",
                  "/fixtures/uncertain"),
              principal,
              digest,
              studioOrigin,
              ideOrigin);
      assertEquals(4, countAction(ownerTransport.commands, IdeAction.OPEN_VIEW));
      assertEquals(1, countAction(ownerTransport.commands, IdeAction.LIST_VIEWS));
      assertEquals("/fixtures/uncertain", reconciled.getDirectory());
      assertAbsoluteIdeEntry(reconciled, ideOrigin, environment, uncertainView);

      assertEquals(4, ownerService.openRequests.size());
      assertTrue(
          ownerService.openRequests.stream()
              .allMatch(
                  open ->
                      principal.equals(open.principal())
                          && digest.equals(open.studioSessionDigest())
                          && studioOrigin.equals(open.studioOrigin())
                          && ideOrigin.equals(open.ideOrigin())));
      assertTrue(
          b.servlet.upgrades.get() > 0, "the owner must receive authenticated NodeRpc traffic");
      verifyNoInteractions(localService);
    }
  }

  @Test
  @Timeout(35)
  void relayUsesAuthenticatedWssAndOpensOnlyTheLocalCurrentTarget() throws Exception {
    b.connections.register("rpc", NodeMuxConnectionsJettyTest::echo);
    // Keep the carrier open while checking both counters: one idle peer could otherwise close it
    // and hide a leaked relay lease on the other peer.
    try (var held = a.connections.open(NODE_B, "rpc", 1, new byte[0], OPEN_TIMEOUT)) {
      held.mux().awaitAcknowledgment();
      NodeRelayWssAssertions.exchange(
          a.connections, b.connections, ClusterOwnerRoute.remote(NODE_B));
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> {
                assertEquals(
                    1, retainedStreams(a.connections, NODE_B), "only the probe at the origin");
                assertEquals(
                    1, retainedStreams(b.connections, NODE_A), "only the probe at the owner");
              });
      assertExchange(held, "release", "reply:release");
    }
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertNull(retainedStreams(a.connections, NODE_B));
              assertNull(retainedStreams(b.connections, NODE_A));
            });
    assertEquals(1, b.servlet.upgrades.get());
    assertEquals(b.servlet.requests.get(), b.servlet.secureRequests.get());
  }

  @Test
  @Timeout(35)
  void execRelayGrantIsIssuedRemotelyBeforeRelayAdmission() throws Exception {
    NodeRelayWssAssertions.issueExecGrantBeforeRelay(
        a.connections, b.connections, ClusterOwnerRoute.remote(NODE_B));
    assertTrue(b.servlet.upgrades.get() > 0);
    assertEquals(b.servlet.requests.get(), b.servlet.secureRequests.get());
  }

  @Test
  @Timeout(35)
  void simultaneousWssAdmissionsReuseStreamsIdleDrainAndRedial() throws Exception {
    CyclicBarrier simultaneousUpgrades = new CyclicBarrier(2);
    a.initialUpgradeBarrier = simultaneousUpgrades;
    b.initialUpgradeBarrier = simultaneousUpgrades;
    b.connections.register("rpc", NodeMuxConnectionsJettyTest::echo);
    a.connections.register("rpc", NodeMuxConnectionsJettyTest::echo);

    var pool = Executors.newFixedThreadPool(2);
    try {
      var openingA =
          pool.submit(() -> a.connections.open(NODE_B, "rpc", 1, new byte[] {7}, OPEN_TIMEOUT));
      var openingB =
          pool.submit(() -> b.connections.open(NODE_A, "rpc", 1, new byte[] {8}, OPEN_TIMEOUT));
      try (NodeMuxConnections.Stream streamA = openingA.get(10, TimeUnit.SECONDS);
          NodeMuxConnections.Stream streamB = openingB.get(10, TimeUnit.SECONDS)) {
        assertExchange(streamA, "request-a", "reply:request-a");
        assertExchange(streamB, "request-b", "reply:request-b");
      }
    } finally {
      pool.shutdownNow();
    }

    assertTrue(a.servlet.firstResponse.await(5, TimeUnit.SECONDS));
    assertTrue(b.servlet.firstResponse.await(5, TimeUnit.SECONDS));
    assertEquals(1, a.servlet.requests.get(), "both dials must reach the peer before admission");
    assertEquals(1, b.servlet.requests.get(), "both dials must reach the peer before admission");
    assertEquals(0, a.servlet.upgrades.get(), "the lower UUID must yield its inbound upgrade");
    assertEquals(1, b.servlet.upgrades.get(), "exactly one WebSocket carrier is accepted");
    assertEquals(1, a.servlet.conflicts.get());
    assertEquals(0, b.servlet.conflicts.get());
    assertEquals(1, a.servlet.secureRequests.get());
    assertEquals(1, b.servlet.secureRequests.get());
    try (var unsupported = a.connections.open(NODE_B, "relay", 1, new byte[0], OPEN_TIMEOUT)) {
      assertThrows(MuxException.class, unsupported.mux()::awaitAcknowledgment);
    }

    NodeMuxConnections.Stream cancelled =
        a.connections.open(NODE_B, "rpc", 1, new byte[] {9}, OPEN_TIMEOUT);
    cancelled.close();
    try (NodeMuxConnections.Stream reused =
        a.connections.open(NODE_B, "rpc", 1, new byte[] {10}, OPEN_TIMEOUT)) {
      assertExchange(reused, "reuse", "reply:reuse");
    }
    assertEquals(
        1, b.servlet.upgrades.get(), "OPEN and stream cancellation must reuse the carrier");

    NodeMuxConnections.Stream held =
        a.connections.open(NODE_B, "rpc", 1, new byte[] {11}, OPEN_TIMEOUT);
    held.mux().awaitAcknowledgment();
    Thread.sleep(IDLE.toMillis() * 3);
    try (NodeMuxConnections.Stream another =
        a.connections.open(NODE_B, "rpc", 1, new byte[] {12}, OPEN_TIMEOUT)) {
      assertExchange(another, "held", "reply:held");
    }
    assertEquals(1, b.servlet.upgrades.get(), "an active stream prevents idle carrier shutdown");
    assertExchange(held, "release", "reply:release");
    Thread.sleep(IDLE.toMillis() * 3);

    NodeMuxConnections.Stream redial = openAfterIdleDrain();
    try (redial) {
      assertExchange(redial, "redial", "reply:redial");
    }
    assertEquals(2, b.servlet.upgrades.get(), "an idle carrier is drained and replaced once");

    try (var active = a.connections.open(NODE_B, "rpc", 1, new byte[0], OPEN_TIMEOUT)) {
      active.mux().awaitAcknowledgment();
      a.connections.close();
      assertThrows(IOException.class, () -> active.mux().input().read());
    }
    assertThrows(
        IOException.class, () -> a.connections.open(NODE_B, "rpc", 1, new byte[0], OPEN_TIMEOUT));
  }

  @Test
  @Timeout(20)
  void timedOutOpenIsNotSentWhenTheSharedUpgradeCompletes() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    b.servlet.beforeFirstUpgrade =
        () -> {
          entered.countDown();
          try {
            if (!release.await(5, TimeUnit.SECONDS)) {
              throw new IllegalStateException("Test did not release the upgrade");
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
        };
    var opens = new AtomicInteger();
    b.connections.register(
        "rpc",
        (peer, stream) -> {
          opens.incrementAndGet();
          echo(peer, stream);
        });
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var expired =
          executor.submit(
              () -> a.connections.open(NODE_B, "rpc", 1, new byte[] {1}, Duration.ofSeconds(2)));
      try {
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        var failure =
            assertThrows(ExecutionException.class, () -> expired.get(4, TimeUnit.SECONDS));
        var error = assertInstanceOf(IOException.class, failure.getCause());
        assertInstanceOf(TimeoutException.class, error.getCause());
      } finally {
        release.countDown();
      }
      try (var next = a.connections.open(NODE_B, "rpc", 1, new byte[] {2}, OPEN_TIMEOUT)) {
        assertExchange(next, "next", "reply:next");
      }
    }
    assertTrue(b.servlet.firstResponse.await(5, TimeUnit.SECONDS));
    assertEquals(1, b.servlet.requests.get());
    assertEquals(1, b.servlet.upgrades.get());
    assertEquals(1, opens.get());
  }

  @Test
  @Timeout(25)
  void tlsEndpointRejectsWrongVersionHmacAndStaleAuthentication() throws Exception {
    String source = NODE_B.toString();
    String validPath =
        NodeMuxConnections.PATH + "?source=" + source + "&version=" + encoded(RELEASE_VERSION);
    ServerConnector plain = new ServerConnector(a.server);
    plain.setHost("127.0.0.1");
    a.server.addConnector(plain);
    plain.start();
    assertRejected(
        URI.create("ws://127.0.0.1:" + plain.getLocalPort() + validPath),
        authB.sign("GET", validPath, NODE_A),
        400);
    String malformedPath = NodeMuxConnections.PATH + "?source=x";
    assertRejected(wss(malformedPath), authB.sign("GET", malformedPath, NODE_A), 403);
    String wrongVersionPath =
        NodeMuxConnections.PATH + "?source=" + source + "&version=" + encoded("other-version");
    assertRejected(wss(wrongVersionPath), authB.sign("GET", wrongVersionPath, NODE_A), 403);

    var badSignature = new HashMap<>(authB.sign("GET", validPath, NODE_A));
    badSignature.compute(
        HmacClusterInternalAuthentication.HEADER_SIGNATURE, (key, value) -> value + "tampered");
    assertRejected(wss(validPath), badSignature, 403);

    var staleAuth = authentication(NODE_B, Clock.offset(Clock.systemUTC(), Duration.ofMinutes(-2)));
    assertRejected(wss(validPath), staleAuth.sign("GET", validPath, NODE_A), 403);
    a.registry.origins.remove(NODE_B);
    assertRejected(wss(validPath), authB.sign("GET", validPath, NODE_A), 403);
    assertThrows(
        IOException.class, () -> a.connections.open(NODE_B, "rpc", 1, new byte[0], OPEN_TIMEOUT));
    assertEquals(0, a.servlet.upgrades.get());
  }

  @Test
  @Timeout(30)
  void trustedTlsProxyAuthorityAdmitsOnlySanitizedForwardedClusterUpgrade() throws Exception {
    try (var proxy = new ProxyFixture().start()) {
      var businessCalls = new AtomicInteger();
      proxy.backendConnections.register(
          "rpc",
          (peer, stream) -> {
            businessCalls.incrementAndGet();
            echo(peer, stream);
          });

      try (var stream = proxy.client.open(NODE_B, "rpc", 1, new byte[] {21}, OPEN_TIMEOUT)) {
        assertExchange(stream, "through-proxy", "reply:through-proxy");
      }
      assertEquals("https", proxy.backend.servlet.scheme.get());
      assertEquals("127.0.0.1", proxy.backend.servlet.host.get());
      assertEquals(proxy.proxy.port(), proxy.backend.servlet.port.get());
      assertTrue(proxy.proxy.port() != proxy.backend.port());
      assertEquals(proxy.proxy.forwardedHeader(), proxy.proxy.lastForwarded.get());

      String path = releasePath(NODE_A);
      proxy.proxy.forwardedAuthority.set("127.0.0.1:" + proxy.backend.port());
      assertRejected(httpA, proxy.proxy.wss(path), authA.sign("GET", path, NODE_B), 403);

      proxy.proxy.forwardedAuthority.set(proxy.proxy.authority());
      var spoofedForwarding = new HashMap<String, String>();
      spoofedForwarding.put("Forwarded", "proto=https;host=attacker.invalid");
      spoofedForwarding.put("X-Forwarded-Host", "attacker.invalid");
      spoofedForwarding.put("X-Forwarded-Proto", "https");
      assertRejected(httpA, proxy.proxy.wss(path), spoofedForwarding, 403);
      assertEquals(proxy.proxy.forwardedHeader(), proxy.proxy.lastForwarded.get());

      URI backend = URI.create("ws://127.0.0.1:" + proxy.backend.port() + path);
      assertRejected(httpA, backend, Map.of("Forwarded", proxy.proxy.forwardedHeader()), 403);
      assertRejected(httpA, backend, authA.sign("GET", path, NODE_B), 400);
      assertEquals("http", proxy.backend.servlet.scheme.get());
      assertEquals("127.0.0.1", proxy.backend.servlet.host.get());
      assertEquals(proxy.backend.port(), proxy.backend.servlet.port.get());
      assertEquals(1, businessCalls.get());
    }
  }

  @Test
  @Timeout(20)
  void nodeRpcCarriesAuthenticatedCallsTypedFailuresUnknownProceduresAndReusesTheCarrier()
      throws Exception {
    try (NodeRpc client = new NodeRpc(a.connections, JsonMapper.builder().build());
        NodeRpc server = new NodeRpc(b.connections, JsonMapper.builder().build())) {
      server.register(
          RPC_ECHO,
          (peer, request) -> {
            assertEquals(NODE_A, peer);
            return "reply:" + request;
          });
      server.register(
          RPC_FAILURE,
          (peer, request) -> {
            throw new NodeRpc.Failure("test_rejected", "request rejected");
          });
      try (RealtimePayloadBuffer payloads = new RealtimePayloadBuffer()) {
        new RealtimePayloadRpcHandler(server, payloads);
        var realtimeClient = new ClusterRealtimePayloadClient(client);
        Long threadId = WebTestIds.nextId();
        UUID payloadId = payloads.put(threadId, "{\"event\":\"payload\"}").orElseThrow();
        assertEquals("{\"event\":\"payload\"}", realtimeClient.fetch(NODE_B, threadId, payloadId));
        assertThrows(
            RealtimePayloadUnavailableException.class,
            () -> realtimeClient.fetch(NODE_B, threadId, UUID.randomUUID()));
      }

      assertEquals("reply:hello", client.call(NODE_B, RPC_ECHO, "hello", OPEN_TIMEOUT));
      assertEquals(
          NodeRpc.REQUEST_TOO_LARGE,
          assertThrows(
                  NodeRpc.Failure.class,
                  () ->
                      client.call(
                          NODE_B, RPC_ECHO, "x".repeat(RPC_ECHO.maxRequestBytes()), OPEN_TIMEOUT))
              .code());
      var smallReply = new NodeRpc.Procedure<>(RPC_ECHO.name(), String.class, String.class, 64, 1);
      assertEquals(
          NodeRpc.RESPONSE_TOO_LARGE,
          assertThrows(
                  NodeRpc.Failure.class,
                  () -> client.call(NODE_B, smallReply, "hello", OPEN_TIMEOUT))
              .code());
      var mismatchedReply =
          new NodeRpc.Procedure<>(RPC_ECHO.name(), String.class, Integer.class, 64, 64);
      assertEquals(
          NodeRpc.INVALID_RESPONSE,
          assertThrows(
                  NodeRpc.Failure.class,
                  () -> client.call(NODE_B, mismatchedReply, "hello", OPEN_TIMEOUT))
              .code());
      NodeRpc.Failure failure =
          assertThrows(
              NodeRpc.Failure.class, () -> client.call(NODE_B, RPC_FAILURE, "no", OPEN_TIMEOUT));
      assertEquals("test_rejected", failure.code());
      assertEquals("request rejected", failure.getMessage());
      assertFalse(
          assertThrows(
                  NodeRpc.Unavailable.class,
                  () -> client.call(NODE_B, RPC_UNKNOWN, "unknown", OPEN_TIMEOUT))
              .admitted());
      assertEquals("reply:again", client.call(NODE_B, RPC_ECHO, "again", OPEN_TIMEOUT));
    }
    assertEquals(1, b.servlet.upgrades.get(), "RPC calls must reuse the authenticated carrier");
  }

  @Test
  @Timeout(20)
  void daemonGrantProceduresReachTheRemoteOwnerOverTypedNodeRpc() throws Exception {
    Long environmentId = 9007199254740993L;
    Long userId = 9007199254741211L;
    UUID sessionId = UUID.fromString("77777777-7777-4777-8777-777777777777");
    UUID holderId = UUID.fromString("66666666-6666-4666-8666-666666666666");
    Long operationId = 9007199254741212L;
    String daemonInstanceId = "88888888-8888-4888-8888-888888888888";
    byte[] subjectKey = new byte[32];
    byte[] params = new byte[] {1, 2, 3, 4};
    var owner = new DaemonGrantRegistry.Owner(userId, sessionId, holderId);
    var upsert = new AtomicReference<DaemonGrantRpc.UpsertRequest>();
    var revoke = new AtomicReference<DaemonGrantRpc.RevokeRequest>();
    var endExecution = new AtomicReference<DaemonGrantRpc.EndExecutionRequest>();

    try (NodeRpc client = new NodeRpc(a.connections, JsonMapper.builder().build());
        NodeRpc ownerRpc = new NodeRpc(b.connections, JsonMapper.builder().build())) {
      ownerRpc.register(
          DaemonGrantRpc.UPSERT,
          (peer, request) -> {
            assertEquals(NODE_A, peer);
            upsert.set(request);
            return new DaemonGrantRpc.Ack(true);
          });
      ownerRpc.register(
          DaemonGrantRpc.REVOKE,
          (peer, request) -> {
            assertEquals(NODE_A, peer);
            revoke.set(request);
            return new DaemonGrantRpc.Ack(true);
          });
      ownerRpc.register(
          DaemonGrantRpc.END_EXECUTION,
          (peer, request) -> {
            assertEquals(NODE_A, peer);
            endExecution.set(request);
            return new DaemonGrantRpc.Ack(true);
          });

      var grantAck =
          client.call(
              NODE_B,
              DaemonGrantRpc.UPSERT,
              new DaemonGrantRpc.UpsertRequest(
                  environmentId,
                  daemonInstanceId,
                  owner,
                  subjectKey,
                  "exec",
                  operationId.toString(),
                  params),
              OPEN_TIMEOUT);
      var revokeAck =
          client.call(
              NODE_B,
              DaemonGrantRpc.REVOKE,
              new DaemonGrantRpc.RevokeRequest(
                  environmentId, daemonInstanceId, holderId, "exec", operationId.toString()),
              OPEN_TIMEOUT);
      var endAck =
          client.call(
              NODE_B,
              DaemonGrantRpc.END_EXECUTION,
              new DaemonGrantRpc.EndExecutionRequest(environmentId, daemonInstanceId, owner),
              OPEN_TIMEOUT);

      assertTrue(grantAck.applied());
      assertTrue(revokeAck.applied());
      assertTrue(endAck.applied());
      assertEquals(environmentId, upsert.get().environmentId());
      assertEquals(daemonInstanceId, upsert.get().daemonInstanceId());
      assertEquals(owner, upsert.get().owner());
      assertArrayEquals(subjectKey, upsert.get().subjectKey());
      assertEquals("exec", upsert.get().streamType());
      assertEquals(operationId.toString(), upsert.get().reference());
      assertArrayEquals(params, upsert.get().params());
      assertEquals(
          new DaemonGrantRpc.RevokeRequest(
              environmentId, daemonInstanceId, holderId, "exec", operationId.toString()),
          revoke.get());
      assertEquals(
          new DaemonGrantRpc.EndExecutionRequest(environmentId, daemonInstanceId, owner),
          endExecution.get());
    }
    assertEquals(1, b.servlet.upgrades.get(), "grant RPC calls must use the authenticated carrier");
  }

  @Test
  @Timeout(20)
  void nodeRpcRejectsMalformedAndOversizedRequestsAndDoesNotReplayAfterAdmittedDeadline()
      throws Exception {
    var invocations = new AtomicInteger();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (NodeRpc client = new NodeRpc(a.connections, JsonMapper.builder().build());
        NodeRpc server = new NodeRpc(b.connections, JsonMapper.builder().build())) {
      server.register(
          RPC_ECHO,
          (peer, request) -> {
            invocations.incrementAndGet();
            if (request.equals("slow")) {
              entered.countDown();
              try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                  throw new IOException("Test did not release the blocked RPC");
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for test release", e);
              }
            }
            return "reply:" + request;
          });

      assertMalformedRpcRequest(new byte[] {'{'});
      assertMalformedRpcRequest(new byte[65]);
      assertEquals(0, invocations.get(), "invalid packets must not reach the procedure handler");

      try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        var expired =
            executor.submit(() -> client.call(NODE_B, RPC_ECHO, "slow", Duration.ofMillis(350)));
        assertTrue(entered.await(3, TimeUnit.SECONDS), "the request reached its handler");
        var failure =
            assertThrows(ExecutionException.class, () -> expired.get(3, TimeUnit.SECONDS));
        NodeRpc.Unavailable timeout =
            assertInstanceOf(NodeRpc.Unavailable.class, failure.getCause());
        assertTrue(timeout.admitted(), "the peer acknowledged the stream before the deadline");
      }
      assertEquals(1, invocations.get(), "an admitted timeout must not replay the procedure");
      release.countDown();
      assertEquals("reply:next", client.call(NODE_B, RPC_ECHO, "next", OPEN_TIMEOUT));
      assertEquals(2, invocations.get(), "only the explicit second call may invoke the handler");
    } finally {
      release.countDown();
    }
    assertEquals(1, b.servlet.upgrades.get(), "deadline reset must leave the carrier reusable");
  }

  @Test
  @Timeout(25)
  void remoteManagedUpdateReturnsReceiptAfterOldFiveSecondDeadline() throws Exception {
    var environment = EnvironmentId.of(1L);
    var localUpdates = mock(EnvironmentUpdateService.class);
    var ownerUpdates = mock(EnvironmentUpdateService.class);
    var probing = new CountDownLatch(1);
    var releaseProbe = new CountDownLatch(1);
    var reply = new EnvironmentUpdateStartDTO();
    reply.setCommandStatus(EnvironmentUpdateCommandStatus.SENT_UNCONFIRMED);
    var snapshot = new EnvironmentRuntimeStatusDTO();
    snapshot.setRevision(7L);
    reply.setRuntimeStatus(snapshot);
    when(ownerUpdates.startUpdate(environment))
        .thenAnswer(
            invocation -> {
              probing.countDown();
              assertTrue(releaseProbe.await(15, TimeUnit.SECONDS));
              return reply;
            });

    try (var client = new NodeRpc(a.connections, JsonMapper.builder().build());
        var owner = new NodeRpc(b.connections, JsonMapper.builder().build());
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var routing =
          remoteManagedUpdateRouting(environment, client, owner, localUpdates, ownerUpdates);
      var result = executor.submit(() -> routing.startUpdate(environment));
      try {
        assertTrue(probing.await(5, TimeUnit.SECONDS));
        // The old server-side deadline would already have failed the future with a domain error.
        assertThrows(TimeoutException.class, () -> result.get(6, TimeUnit.SECONDS));
      } finally {
        releaseProbe.countDown();
      }
      assertEquals(reply, result.get(5, TimeUnit.SECONDS));
      verify(ownerUpdates).startUpdate(environment);
      verifyNoInteractions(localUpdates);
    }
  }

  @Test
  @Timeout(30)
  void remoteManagedUpdateCanOutliveCallerDeadlineWithoutReplayOrFallback() throws Exception {
    var environment = EnvironmentId.of(1L);
    var localUpdates = mock(EnvironmentUpdateService.class);
    var ownerUpdates = mock(EnvironmentUpdateService.class);
    var probing = new CountDownLatch(1);
    var releaseProbe = new CountDownLatch(1);
    var probeReturned = new CountDownLatch(1);
    when(ownerUpdates.startUpdate(environment))
        .thenAnswer(
            invocation -> {
              // Stand in for a slow release probe; no GitHub or Daemon traffic.
              probing.countDown();
              assertTrue(releaseProbe.await(25, TimeUnit.SECONDS));
              probeReturned.countDown();
              return new EnvironmentUpdateStartDTO();
            });

    try (var client = new NodeRpc(a.connections, JsonMapper.builder().build());
        var owner = new NodeRpc(b.connections, JsonMapper.builder().build());
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var routing =
          remoteManagedUpdateRouting(environment, client, owner, localUpdates, ownerUpdates);
      try {
        var result = executor.submit(() -> routing.startUpdate(environment));
        assertTrue(probing.await(5, TimeUnit.SECONDS));
        var failure =
            assertThrows(ExecutionException.class, () -> result.get(20, TimeUnit.SECONDS));
        var unavailable = assertInstanceOf(DomainException.class, failure.getCause());
        assertEquals("ENVIRONMENT_UNAVAILABLE", unavailable.reason());
        assertTrue(assertInstanceOf(NodeRpc.Unavailable.class, unavailable.getCause()).admitted());
        assertEquals(
            1, probeReturned.getCount(), "the caller timed out while the owner was probing");
      } finally {
        releaseProbe.countDown();
      }
      assertTrue(probeReturned.await(5, TimeUnit.SECONDS), "the owner can continue after timeout");
      verify(ownerUpdates).startUpdate(environment);
      verifyNoInteractions(localUpdates);
    }
  }

  private static EnvironmentRuntimeRoutingService remoteManagedUpdateRouting(
      EnvironmentId environment,
      NodeRpc client,
      NodeRpc owner,
      EnvironmentUpdateService localUpdates,
      EnvironmentUpdateService ownerUpdates) {
    var callerRoutes = mock(EnvironmentOwnerRoutes.class);
    var ownerRoutes = mock(EnvironmentOwnerRoutes.class);
    when(callerRoutes.route(environment)).thenReturn(Optional.of(ClusterOwnerRoute.remote(NODE_B)));
    when(ownerRoutes.route(environment)).thenReturn(Optional.of(ClusterOwnerRoute.local(NODE_B)));
    EnvironmentNodeRpcAssertions.registerRuntimeHandlers(owner, ownerRoutes, ownerUpdates);
    return new EnvironmentRuntimeRoutingService(localUpdates, callerRoutes, client);
  }

  private void assertMalformedRpcRequest(byte[] packet) throws Exception {
    try (var stream =
        a.connections.open(
            NODE_B, "rpc", 1, RPC_ECHO.name().getBytes(StandardCharsets.US_ASCII), OPEN_TIMEOUT)) {
      stream.mux().awaitAcknowledgment();
      // The peer may reset as soon as it reads the length prefix, so any later step can fail first.
      assertThrows(
          IOException.class,
          () -> {
            MuxMessages.write(stream.mux().output(), packet, 128);
            stream.mux().output().close();
            stream.mux().input().read();
          });
    }
  }

  private static Integer retainedStreams(NodeMuxConnections connections, UUID peer) {
    var lock = (ReentrantLock) getField(connections, "lock");
    lock.lock();
    try {
      var pair = ((Map<?, ?>) getField(connections, "pairs")).get(peer);
      return pair == null ? null : (Integer) getField(pair, "streams");
    } finally {
      lock.unlock();
    }
  }

  private NodeMuxConnections.Stream openAfterIdleDrain() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    IOException last = null;
    while (System.nanoTime() < deadline) {
      try {
        return a.connections.open(NODE_B, "rpc", 1, new byte[] {13}, OPEN_TIMEOUT);
      } catch (IOException draining) {
        last = draining;
        Thread.sleep(50);
      }
    }
    throw new AssertionError("Idle carrier did not become redialable", last);
  }

  private URI wss(String path) {
    return URI.create("wss://127.0.0.1:" + a.port() + path);
  }

  private void assertRejected(URI endpoint, Map<String, String> headers, int status)
      throws Exception {
    assertRejected(httpA, endpoint, headers, status);
  }

  private void assertRejected(
      HttpClient http, URI endpoint, Map<String, String> headers, int status) throws Exception {
    var builder = http.newWebSocketBuilder();
    headers.forEach(builder::header);
    ExecutionException rejection =
        assertThrows(
            ExecutionException.class,
            () ->
                builder.buildAsync(endpoint, new WebSocket.Listener() {}).get(5, TimeUnit.SECONDS));
    var handshake = assertInstanceOf(WebSocketHandshakeException.class, rejection.getCause());
    assertEquals(status, handshake.getResponse().statusCode());
  }

  private static void assertExchange(
      NodeMuxConnections.Stream stream, String request, String expectedReply) throws IOException {
    MuxStream mux = stream.mux();
    mux.output().write(request.getBytes(StandardCharsets.UTF_8));
    mux.output().close();
    byte[] reply = mux.input().readAllBytes();
    assertEquals(expectedReply, new String(reply, StandardCharsets.UTF_8));
    stream.complete();
  }

  private static void echo(UUID peer, NodeMuxConnections.Stream stream) throws IOException {
    MuxStream mux = stream.mux();
    mux.acknowledge(stream.mux().parameters());
    byte[] request = mux.input().readAllBytes();
    mux.output()
        .write(
            ("reply:" + new String(request, StandardCharsets.UTF_8))
                .getBytes(StandardCharsets.UTF_8));
    mux.output().close();
    stream.complete();
  }

  private static String releasePath(UUID source) throws IOException {
    var resource = NodeMuxConnections.class.getResourceAsStream("release-version.txt");
    assertTrue(resource != null, "generated cluster release version resource is required");
    try (resource) {
      String version = new String(resource.readAllBytes(), StandardCharsets.UTF_8).strip();
      assertTrue(!version.isEmpty() && !version.equals("${project.version}"));
      return NodeMuxConnections.PATH + "?source=" + source + "&version=" + encoded(version);
    }
  }

  private static String encoded(String value) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  private static HmacClusterInternalAuthentication authentication(UUID node, Clock clock) {
    return new HmacClusterInternalAuthentication(SECRET, node, clock, Duration.ofSeconds(30), 256);
  }

  private static HttpClient httpClient(SSLContext trust) {
    return HttpClient.newBuilder()
        .sslContext(trust)
        .proxy(HttpClient.Builder.NO_PROXY)
        .version(HttpClient.Version.HTTP_1_1)
        .build();
  }

  private static SSLContext trustContext(Path certificate) throws Exception {
    KeyStore trust = KeyStore.getInstance("PKCS12");
    trust.load(null, null);
    try (var input = Files.newInputStream(certificate)) {
      trust.setCertificateEntry(
          "node", CertificateFactory.getInstance("X.509").generateCertificate(input));
    }
    TrustManagerFactory managers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    managers.init(trust);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, managers.getTrustManagers(), null);
    return context;
  }

  private static void keytool(Path store, String... arguments) throws Exception {
    List<String> command =
        new ArrayList<>(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-keystore",
                store.toString(),
                "-storetype",
                "PKCS12",
                "-storepass",
                STORE_PASSWORD));
    command.addAll(List.of(arguments));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    try {
      assertTrue(process.waitFor(10, TimeUnit.SECONDS), "keytool timed out");
      assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  void backendStartFailureClosesProxyAndBothConnections() throws Exception {
    var fixture = new ProxyFixture();
    var failure = new IOException("backend startup rejected");
    fixture.backend.server.addBean(
        new AbstractLifeCycle() {
          @Override
          protected void doStart() throws Exception {
            assertTrue(fixture.proxy.acceptor.isAlive());
            throw failure;
          }
        },
        true);
    try {
      assertEquals(failure, assertThrows(IOException.class, fixture::start));
      assertTrue(fixture.proxy.listener.isClosed());
      assertFalse(fixture.proxy.acceptor.isAlive());
      for (var connections : List.of(fixture.client, fixture.backendConnections)) {
        assertThrows(
            IllegalStateException.class,
            () -> connections.register("rpc", NodeMuxConnectionsJettyTest::echo));
      }
    } finally {
      fixture.close();
    }
  }

  private final class ProxyFixture implements AutoCloseable {
    TlsForwardingProxy proxy;
    final TestRegistry clientRegistry = new TestRegistry();
    final TestRegistry backendRegistry = new TestRegistry();
    final NodeMuxConnections client;
    final NodeMuxConnections backendConnections;
    final ProxyBackend backend;

    ProxyFixture() {
      client = new NodeMuxConnections(NODE_A, clientRegistry, authA, httpA);
      backendConnections = new NodeMuxConnections(NODE_B, backendRegistry, authB, httpB);
      backend = new ProxyBackend(backendConnections);
    }

    ProxyFixture start() throws Exception {
      try {
        proxy = new TlsForwardingProxy(temp.resolve("node.p12"));
        clientRegistry.origin(NODE_A, a.origin());
        clientRegistry.origin(NODE_B, proxy.origin());
        backendRegistry.origin(NODE_A, a.origin());
        backendRegistry.origin(NODE_B, proxy.origin());
        proxy.start();
        backend.start();
        proxy.backendPort = backend.port();
        return this;
      } catch (Exception | Error failure) {
        try (var fixture = this) {
          throw failure;
        }
      }
    }

    @Override
    public void close() throws Exception {
      try (var listener = proxy;
          AutoCloseable server = backend::stop;
          backendConnections;
          client) {
        // Close every resource even when the preceding cleanup fails.
      }
    }
  }

  private final class ProxyBackend {
    final Server server = new Server();
    final ServerConnector connector = new ServerConnector(server);
    final ProxyServlet servlet;

    ProxyBackend(NodeMuxConnections connections) {
      servlet = new ProxyServlet(new ClusterMuxWebSocketController(connections));
      connector.setHost("127.0.0.1");
      connector.setPort(0);
      server.addConnector(connector);
      var context = new ServletContextHandler("/");
      JettyWebSocketServletContainerInitializer.configure(
          context, (servletContext, container) -> {});
      context.addFilter(
          new FilterHolder(new ForwardedHeaderFilter()), "/*", EnumSet.of(DispatcherType.REQUEST));
      context.addServlet(new ServletHolder(servlet), NodeMuxConnections.PATH);
      server.setHandler(context);
    }

    void start() throws Exception {
      server.start();
    }

    int port() {
      return connector.getLocalPort();
    }

    void stop() throws Exception {
      if (!server.isStopped()) {
        server.stop();
      }
    }
  }

  private static final class ProxyServlet extends HttpServlet {
    private final ClusterMuxWebSocketController controller;
    final AtomicReference<String> scheme = new AtomicReference<>();
    final AtomicReference<String> host = new AtomicReference<>();
    final AtomicInteger port = new AtomicInteger();

    ProxyServlet(ClusterMuxWebSocketController controller) {
      this.controller = controller;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
        throws ServletException, IOException {
      scheme.set(request.getScheme());
      host.set(request.getServerName());
      port.set(request.getServerPort());
      controller.upgrade(request, response);
    }
  }

  /** TLS terminator that drops all client forwarding metadata before emitting one trusted value. */
  private static final class TlsForwardingProxy implements AutoCloseable {
    private final SSLServerSocket listener;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final AtomicReference<String> forwardedAuthority = new AtomicReference<>();
    private final AtomicReference<String> lastForwarded = new AtomicReference<>();
    private volatile int backendPort;
    private volatile boolean closed;
    private Thread acceptor;

    TlsForwardingProxy(Path keyStore) throws Exception {
      KeyStore store = KeyStore.getInstance("PKCS12");
      try (var input = Files.newInputStream(keyStore)) {
        store.load(input, STORE_PASSWORD.toCharArray());
      }
      KeyManagerFactory managers =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      managers.init(store, STORE_PASSWORD.toCharArray());
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(managers.getKeyManagers(), null, null);
      listener =
          (SSLServerSocket)
              context
                  .getServerSocketFactory()
                  .createServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
      listener.setSoTimeout(500);
      forwardedAuthority.set(authority());
    }

    void start() {
      acceptor = Thread.ofVirtual().name("test-tls-forwarding-proxy").start(this::accept);
    }

    private void accept() {
      while (!closed) {
        try {
          SSLSocket client = (SSLSocket) listener.accept();
          sockets.add(client);
          Thread.ofVirtual().start(() -> forward(client));
        } catch (SocketTimeoutException ignored) {
          // Recheck close state.
        } catch (SocketException stopped) {
          if (!closed) {
            failure.compareAndSet(null, stopped);
          }
          return;
        } catch (IOException error) {
          if (!closed) {
            failure.compareAndSet(null, error);
          }
          return;
        }
      }
    }

    private void forward(SSLSocket client) {
      Socket backend = null;
      try {
        client.startHandshake();
        var input = new BufferedInputStream(client.getInputStream());
        String request = readHeaders(input);
        String rewritten = sanitize(request);
        backend = new Socket("127.0.0.1", backendPort);
        sockets.add(backend);
        backend.getOutputStream().write(rewritten.getBytes(StandardCharsets.ISO_8859_1));
        backend.getOutputStream().flush();
        Socket destination = backend;
        var upstream = destination.getOutputStream();
        Thread.ofVirtual().start(() -> relay(input, upstream, destination));
        relay(backend.getInputStream(), client.getOutputStream(), client);
      } catch (IOException error) {
        if (!closed) {
          failure.compareAndSet(null, error);
        }
      } finally {
        closeSocket(client);
        if (backend != null) {
          closeSocket(backend);
        }
      }
    }

    private String sanitize(String request) throws IOException {
      String[] lines = request.split("\\r\\n", -1);
      if (lines.length < 2 || backendPort == 0) {
        throw new IOException("Incomplete proxy request or backend is not ready");
      }
      String forwarded = "proto=https;host=\"" + forwardedAuthority.get() + "\"";
      lastForwarded.set(forwarded);
      StringBuilder result = new StringBuilder(lines[0]).append("\r\n");
      for (int i = 1; i < lines.length && !lines[i].isEmpty(); i++) {
        String header = lines[i];
        int colon = header.indexOf(':');
        String name = colon < 0 ? "" : header.substring(0, colon).trim().toLowerCase();
        if (!name.equals("forwarded") && !name.startsWith("x-forwarded-")) {
          result.append(header).append("\r\n");
        }
      }
      return result.append("Forwarded: ").append(forwarded).append("\r\n\r\n").toString();
    }

    private static String readHeaders(InputStream input) throws IOException {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      int matched = 0;
      while (bytes.size() < 32 * 1024) {
        int value = input.read();
        if (value < 0) {
          throw new IOException("Client closed before HTTP headers completed");
        }
        bytes.write(value);
        matched =
            switch (matched) {
              case 0 -> value == '\r' ? 1 : 0;
              case 1 -> value == '\n' ? 2 : value == '\r' ? 1 : 0;
              case 2 -> value == '\r' ? 3 : 0;
              case 3 -> value == '\n' ? 4 : 0;
              default -> matched;
            };
        if (matched == 4) {
          return bytes.toString(StandardCharsets.ISO_8859_1);
        }
      }
      throw new IOException("Client HTTP headers exceed test proxy limit");
    }

    private static void relay(InputStream input, OutputStream output, Socket peer) {
      try {
        input.transferTo(output);
        output.flush();
      } catch (IOException ignored) {
        // Closing either side ends the tunnel; the counterpart observes EOF or a socket close.
      } finally {
        closeSocket(peer);
      }
    }

    private static void closeSocket(Socket socket) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // Socket teardown is best effort after a tunnel direction has ended.
      }
    }

    int port() {
      return listener.getLocalPort();
    }

    String authority() {
      return "127.0.0.1:" + port();
    }

    String forwardedHeader() {
      return "proto=https;host=\"" + forwardedAuthority.get() + "\"";
    }

    URI origin() {
      return URI.create("https://" + authority());
    }

    URI wss(String path) {
      return URI.create("wss://" + authority() + path);
    }

    @Override
    public void close() throws Exception {
      closed = true;
      listener.close();
      for (Socket socket : sockets) {
        closeSocket(socket);
      }
      if (acceptor != null) {
        acceptor.join(1000);
      }
      Throwable error = failure.get();
      if (error != null) {
        throw new IOException("Test TLS proxy failed", error);
      }
    }
  }

  private final class TestNode {
    final TestRegistry registry = new TestRegistry();
    final TestOwnerRoutes ownerRoutes = new TestOwnerRoutes();
    final NodeMuxConnections connections;
    final TestServlet servlet;
    final Server server = new Server();
    final ServerConnector connector;
    volatile CyclicBarrier initialUpgradeBarrier;

    TestNode(
        UUID id,
        HmacClusterInternalAuthentication authentication,
        HttpClient http,
        Path serverStore) {
      connections =
          new NodeMuxConnections(id, RELEASE_VERSION, registry, authentication, http, IDLE);
      servlet = new TestServlet(new ClusterMuxWebSocketController(connections), this);
      var ssl = new SslContextFactory.Server();
      ssl.setKeyStorePath(serverStore.toString());
      ssl.setKeyStorePassword(STORE_PASSWORD);
      var https = new HttpConfiguration();
      https.addCustomizer(new SecureRequestCustomizer());
      connector =
          new ServerConnector(
              server, new SslConnectionFactory(ssl, "http/1.1"), new HttpConnectionFactory(https));
      connector.setHost("127.0.0.1");
      connector.setPort(0);
      server.addConnector(connector);
      var context = new ServletContextHandler("/");
      JettyWebSocketServletContainerInitializer.configure(
          context, (servletContext, container) -> {});
      context.addServlet(new ServletHolder(servlet), NodeMuxConnections.PATH);
      server.setHandler(context);
    }

    void start() throws Exception {
      server.start();
    }

    URI origin() {
      return URI.create("https://127.0.0.1:" + port());
    }

    int port() {
      return connector.getLocalPort();
    }

    void stop() throws Exception {
      if (!server.isStopped()) {
        server.stop();
      }
    }
  }

  private static final class TestServlet extends HttpServlet {
    private final ClusterMuxWebSocketController controller;
    private final TestNode node;
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger upgrades = new AtomicInteger();
    final AtomicInteger conflicts = new AtomicInteger();
    final AtomicInteger secureRequests = new AtomicInteger();
    final AtomicReference<String> scheme = new AtomicReference<>();
    final AtomicReference<String> host = new AtomicReference<>();
    final AtomicInteger port = new AtomicInteger();
    final CountDownLatch firstResponse = new CountDownLatch(1);
    volatile Runnable beforeFirstUpgrade = () -> {};

    TestServlet(ClusterMuxWebSocketController controller, TestNode node) {
      this.controller = controller;
      this.node = node;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
        throws ServletException, IOException {
      int number = requests.incrementAndGet();
      scheme.set(request.getScheme());
      host.set(request.getServerName());
      port.set(request.getServerPort());
      if (request.isSecure()
          && request.getAttribute("jakarta.servlet.request.ssl_session_id") != null) {
        secureRequests.incrementAndGet();
      }
      CyclicBarrier barrier = node.initialUpgradeBarrier;
      if (barrier != null && number == 1) {
        try {
          barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception failure) {
          throw new IOException("Simultaneous upgrade barrier failed", failure);
        }
      }
      if (number == 1) {
        beforeFirstUpgrade.run();
      }
      controller.upgrade(request, response);
      if (response.getStatus() == 101) {
        upgrades.incrementAndGet();
      } else if (response.getStatus() == HttpServletResponse.SC_CONFLICT) {
        conflicts.incrementAndGet();
      }
      if (number == 1) {
        firstResponse.countDown();
      }
    }
  }

  private static EnvironmentIdeOpenViewDTO createRequest(
      UUID browserSessionId,
      UUID eventNodeId,
      UUID connectionId,
      String claimId,
      String directory) {
    return new EnvironmentIdeOpenViewDTO.Create(
        browserSessionId.toString(),
        eventNodeId.toString(),
        connectionId.toString(),
        claimId,
        "1",
        directory);
  }

  private static long countAction(List<IdeCommand> commands, IdeAction action) {
    return commands.stream().filter(command -> command.getAction() == action).count();
  }

  private static void assertAbsoluteIdeEntry(
      EnvironmentIdeViewDTO dto, String ideOrigin, EnvironmentId environmentId, String viewId) {
    assertNotNull(dto.getEntryUrl());
    assertTrue(
        dto.getEntryUrl()
            .startsWith(
                ideOrigin + "/ide/" + environmentId + "/" + viewId + "/__ide/bootstrap?token="),
        () -> "unexpected owner-issued IDE entry URL: " + dto.getEntryUrl());
  }

  private static IdeBrowserUseAccess allowedIdeBrowserUse() {
    return new IdeBrowserUseAccess(mock(IdeBrowserUseClient.class)) {
      @Override
      public IdeOpenAdmission.Result admit(IdeOpenAdmission.Request request) {
        return new IdeOpenAdmission.Result(
            IdeOpenAdmission.Decision.FIRST, request.candidateDaemonInstanceId(), "A".repeat(43));
      }

      @Override
      public boolean findExactIntent(
          UUID eventNodeId,
          UUID connectionId,
          UUID browserSessionId,
          EnvironmentId environmentId,
          UUID viewId,
          UUID claimId,
          Long userId) {
        return true;
      }

      @Override
      public Optional<Proofs> activeBoundProofs(
          UUID eventNodeId, UUID connectionId, UUID browserSessionId, Long userId) {
        return Optional.empty();
      }
    };
  }

  private static final class CapturingIdeViewService extends IdeViewService {
    private final List<OpenObservation> openRequests = new CopyOnWriteArrayList<>();

    CapturingIdeViewService(RecordingIdeTransport transport, IdeBrowserUseAccess browserUse) {
      super(
          transport,
          new IdeBootstrapTicketService(),
          browserUse,
          new IdeViewSnapshotStore(transport),
          Duration.ofSeconds(2),
          allowedChatSpaceAccess(),
          TransactionOperations.withoutTransaction(),
          allowedGrants());
    }

    private static IdeDataGrantService allowedGrants() {
      var grants = mock(IdeDataGrantService.class);
      when(grants.issue(any(), any(), any(), any(), anyLong(), any()))
          .thenReturn(new IdeDataGrantService.Target("A".repeat(43), null));
      return grants;
    }

    @Override
    public EnvironmentIdeViewDTO openView(
        EnvironmentId environmentId,
        String viewId,
        EnvironmentIdeOpenViewDTO request,
        StudioPrincipal principal,
        StudioSessionDigest studioSessionDigest,
        String studioOrigin,
        String ideOrigin) {
      openRequests.add(
          new OpenObservation(principal, studioSessionDigest, studioOrigin, ideOrigin));
      return super.openView(
          environmentId, viewId, request, principal, studioSessionDigest, studioOrigin, ideOrigin);
    }
  }

  private record OpenObservation(
      StudioPrincipal principal,
      StudioSessionDigest studioSessionDigest,
      String studioOrigin,
      String ideOrigin) {}

  private static SpaceAccess allowedChatSpaceAccess() {
    SpaceAccess access = mock(SpaceAccess.class);
    when(access.canUseEnvironment(any(), any())).thenReturn(true);
    return access;
  }

  private static final class RecordingIdeTransport extends IdeCommandTransport {
    private final EnvironmentId environmentId;
    private final DaemonConnectionIdentity identity;
    private final List<IdeCommand> commands = new CopyOnWriteArrayList<>();
    private final Map<String, IdeViewSummary> views = new ConcurrentHashMap<>();
    private long revision;
    private volatile boolean outcomeUnknownOnNextOpen;

    RecordingIdeTransport(EnvironmentId environmentId, UUID daemonId) {
      super(mock(EnvironmentDaemonServer.class));
      this.environmentId = environmentId;
      identity = new DaemonConnectionIdentity(environmentId, daemonId.toString());
    }

    @Override
    public IdeRequest requestIde(EnvironmentId requestedEnvironment, IdeCommand command) {
      assertEquals(environmentId, requestedEnvironment);
      commands.add(command);
      IdeResult reply = replyFor(command);
      if (command.getAction() == IdeAction.OPEN_VIEW && outcomeUnknownOnNextOpen) {
        outcomeUnknownOnNextOpen = false;
        throw new EnvironmentCapabilitySendUncertainException("simulated admitted open");
      }
      return new IdeRequest(identity, UUID.randomUUID(), CompletableFuture.completedFuture(reply));
    }

    private IdeResult replyFor(IdeCommand command) {
      if (command.getAction() == IdeAction.RECOVERY) {
        return IdeResult.newBuilder()
            .setOk(true)
            .setRecovery(IdeRecoveryResponse.getDefaultInstance())
            .build();
      }
      if (command.getAction() == IdeAction.OPEN_VIEW) {
        IdeViewSummary.Builder summary =
            IdeViewSummary.newBuilder()
                .setViewId(command.getViewId())
                .setBrowserSessionId(command.getBrowserSessionId())
                .setEventNodeId(command.getEventNodeId())
                .setConnectionId(command.getConnectionId())
                .setClaimId(command.getClaimId())
                .setBindingEpoch(command.getMode() == IdeOpenMode.RESUME ? 8 : 7)
                .setWorkspacePath("/daemon/workspaces/" + command.getViewId())
                .setState(IdeViewState.OPEN);
        if (command.hasDirectory()) {
          summary.setDirectory(command.getDirectory());
        }
        views.put(command.getViewId(), summary.build());
        revision++;
      }
      return IdeResult.newBuilder()
          .setOk(true)
          .setRevision(revision)
          .addAllViews(views.values())
          .build();
    }

    @Override
    public Optional<DaemonConnectionIdentity> connectionIdentity(
        EnvironmentId requestedEnvironment) {
      return environmentId.equals(requestedEnvironment) ? Optional.of(identity) : Optional.empty();
    }

    @Override
    public void abandonIde(UUID invocationId) {}
  }

  private static final class TestRegistry implements ClusterNodeRegistry {
    private final ConcurrentHashMap<UUID, URI> origins = new ConcurrentHashMap<>();

    void origin(UUID node, URI origin) {
      origins.put(node, origin);
    }

    @Override
    public Optional<URI> liveInternalOrigin(UUID nodeInstanceId) {
      return Optional.ofNullable(origins.get(nodeInstanceId));
    }
  }

  private static final class TestOwnerRoutes extends EnvironmentOwnerRoutes {
    private final ConcurrentHashMap<EnvironmentId, ClusterOwnerRoute> routes =
        new ConcurrentHashMap<>();

    TestOwnerRoutes() {
      super(mock(JdbcClient.class), NODE_A, new ClusterProperties());
    }

    void setRoute(EnvironmentId environmentId, ClusterOwnerRoute route) {
      routes.put(environmentId, route);
    }

    @Override
    public Optional<ClusterOwnerRoute> route(EnvironmentId environmentId) {
      return Optional.ofNullable(routes.get(environmentId));
    }

    @Override
    public Optional<ClusterOwnerRoute> runtimeRoute(EnvironmentId environmentId) {
      return route(environmentId);
    }
  }
}
