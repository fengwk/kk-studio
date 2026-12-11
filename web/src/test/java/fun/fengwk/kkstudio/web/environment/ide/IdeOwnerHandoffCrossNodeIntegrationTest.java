package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewSummary;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentSessionListener;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Role;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Real Daemon carrier reconnect from owner A to owner B, with A's browser proof still live. */
@EnabledIfSystemProperty(named = "kk-studio.it.ide.code-server-release", matches = ".*")
class IdeOwnerHandoffCrossNodeIntegrationTest extends WebPostgresTestSupport {

  private static final String CLUSTER_SECRET = "r4-ide-owner-handoff-integration-secret";
  private static final String TLS_PASSWORD = "r4-ide-handoff-test-password";
  private static final Duration WAIT = Duration.ofSeconds(25);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Path TLS_DIR;
  private static final Path KEY_STORE;
  private static final Path TRUST_STORE;
  private static final URI OWNER_INTERNAL_ORIGIN;
  private static final HttpsServer OWNER_TLS;
  private static final AtomicReference<URI> OWNER_HTTP = new AtomicReference<>();

  static {
    try {
      TLS_DIR = Files.createTempDirectory("r4-ide-owner-handoff-tls-");
      if (Files.getFileStore(TLS_DIR).supportsFileAttributeView("posix")) {
        Files.setPosixFilePermissions(TLS_DIR, PosixFilePermissions.fromString("rwx------"));
      }
      KEY_STORE = TLS_DIR.resolve("keys.p12");
      TRUST_STORE = TLS_DIR.resolve("trust.p12");
      generateTlsStores();
      OWNER_TLS = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      OWNER_TLS.setHttpsConfigurator(new HttpsConfigurator(serverSslContext()));
      OWNER_TLS.createContext("/", new Forwarder(OWNER_HTTP));
      OWNER_TLS.start();
      OWNER_INTERNAL_ORIGIN = URI.create("https://localhost:" + OWNER_TLS.getAddress().getPort());
    } catch (Exception error) {
      throw new ExceptionInInitializerError(error);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.cluster.secret", () -> CLUSTER_SECRET);
    registry.add("kk-studio.ide.origin", () -> "http://127.0.0.1:80");
    registry.add("kk-studio.cluster.internal-url", OWNER_INTERNAL_ORIGIN::toString);
    registry.add("kk-studio.cluster.ssl-bundle", () -> "r4-ide-handoff");
    registerTrust(registry);
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceShares shares;
  @Autowired private ChatSpaceAccess access;
  @Autowired private ClusterNodeRegistry nodes;
  @Autowired private JdbcClusterNodeRegistry localNodes;
  @Autowired private EnvironmentDaemonServer daemonServer;
  @Autowired private IdeViewSnapshotStore snapshots;
  @Autowired private IdeBrowserUseAccess browserUse;
  @MockitoSpyBean private IdeCommandTransport ownerTransport;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID ownerNodeId;

  private ProductionDaemonFixture daemon;
  private Path records;
  private CarrierSwitch carrier;
  private ConfigurableApplicationContext nodeB;
  private HttpsServer nodeBTls;
  private final BlockingQueue<DaemonIdeLease> ownerLeases = new LinkedBlockingQueue<>();
  private final BlockingQueue<Observation> nodeBCommands = new LinkedBlockingQueue<>();
  private final BlockingQueue<DaemonIdeLease> nodeBLeases = new LinkedBlockingQueue<>();
  private final BlockingQueue<HeartbeatObservation> nodeBHeartbeats = new LinkedBlockingQueue<>();
  private final List<HeartbeatObservation> nodeBHeartbeatHistory = new CopyOnWriteArrayList<>();
  private final AtomicLong observationOrder = new AtomicLong();

  /**
   * The positive scope must keep leasing while READY-triggered B review revokes only the denied
   * frozen scope before B's first incoming heartbeat callback.
   */
  @Test
  void newOwnerReviewsFrozenScopesBeforeItsFirstHeartbeat() throws Exception {
    OWNER_HTTP.set(URI.create(baseUrl()));
    localNodes.registerLocalNode(OWNER_INTERNAL_ORIGIN, Duration.ofMinutes(30));
    UUID adminId = WebAccountTestFixture.adminUserId(jdbc);
    String username = "r4-ide-handoff-user-" + UUID.randomUUID().toString().substring(0, 8);
    String password = "r4-ide-handoff-user-password";
    var actor = accounts.create(username, password, StudioRole.USER);
    UUID actorId = actor.id();
    String actorCookie =
        StudioBrowserSession.COOKIE + "=" + accounts.login(username, password).token();
    assertNotEquals(adminId, actorId, "the view user must not own the Environment");
    startNodeB();
    String environmentId = createEnvironmentAndDaemonCard();
    EnvironmentId environment = EnvironmentId.parse(environmentId);

    Space deniedSpace = foreignSharedSpace(adminId, actorId, environmentId, "denied");
    Space allowedSpace = foreignSharedSpace(adminId, actorId, environmentId, "allowed");
    UUID deniedSession = UUID.randomUUID();
    UUID allowedSession = UUID.randomUUID();
    UUID deniedView = UUID.randomUUID();
    UUID allowedView = UUID.randomUUID();
    UUID deniedClaim = UUID.randomUUID();
    UUID allowedClaim = UUID.randomUUID();
    DaemonIdeLease.Binding deniedTuple;
    DaemonIdeLease.Binding allowedTuple;

    doAnswer(
            invocation -> {
              DaemonIdeLease lease = invocation.getArgument(2);
              Object result = invocation.callRealMethod();
              ownerLeases.offer(lease);
              return result;
            })
        .when(ownerTransport)
        .sendIdeLease(any(), any(), any());

    // Browser-use sessions are connection-scoped, so each view keeps a separate live event WS.
    try (MuxWebSocketTestClient deniedEvents = connectOwnerEvents(actorCookie);
        MuxWebSocketTestClient allowedEvents = connectOwnerEvents(actorCookie)) {
      JsonNode deniedConnected = JSON.readTree(deniedEvents.nextText());
      JsonNode allowedConnected = JSON.readTree(allowedEvents.nextText());
      UUID eventNodeId = UUID.fromString(deniedConnected.path("eventNodeId").asText());
      UUID deniedConnectionId = UUID.fromString(deniedConnected.path("connectionId").asText());
      UUID allowedConnectionId = UUID.fromString(allowedConnected.path("connectionId").asText());
      assertEquals(eventNodeId, UUID.fromString(allowedConnected.path("eventNodeId").asText()));
      assertNotEquals(deniedConnectionId, allowedConnectionId);
      EventIdentity deniedIdentity = new EventIdentity(eventNodeId, deniedConnectionId);
      EventIdentity allowedIdentity = new EventIdentity(eventNodeId, allowedConnectionId);
      long deniedEpoch =
          openScopedView(
              deniedEvents,
              actorCookie,
              environmentId,
              deniedSession,
              deniedView,
              deniedClaim,
              deniedIdentity,
              deniedSpace.id());
      long allowedEpoch =
          openScopedView(
              allowedEvents,
              actorCookie,
              environmentId,
              allowedSession,
              allowedView,
              allowedClaim,
              allowedIdentity,
              allowedSpace.id());
      deniedTuple = new DaemonIdeLease.Binding(deniedView, deniedSession, deniedEpoch);
      allowedTuple = new DaemonIdeLease.Binding(allowedView, allowedSession, allowedEpoch);
      registerBoundUse(
          deniedEvents, environmentId, deniedSession, deniedView, deniedClaim, deniedEpoch);
      registerBoundUse(
          allowedEvents, environmentId, allowedSession, allowedView, allowedClaim, allowedEpoch);
      assertTrue(access.canUseEnv(actorId, environment.value(), deniedSpace.id()));
      assertTrue(access.canUseEnv(actorId, environment.value(), allowedSpace.id()));
      DaemonIdeLease ownerLease = awaitLeaseContainingBoth(deniedTuple, allowedTuple);
      assertNotNull(ownerLease, "A must establish both real IDE lease tuples before switching");
      assertEquals(deniedSpace.id(), currentView(environment, deniedView).chatSpaceId());
      assertEquals(allowedSpace.id(), currentView(environment, allowedView).chatSpaceId());
      assertTrue(
          nodes.route(environment).orElseThrow().local(),
          "the initial Daemon carrier must be owned by A");
      assertEquals(ownerNodeId, nodes.route(environment).orElseThrow().nodeInstanceId());

      String daemonInstanceId =
          daemonServer.connectionIdentity(environment).orElseThrow().daemonInstanceId();
      carrier.routeTo(new InetSocketAddress("127.0.0.1", nodeBPort));
      carrier.dropActiveCarrier();
      await(
          () ->
              nodes
                  .route(environment)
                  .map(route -> route.nodeInstanceId().equals(nodeBNodeId))
                  .orElse(false));
      assertNotEquals(
          ownerNodeId, nodeBNodeId, "B must have an independently registered node identity");
      assertTrue(daemon.alive(), "the existing Daemon process must survive its carrier reconnect");
      DaemonConnectionIdentity bIdentity =
          nodeB
              .getBean(EnvironmentDaemonServer.class)
              .connectionIdentity(environment)
              .orElseThrow();
      assertEquals(
          daemonInstanceId,
          bIdentity.daemonInstanceId(),
          "the same Daemon process must own B's READY connection");

      Observation readyPull = awaitObservation(IdeAction.LIST_VIEWS, null);
      assertEquals(bIdentity, readyPull.identity());
      assertEquals(
          null, readyPull.failure(), "B's READY snapshot request must complete successfully");
      assertNotNull(readyPull.result());
      assertEquals(
          2,
          readyPull.result().getViewsCount(),
          "the first B pull must be the real snapshot of both open views");
      IdeViewSummary initialDenied = findView(readyPull.result(), deniedView);
      IdeViewSummary initialAllowed = findView(readyPull.result(), allowedView);
      assertNotNull(initialDenied);
      assertNotNull(initialAllowed);
      assertEquals(deniedSpace.id().toString(), initialDenied.getChatSpaceId());
      assertEquals(allowedSpace.id().toString(), initialAllowed.getChatSpaceId());
      assertEquals(IdeViewState.OPEN, initialDenied.getState());
      assertEquals(IdeViewState.OPEN, initialAllowed.getState());
      assertTrue(
          browserUse
              .activeBoundProofs(eventNodeId, deniedConnectionId, deniedSession, actorId)
              .isPresent());
      assertTrue(
          browserUse
              .activeBoundProofs(eventNodeId, allowedConnectionId, allowedSession, actorId)
              .isPresent(),
          "both original A event connections must remain live and prove their bindings after handoff");

      chatSpaces.removeMember(deniedSpace.ownerId(), deniedSpace.id(), actorId);
      assertFalse(access.canUseEnv(actorId, environment.value(), deniedSpace.id()));
      Observation revoke = awaitObservation(IdeAction.REVOKE_VIEW_ACCESS, deniedView);
      assertEquals(null, revoke.failure(), "the exact B revocation must receive its real result");
      assertNotNull(revoke.result());
      // A view without an attached workbench may retain CLOSING when cleanup cannot prove safety.
      assertTrue(revoke.result().hasRevision(), revoke.result().getMessage());
      assertFalse(
          nodeBHeartbeatHistory.stream()
              .anyMatch(
                  heartbeat ->
                      heartbeat.environmentId().equals(environment)
                          && heartbeat.order() < revoke.order()),
          "B must complete the precise revocation before its first incoming heartbeat callback");
      assertEquals(deniedView.toString(), revoke.command().getViewId());
      assertEquals(deniedSession.toString(), revoke.command().getBrowserSessionId());
      assertEquals(deniedEpoch, revoke.command().getBindingEpoch());
      IdeViewSummary revoked = findView(revoke.result(), deniedView);
      assertTrue(
          revoked == null || revoked.getState() == IdeViewState.CLOSING,
          "the revoke reply snapshot must show the exact target CLOSING or safely absent");
      IdeViewSummary stillAllowed = findView(revoke.result(), allowedView);
      assertNotNull(
          stillAllowed, "the positive view must remain in B's real revoke-result snapshot");
      assertEquals(IdeViewState.OPEN, stillAllowed.getState());
      assertEquals(allowedSpace.id().toString(), stillAllowed.getChatSpaceId());
      assertFalse(stillAllowed.getBindingReleased());

      HeartbeatObservation firstHeartbeat = awaitHeartbeat(environment, bIdentity);
      assertTrue(firstHeartbeat.order() > revoke.order());
      assertNotNull(
          firstHeartbeat.leaseRound(), "the incoming heartbeat must carry an IDE lease round");
      DaemonIdeLease bLease = awaitLeaseContaining(allowedTuple);
      assertNotNull(
          bLease,
          "B's real post-handoff heartbeat must continue leasing the authorized frozen scope");
      assertTrue(bLease.bindings().contains(allowedTuple));
      assertFalse(bLease.bindings().contains(deniedTuple));
      assertTrue(daemon.alive());
    }
  }

  private UUID nodeBNodeId;
  private URI nodeBInternalOrigin;
  private int nodeBPort;

  private void startNodeB() throws Exception {
    AtomicReference<URI> target = new AtomicReference<>();
    nodeBTls = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    nodeBTls.setHttpsConfigurator(new HttpsConfigurator(serverSslContext()));
    nodeBTls.createContext("/", new Forwarder(target));
    nodeBTls.start();
    nodeBInternalOrigin = URI.create("https://localhost:" + nodeBTls.getAddress().getPort());
    SpringApplication application = new SpringApplication(WebTestApplication.class);
    application.addInitializers(
        context ->
            context
                .getBeanFactory()
                .addBeanPostProcessor(
                    new NodeBTransportCapture(
                        nodeBCommands,
                        nodeBLeases,
                        nodeBHeartbeats,
                        nodeBHeartbeatHistory,
                        observationOrder)));
    nodeB =
        application.run(
            "--spring.datasource.driver-class-name=" + Driver.class.getName(),
            "--spring.datasource.url=" + sharedJdbcUrl(),
            "--spring.datasource.username=" + sharedJdbcUsername(),
            "--spring.datasource.password=" + sharedJdbcPassword(),
            "--spring.flyway.enabled=false",
            "--kk-studio.harness.runtime.workers-enabled=false",
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--kk-studio.cluster.secret=" + CLUSTER_SECRET,
            "--kk-studio.ide.origin=http://127.0.0.1:80",
            "--kk-studio.cluster.internal-url=" + nodeBInternalOrigin,
            "--kk-studio.cluster.ssl-bundle=r4-ide-handoff",
            "--spring.ssl.bundle.jks.r4-ide-handoff.truststore.location=file:" + TRUST_STORE,
            "--spring.ssl.bundle.jks.r4-ide-handoff.truststore.password=" + TLS_PASSWORD,
            "--spring.ssl.bundle.jks.r4-ide-handoff.truststore.type=PKCS12",
            "--kk-studio.cluster.node-lease=30m",
            "--kk-studio.cluster.heartbeat-interval=10m",
            "--spring.main.banner-mode=off");
    ServletWebServerApplicationContext context = (ServletWebServerApplicationContext) nodeB;
    nodeBPort = context.getWebServer().getPort();
    target.set(URI.create("http://127.0.0.1:" + nodeBPort));
    nodeBNodeId = nodeB.getBean("nodeInstanceId", UUID.class);
    nodeB
        .getBean(JdbcClusterNodeRegistry.class)
        .registerLocalNode(nodeBInternalOrigin, Duration.ofMinutes(30));
    assertEquals(
        nodeBInternalOrigin,
        nodeB.getBean(ClusterNodeRegistry.class).liveInternalOrigin(nodeBNodeId).orElseThrow());
  }

  private String createEnvironmentAndDaemonCard() throws Exception {
    JsonNode created =
        postJson(
            "/api/platform/environments",
            "{\"name\":\"r4-ide-owner-handoff-" + UUID.randomUUID() + "\",\"daemonConfig\":{}}",
            201);
    String environmentId = created.path("id").asText();
    Path release = Path.of(System.getProperty("kk-studio.it.ide.code-server-release"));
    assertTrue(Files.isDirectory(release));
    DaemonBinary.BoundCard issued =
        DaemonBinary.bind(
            HttpClient.newHttpClient(),
            URI.create(baseUrl()),
            adminCookieHeader(),
            environmentId,
            created.path("version").asText());
    carrier = new CarrierSwitch(new InetSocketAddress("127.0.0.1", port));
    DaemonBinary.BoundCard card =
        new DaemonBinary.BoundCard(
            carrierOrigin(),
            issued.environmentId(),
            issued.environmentName(),
            issued.studioPublicKey(),
            issued.token());
    records = Files.createTempDirectory("r4-ide-owner-handoff-records-");
    if (Files.getFileStore(records).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(records, PosixFilePermissions.fromString("rwx------"));
    }
    daemon = ProductionDaemonFixture.start(repoRoot(), release, card, records);
    long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
    while (System.nanoTime() < deadline) {
      JsonNode state = getJson("/api/platform/environments/" + environmentId);
      if ("READY".equals(state.path("status").asText())) {
        return environmentId;
      }
      assertTrue(daemon.alive(), "real Daemon exited before READY; see " + daemon.stderrLog());
      Thread.sleep(200);
    }
    throw new AssertionError("real Daemon did not reach READY through owner A");
  }

  private Space foreignSharedSpace(
      UUID adminId, UUID actorId, String environmentId, String suffix) {
    var owner =
        accounts.create(
            "r4-ide-owner-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8),
            "r4-ide-handoff-test-password",
            StudioRole.USER);
    var space = chatSpaces.create(owner.id(), "r4-ide-owner-" + suffix + " " + UUID.randomUUID());
    // Sharing requires the Environment owner to be a member; the browser actor is a separate
    // member.
    chatSpaces.putMember(owner.id(), space.id(), adminId, Role.MEMBER);
    chatSpaces.putMember(owner.id(), space.id(), actorId, Role.MEMBER);
    shares.share(adminId, space.id(), AssetKind.ENVIRONMENT, UUID.fromString(environmentId));
    assertTrue(access.canUseEnv(actorId, UUID.fromString(environmentId), space.id()));
    return new Space(owner.id(), space.id());
  }

  private long openScopedView(
      MuxWebSocketTestClient events,
      String cookie,
      String environmentId,
      UUID session,
      UUID view,
      UUID claim,
      EventIdentity identity,
      UUID scope)
      throws Exception {
    JsonNode intent = registerIntent(events, session, environmentId, view, claim);
    String body =
        "{\"browserSessionId\":\""
            + session
            + "\",\"eventNodeId\":\""
            + identity.eventNodeId()
            + "\",\"connectionId\":\""
            + identity.connectionId()
            + "\",\"claimId\":\""
            + claim
            + "\",\"intentRevision\":\""
            + intent.path("intentRevision").asText()
            + "\",\"action\":\"create\",\"directory\":\""
            + daemon.workspaceDirectory()
            + "\",\"chatSpaceId\":\""
            + scope
            + "\"}";
    HttpResponse<String> response =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(
                        URI.create(
                            baseUrl()
                                + "/api/ide/environments/"
                                + environmentId
                                + "/views/"
                                + view))
                    .header("Cookie", cookie)
                    .header("Origin", baseUrl())
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return Long.parseLong(JSON.readTree(response.body()).path("bindingEpoch").asText());
  }

  private JsonNode registerIntent(
      MuxWebSocketTestClient events, UUID session, String environmentId, UUID view, UUID claim)
      throws Exception {
    events.sendText(
        "{\"type\":\"ide-use\",\"browserSessionId\":\""
            + session
            + "\",\"revision\":\"1\",\"views\":[{\"environmentId\":\""
            + environmentId
            + "\",\"viewId\":\""
            + view
            + "\",\"claimId\":\""
            + claim
            + "\",\"action\":\"create\",\"directory\":\""
            + daemon.workspaceDirectory()
            + "\"}]}");
    JsonNode event = JSON.readTree(events.nextText());
    while (!"ide-use-accepted".equals(event.path("type").asText())) {
      event = JSON.readTree(events.nextText());
    }
    return event.path("intents").get(0);
  }

  private void registerBoundUse(
      MuxWebSocketTestClient events,
      String environmentId,
      UUID session,
      UUID view,
      UUID claim,
      long epoch)
      throws Exception {
    events.sendText(
        "{\"type\":\"ide-use\",\"browserSessionId\":\""
            + session
            + "\",\"revision\":\"2\",\"views\":[{\"environmentId\":\""
            + environmentId
            + "\",\"viewId\":\""
            + view
            + "\",\"claimId\":\""
            + claim
            + "\",\"bindingEpoch\":\""
            + epoch
            + "\"}]}");
    JsonNode event = JSON.readTree(events.nextText());
    while (!"ide-use-accepted".equals(event.path("type").asText())) {
      event = JSON.readTree(events.nextText());
    }
    assertEquals(0, event.path("intents").size());
  }

  private MuxWebSocketTestClient connectOwnerEvents(String cookie) throws Exception {
    return MuxWebSocketTestClient.connect(
        HttpClient.newHttpClient(),
        URI.create("ws://127.0.0.1:" + port + "/ws/client"),
        cookie,
        baseUrl());
  }

  private DaemonIdeLease awaitLeaseContainingBoth(
      DaemonIdeLease.Binding first, DaemonIdeLease.Binding second) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (System.nanoTime() < deadline) {
      DaemonIdeLease lease = ownerLeases.poll(250, TimeUnit.MILLISECONDS);
      if (lease != null && lease.bindings().contains(first) && lease.bindings().contains(second)) {
        return lease;
      }
    }
    return null;
  }

  private DaemonIdeLease awaitLeaseContaining(DaemonIdeLease.Binding binding)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
    while (System.nanoTime() < deadline) {
      DaemonIdeLease lease = nodeBLeases.poll(250, TimeUnit.MILLISECONDS);
      if (lease != null && lease.bindings().contains(binding)) {
        return lease;
      }
    }
    return null;
  }

