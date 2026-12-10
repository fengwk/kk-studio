package fun.fengwk.kkstudio.web.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.ee11.websocket.server.config.JettyWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.HmacClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

class NodeMuxConnectionsJettyTest {
  private static final String SECRET = "cluster-mux-test-secret-0123456789";
  private static final String BUILD = "test-build";
  private static final String STORE_PASSWORD = "test-store";
  private static final UUID NODE_A = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID NODE_B = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final Duration IDLE = Duration.ofMillis(300);
  private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(4);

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
  void tlsEndpointRejectsWrongBuildHmacAndStaleAuthentication() throws Exception {
    String source = NODE_B.toString();
    String validPath = NodeMuxConnections.PATH + "?source=" + source + "&build=" + encoded(BUILD);
    ServerConnector plain = new ServerConnector(a.server);
    plain.setHost("127.0.0.1");
    a.server.addConnector(plain);
    plain.start();
    assertRejected(
        URI.create("ws://127.0.0.1:" + plain.getLocalPort() + validPath),
        authB.sign("GET", validPath, NODE_A),
        400);
    String wrongBuildPath =
        NodeMuxConnections.PATH + "?source=" + source + "&build=" + encoded("other-build");
    assertRejected(wss(wrongBuildPath), authB.sign("GET", wrongBuildPath, NODE_A), 403);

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
    var builder = httpA.newWebSocketBuilder();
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

  private final class TestNode {
    final TestRegistry registry = new TestRegistry();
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
      connections = new NodeMuxConnections(id, BUILD, registry, authentication, http, IDLE);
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

  private static final class TestRegistry implements ClusterNodeRegistry {
    private final ConcurrentHashMap<UUID, URI> origins = new ConcurrentHashMap<>();

    void origin(UUID node, URI origin) {
      origins.put(node, origin);
    }

    @Override
    public Optional<ClusterOwnerRoute> route(EnvironmentId environmentId) {
      return Optional.empty();
    }

    @Override
    public Optional<ClusterOwnerRoute> runtimeRoute(EnvironmentId environmentId) {
      return Optional.empty();
    }

    @Override
    public Optional<URI> liveInternalOrigin(UUID nodeInstanceId) {
      return Optional.ofNullable(origins.get(nodeInstanceId));
    }
  }
}
