package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.jetty.JettyServerCustomizer;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewSummary;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.environment.ide.IdeProductionChainSupport.IntentView;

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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Real Daemon carrier reconnect from owner A to owner B, with A's browser proof still live. */
@Import(IdeOwnerHandoffCrossNodeIntegrationTest.OwnerTlsConfiguration.class)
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
  private static final int OWNER_TLS_PORT;
  private static final int NODE_B_TLS_PORT;

  static {
    try {
      TLS_DIR = Files.createTempDirectory("r4-ide-owner-handoff-tls-");
      if (Files.getFileStore(TLS_DIR).supportsFileAttributeView("posix")) {
        Files.setPosixFilePermissions(TLS_DIR, PosixFilePermissions.fromString("rwx------"));
      }
      KEY_STORE = TLS_DIR.resolve("keys.p12");
      TRUST_STORE = TLS_DIR.resolve("trust.p12");
      generateTlsStores();
      try (var ownerSocket = new ServerSocket(0);
          var nodeBSocket = new ServerSocket(0)) {
        OWNER_TLS_PORT = ownerSocket.getLocalPort();
        NODE_B_TLS_PORT = nodeBSocket.getLocalPort();
      }
      OWNER_INTERNAL_ORIGIN = URI.create("https://localhost:" + OWNER_TLS_PORT);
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
  @Autowired private SpaceAccess access;
  @Autowired private EnvironmentOwnerRoutes nodes;
  @Autowired private JdbcClusterNodeRegistry localNodes;
  @Autowired private EnvironmentDaemonServer daemonServer;
  @Autowired private IdeViewSnapshotStore snapshots;
  @Autowired private IdeBrowserUseAccess browserUse;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID ownerNodeId;

  private ProductionDaemonFixture daemon;
  private CarrierSwitch carrier;
  private ConfigurableApplicationContext nodeB;
  private final BlockingQueue<Observation> nodeBCommands = new LinkedBlockingQueue<>();

  /** The positive scope remains granted while the new owner revokes only the denied scope. */
  @Test
  void newOwnerRenewsOnlyProvenScopesAndRevokesDeniedScope() throws Exception {
    localNodes.registerLocalNode(OWNER_INTERNAL_ORIGIN, Duration.ofMinutes(30));
    Long adminId = WebAccountTestFixture.adminUserId(jdbc);
    String username = "r4-ide-handoff-user-" + UUID.randomUUID().toString().substring(0, 8);
    String password = "r4-ide-handoff-user-password";
    var actor = accounts.create(username, password, StudioRole.USER);
    Long actorId = actor.id();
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
      registerBoundUse(
          deniedEvents, environmentId, deniedSession, deniedView, deniedClaim, deniedEpoch);
      registerBoundUse(
          allowedEvents, environmentId, allowedSession, allowedView, allowedClaim, allowedEpoch);
      assertTrue(access.canUseEnv(actorId, environment.value(), deniedSpace.id()));
      assertTrue(access.canUseEnv(actorId, environment.value(), allowedSpace.id()));
      await(
          () ->
              hasIdeDataGrant(daemonServer, environment, deniedView)
                  && hasIdeDataGrant(daemonServer, environment, allowedView));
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
      // The route is published before B marks its local session READY. Observe B's real
      // snapshot request before reading the identity of that READY session.
      Observation readyPull = awaitObservation(IdeAction.LIST_VIEWS, null);
      DaemonConnectionIdentity bIdentity =
          nodeB
              .getBean(EnvironmentDaemonServer.class)
              .connectionIdentity(environment)
              .orElseThrow();
      assertEquals(
          daemonInstanceId,
          bIdentity.daemonInstanceId(),
          "the same Daemon process must own B's READY connection");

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
      assertEquals(deniedSpace.id().longValue(), initialDenied.getChatSpaceId());
      assertEquals(allowedSpace.id().longValue(), initialAllowed.getChatSpaceId());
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
      assertEquals(allowedSpace.id().longValue(), stillAllowed.getChatSpaceId());
      assertFalse(stillAllowed.getBindingReleased());

      EnvironmentDaemonServer ownerB = nodeB.getBean(EnvironmentDaemonServer.class);
      await(
          () ->
              !hasIdeDataGrant(ownerB, environment, deniedView)
                  && hasIdeDataGrant(ownerB, environment, allowedView));
      assertTrue(daemon.alive());
    }
  }

  private UUID nodeBNodeId;
  private URI nodeBInternalOrigin;
  private int nodeBPort;

  private void startNodeB() throws Exception {
    nodeBInternalOrigin = URI.create("https://localhost:" + NODE_B_TLS_PORT);
    SpringApplication application =
        new SpringApplication(WebTestApplication.class, NodeBTlsConfiguration.class);
    application.addInitializers(
        context ->
            context
                .getBeanFactory()
                .addBeanPostProcessor(new NodeBTransportCapture(nodeBCommands)));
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
            issued.deploymentId(),
            issued.environmentName(),
            issued.studioPublicKey(),
            issued.token());
    Path records = Files.createTempDirectory("r4-ide-owner-handoff-records-");
    if (Files.getFileStore(records).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(records, PosixFilePermissions.fromString("rwx------"));
    }
    daemon = ProductionDaemonFixture.start(repoRoot(), release, card, records);
    long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
    EnvironmentId id = EnvironmentId.parse(environmentId);
    while (System.nanoTime() < deadline) {
      JsonNode state = getJson("/api/platform/environments/" + environmentId);
      if ("READY".equals(state.path("status").asText()) && daemonServer.local(id).isPresent()) {
        return environmentId;
      }
      assertTrue(daemon.alive(), "real Daemon exited before READY; see " + daemon.stderrLog());
      Thread.sleep(200);
    }
    throw new AssertionError("real Daemon did not reach IDE readiness through owner A");
  }

  private Space foreignSharedSpace(
      Long adminId, Long actorId, String environmentId, String suffix) {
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
    shares.share(adminId, space.id(), AssetKind.ENVIRONMENT, Long.valueOf(environmentId));
    assertTrue(access.canUseEnv(actorId, Long.valueOf(environmentId), space.id()));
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
      Long scope)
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
            + "\","
            + IntentView.createFields(daemon.workspaceDirectory().toString())
            + ",\"chatSpaceId\":\""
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
            + "\",\"revision\":\"1\",\"publicKey\":\""
            + "A".repeat(43)
            + "\",\"views\":[{\"environmentId\":\""
            + environmentId
            + "\",\"viewId\":\""
            + view
            + "\",\"claimId\":\""
            + claim
            + "\","
            + IntentView.createFields(daemon.workspaceDirectory().toString())
            + "}]}");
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
            + "\",\"revision\":\"2\",\"publicKey\":\""
            + "A".repeat(43)
            + "\",\"views\":[{\"environmentId\":\""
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

  private boolean hasIdeDataGrant(
      EnvironmentDaemonServer server, EnvironmentId environment, UUID viewId) {
    String instanceId = server.connectionIdentity(environment).orElseThrow().daemonInstanceId();
    return server.grantRegistry().entries(environment, instanceId).stream()
        .anyMatch(
            entry ->
                entry.grant().getKey().getStreamType().equals("ide-data")
                    && entry.grant().getKey().getReference().equals(viewId.toString()));
  }

  private IdeViewSummary findView(IdeResult result, UUID viewId) {
    return result.getViewsList().stream()
        .filter(view -> viewId.toString().equals(view.getViewId()))
        .findFirst()
        .orElse(null);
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
      if (Files.isDirectory(current.resolve("environment"))
          && Files.isDirectory(current.resolve("server/web"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new IllegalStateException("cannot locate repository root");
  }

  @AfterEach
  void closeFixtures() {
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
      jdbc.update("delete from cluster_node where id = ?", nodeBNodeId);
      nodeB = null;
    }
  }

  @AfterAll
  static void closeOwnerTls() throws IOException {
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

  private record Space(Long ownerId, Long id) {}

  private record EventIdentity(UUID eventNodeId, UUID connectionId) {}

  private record Observation(
      DaemonConnectionIdentity identity, IdeCommand command, IdeResult result, Throwable failure) {}

  @FunctionalInterface
  private interface CheckedBoolean {
    boolean get() throws Exception;
  }

  @Configuration(proxyBeanMethods = false)
  static class OwnerTlsConfiguration {
    @Bean
    JettyServerCustomizer ownerRpcTlsConnector() {
      return server -> addTlsConnector(server, OWNER_TLS_PORT);
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class NodeBTlsConfiguration {
    @Bean
    JettyServerCustomizer nodeBRpcTlsConnector() {
      return server -> addTlsConnector(server, NODE_B_TLS_PORT);
    }
  }

  private static void addTlsConnector(Server server, int port) {
    var ssl = new SslContextFactory.Server();
    ssl.setKeyStorePath(KEY_STORE.toAbsolutePath().toString());
    ssl.setKeyStorePassword(TLS_PASSWORD);
    var https = new HttpConfiguration();
    https.addCustomizer(new SecureRequestCustomizer());
    var connector =
        new ServerConnector(
            server, new SslConnectionFactory(ssl, "http/1.1"), new HttpConnectionFactory(https));
    connector.setHost("127.0.0.1");
    connector.setPort(port);
    server.addConnector(connector);
  }

  private static final class NodeBTransportCapture implements BeanPostProcessor {
    private final BlockingQueue<Observation> commands;

    private NodeBTransportCapture(BlockingQueue<Observation> commands) {
      this.commands = commands;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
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
                                new Observation(request.identity(), command, result, failure)));
                return request;
              })
          .when(spy)
          .requestIde(any(), any());
      return spy;
    }
  }

  static final class CarrierSwitch implements AutoCloseable {
    private final ServerSocket listener;
    private final AtomicReference<InetSocketAddress> destination;
    private final AtomicReference<Socket> active = new AtomicReference<>();
    final Thread acceptor;
    private volatile boolean closed;

    CarrierSwitch(InetSocketAddress destination) throws IOException {
      this.destination = new AtomicReference<>(destination);
      listener = new ServerSocket();
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      acceptor = Thread.ofVirtual().name("r4-ide-carrier-switch").start(this::acceptLoop);
    }

    int port() {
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
          try {
            outgoing.connect(destination.get(), 5000);
            active.set(incoming);
            Thread.ofVirtual().start(() -> pump(incoming, outgoing));
            Thread.ofVirtual().start(() -> pump(outgoing, incoming));
          } catch (IOException | RuntimeException | Error failure) {
            active.compareAndSet(incoming, null);
            try (incoming;
                outgoing) {
              throw failure;
            }
          }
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