  private Observation awaitObservation(IdeAction action, UUID viewId) throws Exception {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (System.nanoTime() < deadline) {
      Observation observation = nodeBCommands.poll(250, TimeUnit.MILLISECONDS);
      if (observation == null || observation.command().getAction() != action) {
        continue;
      }
      if (viewId == null || viewId.toString().equals(observation.command().getViewId())) {
        return observation;
      }
    }
    throw new AssertionError("B did not observe completed " + action + " for " + viewId);
  }

  private IdeViewSnapshotStore.View currentView(EnvironmentId environment, UUID view) {
    DaemonConnectionIdentity identity = daemonServer.connectionIdentity(environment).orElseThrow();
    return snapshots.snapshot(identity).flatMap(snapshot -> snapshot.find(view)).orElseThrow();
  }

  private IdeViewSummary findView(IdeResult result, UUID viewId) {
    return result.getViewsList().stream()
        .filter(view -> viewId.toString().equals(view.getViewId()))
        .findFirst()
        .orElse(null);
  }

  private HeartbeatObservation awaitHeartbeat(
      EnvironmentId environment, DaemonConnectionIdentity identity) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
    while (System.nanoTime() < deadline) {
      HeartbeatObservation heartbeat = nodeBHeartbeats.poll(250, TimeUnit.MILLISECONDS);
      if (heartbeat != null
          && heartbeat.environmentId().equals(environment)
          && heartbeat.identity().equals(identity)) {
        return heartbeat;
      }
    }
    throw new AssertionError("B did not deliver an incoming heartbeat callback after revocation");
  }

  private void await(CheckedBoolean condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.get()) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("condition did not become true before timeout");
  }

  private JsonNode postJson(String path, String body, int expected) throws Exception {
    HttpResponse<String> response =
        HttpClient.newHttpClient()
            .send(
                adminRequest(URI.create(baseUrl() + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(expected, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private JsonNode getJson(String path) throws Exception {
    HttpResponse<String> response =
        HttpClient.newHttpClient()
            .send(
                adminRequest(URI.create(baseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
  }

  private String carrierOrigin() {
    return "http://127.0.0.1:" + carrier.port();
  }

  private static Path repoRoot() {
    Path current = Path.of("").toAbsolutePath().normalize();
    while (current != null) {
      if (Files.isDirectory(current.resolve("daemon"))
          && Files.isDirectory(current.resolve("web"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new IllegalStateException("cannot locate repository root");
  }

  @AfterEach
  void closeFixtures() throws IOException {
    if (daemon != null) {
      daemon.close();
      daemon = null;
    }
    if (carrier != null) {
      carrier.close();
      carrier = null;
    }
    if (nodeB != null) {
      nodeB.close();
      jdbc.update("delete from cluster_node where instance_id = ?", nodeBNodeId);
      nodeB = null;
    }
    if (nodeBTls != null) {
      nodeBTls.stop(0);
      nodeBTls = null;
    }
    if (records != null) {
      try (var paths = Files.walk(records)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
      records = null;
    }
  }

  @AfterAll
  static void closeOwnerTls() throws IOException {
    OWNER_TLS.stop(0);
    Files.deleteIfExists(KEY_STORE);
    Files.deleteIfExists(TRUST_STORE);
    Files.deleteIfExists(TLS_DIR);
  }

  private static void registerTrust(DynamicPropertyRegistry registry) {
    registry.add(
        "spring.ssl.bundle.jks.r4-ide-handoff.truststore.location", () -> "file:" + TRUST_STORE);
    registry.add("spring.ssl.bundle.jks.r4-ide-handoff.truststore.password", () -> TLS_PASSWORD);
    registry.add("spring.ssl.bundle.jks.r4-ide-handoff.truststore.type", () -> "PKCS12");
  }

  private static void generateTlsStores() throws Exception {
    keytool(
        "-genkeypair",
        "-alias",
        "handoff",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-dname",
        "CN=localhost,OU=r4-ide-test",
        "-ext",
        "SAN=dns:localhost",
        "-validity",
        "2",
        "-storetype",
        "PKCS12",
        "-keystore",
        KEY_STORE.toString(),
        "-storepass",
        TLS_PASSWORD,
        "-keypass",
        TLS_PASSWORD);
    Path certificate = TLS_DIR.resolve("cert.cer");
    keytool(
        "-exportcert",
        "-alias",
        "handoff",
        "-keystore",
        KEY_STORE.toString(),
        "-storetype",
        "PKCS12",
        "-storepass",
        TLS_PASSWORD,
        "-file",
        certificate.toString());
    keytool(
        "-importcert",
        "-noprompt",
        "-alias",
        "handoff",
        "-file",
        certificate.toString(),
        "-storetype",
        "PKCS12",
        "-keystore",
        TRUST_STORE.toString(),
        "-storepass",
        TLS_PASSWORD);
    Files.deleteIfExists(certificate);
  }

  private static void keytool(String... args) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
    command.addAll(List.of(args));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    assertTrue(process.waitFor(30, TimeUnit.SECONDS), "keytool invocation timed out");
    assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
  }

  private static SSLContext serverSslContext() throws Exception {
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(KEY_STORE)) {
      keyStore.load(input, TLS_PASSWORD.toCharArray());
    }
    KeyManagerFactory managers =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    managers.init(keyStore, TLS_PASSWORD.toCharArray());
    SSLContext ssl = SSLContext.getInstance("TLS");
    ssl.init(managers.getKeyManagers(), null, null);
    return ssl;
  }

  private static SSLContext trustSslContext() throws Exception {
    KeyStore trust = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(TRUST_STORE)) {
      trust.load(input, TLS_PASSWORD.toCharArray());
    }
    TrustManagerFactory managers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    managers.init(trust);
    SSLContext ssl = SSLContext.getInstance("TLS");
    ssl.init(null, managers.getTrustManagers(), null);
    return ssl;
  }

  private static boolean hopByHop(String name) {
    return List.of(
            "connection",
            "content-length",
            "expect",
            "host",
            "keep-alive",
            "proxy-connection",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade")
        .stream()
        .anyMatch(header -> header.equalsIgnoreCase(name));
  }

  private record Space(UUID ownerId, UUID id) {}

  private record EventIdentity(UUID eventNodeId, UUID connectionId) {}

  private record Observation(
      DaemonConnectionIdentity identity,
      IdeCommand command,
      IdeResult result,
      Throwable failure,
      long order) {}

  private record HeartbeatObservation(
      EnvironmentId environmentId,
      DaemonConnectionIdentity identity,
      Long leaseRound,
      long order) {}

  @FunctionalInterface
  private interface CheckedBoolean {
    boolean get() throws Exception;
  }

  private static final class Forwarder implements HttpHandler {
    private final AtomicReference<URI> target;
    private final HttpClient client =
        HttpClient.newBuilder().sslContext(trustSslContextUnchecked()).build();

    private Forwarder(AtomicReference<URI> target) {
      this.target = target;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      URI origin = target.get();
      if (origin == null) {
        exchange.sendResponseHeaders(503, -1);
        exchange.close();
        return;
      }
      try {
        URI uri = origin.resolve(exchange.getRequestURI().toString());
        HttpRequest.Builder request = HttpRequest.newBuilder(uri);
        exchange
            .getRequestHeaders()
            .forEach(
                (name, values) -> {
                  if (!hopByHop(name)) {
                    values.forEach(value -> request.header(name, value));
                  }
                });
        byte[] body = exchange.getRequestBody().readAllBytes();
        String method = exchange.getRequestMethod();
        request.method(
            method,
            method.equals("GET") || method.equals("HEAD")
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        HttpResponse<byte[]> response =
            client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        Headers headers = exchange.getResponseHeaders();
        response
            .headers()
            .map()
            .forEach(
                (name, values) -> {
                  if (!hopByHop(name)) {
                    headers.put(name, values);
                  }
                });
        byte[] bytes = response.body();
        exchange.sendResponseHeaders(response.statusCode(), bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
          exchange.getResponseBody().write(bytes);
        }
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted forwarding internal request", error);
      } finally {
        exchange.close();
      }
    }
  }

  private static SSLContext trustSslContextUnchecked() {
    try {
      return trustSslContext();
    } catch (Exception error) {
      throw new ExceptionInInitializerError(error);
    }
  }

  private static final class NodeBTransportCapture implements BeanPostProcessor {
    private final BlockingQueue<Observation> commands;
    private final BlockingQueue<DaemonIdeLease> leases;
    private final BlockingQueue<HeartbeatObservation> heartbeats;
    private final List<HeartbeatObservation> heartbeatHistory;
    private final AtomicLong order;

    private NodeBTransportCapture(
        BlockingQueue<Observation> commands,
        BlockingQueue<DaemonIdeLease> leases,
        BlockingQueue<HeartbeatObservation> heartbeats,
        List<HeartbeatObservation> heartbeatHistory,
        AtomicLong order) {
      this.commands = commands;
      this.leases = leases;
      this.heartbeats = heartbeats;
      this.heartbeatHistory = heartbeatHistory;
      this.order = order;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
      if (bean instanceof EnvironmentSessionListener listener) {
        return new EnvironmentSessionListener() {
          @Override
          public void onEnvironmentReady(EnvironmentId environmentId) {
            listener.onEnvironmentReady(environmentId);
          }

          @Override
          public void onHeartbeat(
              EnvironmentId environmentId, DaemonConnectionIdentity identity, Long leaseRound) {
            HeartbeatObservation observed =
                new HeartbeatObservation(
                    environmentId, identity, leaseRound, order.incrementAndGet());
            heartbeats.offer(observed);
            heartbeatHistory.add(observed);
            listener.onHeartbeat(environmentId, identity, leaseRound);
          }
        };
      }
      if (!(bean instanceof IdeCommandTransport transport)) {
        return bean;
      }
      IdeCommandTransport spy = spy(transport);
      doAnswer(
              invocation -> {
                IdeRequest request = (IdeRequest) invocation.callRealMethod();
                IdeCommand command = invocation.getArgument(1);
                request
                    .reply()
                    .whenComplete(
                        (result, failure) ->
                            commands.offer(
                                new Observation(
                                    request.identity(),
                                    command,
                                    result,
                                    failure,
                                    order.incrementAndGet())));
                return request;
              })
          .when(spy)
          .requestIde(any(), any());
      doAnswer(
              invocation -> {
                DaemonIdeLease lease = invocation.getArgument(2);
                Object result = invocation.callRealMethod();
                leases.offer(lease);
                return result;
              })
          .when(spy)
          .sendIdeLease(any(), any(), any());
      return spy;
    }
  }

  private static final class CarrierSwitch implements AutoCloseable {
    private final ServerSocket listener;
    private final AtomicReference<InetSocketAddress> destination;
    private final AtomicReference<Socket> active = new AtomicReference<>();
    private final Thread acceptor;
    private volatile boolean closed;

    private CarrierSwitch(InetSocketAddress destination) throws IOException {
      this.destination = new AtomicReference<>(destination);
      listener = new ServerSocket();
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      acceptor = Thread.ofVirtual().name("r4-ide-carrier-switch").start(this::acceptLoop);
    }

    private int port() {
      return listener.getLocalPort();
    }

    private void routeTo(InetSocketAddress address) {
      destination.set(address);
    }

    private void dropActiveCarrier() throws IOException {
      Socket socket = active.getAndSet(null);
      if (socket != null) {
        socket.close();
      }
    }

    private void acceptLoop() {
      while (!closed) {
        try {
          Socket incoming = listener.accept();
          Socket outgoing = new Socket();
          outgoing.connect(destination.get(), 5000);
          active.set(incoming);
          Thread.ofVirtual().start(() -> pump(incoming, outgoing));
          Thread.ofVirtual().start(() -> pump(outgoing, incoming));
        } catch (IOException failure) {
          if (!closed) {
            throw new IllegalStateException("loopback carrier relay failed", failure);
          }
        }
      }
    }

    private void pump(Socket source, Socket target) {
      try {
        source.getInputStream().transferTo(target.getOutputStream());
      } catch (IOException ignored) {
        // Closing either carrier half is the deliberate reconnect trigger.
      } finally {
        try {
          target.close();
        } catch (IOException ignored) {
          // The paired pump owns the same carrier lifetime.
        }
      }
    }

    @Override
    public void close() {
      closed = true;
      try {
        dropActiveCarrier();
        listener.close();
      } catch (IOException ignored) {
        // Best-effort cleanup of this test-owned loopback server socket.
      }
      acceptor.interrupt();
    }
  }
}
