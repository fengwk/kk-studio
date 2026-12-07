package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.NotificationIdeConnectionEndedPublisher;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Role;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import javax.sql.DataSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Exercises production connection-end publication across two independent PostgreSQL LISTEN nodes.
 */
@EnabledIfSystemProperty(named = "kk-studio.it.ide.code-server-release", matches = ".*")
class IdeConnectionEndedCrossNodeIntegrationTest extends WebPostgresTestSupport {

  private static final String CLUSTER_SECRET = "ide-connection-ended-cross-node-test-secret";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Duration READY_TIMEOUT = Duration.ofSeconds(120);
  private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(5);

  @DynamicPropertySource
  static void clusterProperties(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.cluster.secret", () -> CLUSTER_SECRET);
  }

  @LocalServerPort private int port;

  @Autowired private EnvironmentDaemonServer daemonServer;

  @Autowired private IdeViewSnapshotStore snapshots;

  @Autowired private IdeViewService ownerViews;

  @Autowired private JdbcTemplate jdbc;

  @Autowired private ChatSpaceService chatSpaces;

  @Autowired private ChatSpaceShares chatSpaceShares;

  @Autowired private ChatSpaceAccess chatSpaceAccess;

  @Autowired private StudioAccountService accounts;

  private ProductionDaemonFixture daemon;
  private Path records;
  private PostgresNotificationBus observerBus;

  /**
   * A real event connection publishes through Studio's bus. An independent LISTEN connection
   * observes the exact notification; Studio's owner subscriber releases the live view.
   */
  @Test
  void publishesOnlySuccessfullyOpenedEnvironmentToIndependentNodeOnClientDisconnect()
      throws Exception {
    LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
    CountDownLatch subscribed = new CountDownLatch(1);
    DataSource nodeBDataSource =
        new SimpleDriverDataSource(
            new Driver(), sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword());
    observerBus =
        new PostgresNotificationBus(
            nodeBDataSource, () -> Duration.ofMillis(15), () -> Duration.ofMillis(50));
    observerBus.subscribe(
        NotificationIdeConnectionEndedPublisher.TOPIC, received::add, subscribed::countDown);
    observerBus.start();
    assertTrue(subscribed.await(5, TimeUnit.SECONDS), "node B must complete LISTEN/resync first");

    String environmentId = startEnvironmentAndDaemon();
    UUID sessionId = UUID.randomUUID();

    // A connection that never completes an IDE mutation is noise and must not announce this env.
    try (MuxWebSocketTestClient unused = connectEvents()) {
      JsonNode connected = JSON.readTree(unused.nextText());
      assertEquals("connected", connected.path("type").asText());
    }
    assertNullWithin(received, 500, "an unused client connection must not publish an IDE end");

    MuxWebSocketTestClient events = connectEvents();
    boolean eventsClosed = false;
    try {
      JsonNode connected = JSON.readTree(events.nextText());
      assertEquals("connected", connected.path("type").asText());
      UUID eventNode = UUID.fromString(connected.path("eventNodeId").asText());
      UUID connection = UUID.fromString(connected.path("connectionId").asText());
      UUID viewId = UUID.randomUUID();
      UUID claimId = UUID.randomUUID();
      events.sendText(
          "{\"type\":\"ide-use\",\"browserSessionId\":\""
              + sessionId
              + "\",\"revision\":\"1\",\"views\":[{\"environmentId\":\""
              + environmentId
              + "\",\"viewId\":\""
              + viewId
              + "\",\"claimId\":\""
              + claimId
              + "\",\"action\":\"create\",\"directory\":\""
              + daemon.workspaceDirectory()
              + "\"}]}");
      JsonNode accepted = JSON.readTree(events.nextText());
      while (!"ide-use-accepted".equals(accepted.path("type").asText())) {
        accepted = JSON.readTree(events.nextText());
      }
      assertEquals("1", accepted.path("revision").asText());
      JsonNode intent = accepted.path("intents").get(0);
      assertNotNull(intent, "the server must acknowledge the pending CREATE intent");

      String openBody =
          "{\"browserSessionId\":\""
              + sessionId
              + "\",\"eventNodeId\":\""
              + eventNode
              + "\",\"connectionId\":\""
              + connection
              + "\",\"claimId\":\""
              + claimId
              + "\",\"intentRevision\":\""
              + intent.path("intentRevision").asText()
              + "\",\"action\":\"create\",\"directory\":\""
              + daemon.workspaceDirectory()
              + "\"}";
      HttpResponse<String> opened =
          send(
              HttpRequest.newBuilder(
                      URI.create(
                          baseUrl()
                              + "/api/ide/environments/"
                              + environmentId
                              + "/views/"
                              + viewId))
                  .header("Content-Type", "application/json")
                  .header("Origin", baseUrl())
                  .header("Cookie", adminCookieHeader())
                  .PUT(HttpRequest.BodyPublishers.ofString(openBody))
                  .build());
      assertEquals(200, opened.statusCode(), opened.body());
      JsonNode openedView = JSON.readTree(opened.body());
      assertEquals(viewId.toString(), openedView.path("viewId").asText());
      assertTrue(Long.parseLong(openedView.path("bindingEpoch").asText()) > 0);

      events.close();
      eventsClosed = true;
      String expected = environmentId + ":" + eventNode + ":" + connection;
      assertEquals(
          expected,
          received.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
          "the independent node must receive the exact environment and physical connection identity");
      assertNullWithin(received, 500, "a connection end is emitted once per environment");
      awaitReleasedBinding(environmentId, viewId);
    } finally {
      if (!eventsClosed) {
        events.close();
      }
    }
  }

  /** A committed member removal must close the member's still-connected scoped IDE view. */
  @Test
  void committedMemberRemovalRevokesTheOpenView() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    UUID environment = UUID.fromString(environmentId);
    UUID adminId = WebAccountTestFixture.adminUserId(jdbc);
    var spaceOwner =
        accounts.create(
            "ide-acl-owner-" + UUID.randomUUID().toString().substring(0, 8),
            "ide-acl-integration-test-password",
            StudioRole.USER);
    var space = chatSpaces.create(spaceOwner.id(), "IDE ACL " + UUID.randomUUID());
    chatSpaces.putMember(spaceOwner.id(), space.id(), adminId, Role.MEMBER);
    chatSpaceShares.share(adminId, space.id(), AssetKind.ENVIRONMENT, environment);
    assertTrue(chatSpaceAccess.canUseEnv(adminId, environment, space.id()));

    UUID browserSessionId = UUID.randomUUID();
    UUID viewId = UUID.randomUUID();
    UUID claimId = UUID.randomUUID();
    try (MuxWebSocketTestClient events = connectEvents()) {
      JsonNode connected = JSON.readTree(events.nextText());
      UUID eventNodeId = UUID.fromString(connected.path("eventNodeId").asText());
      UUID connectionId = UUID.fromString(connected.path("connectionId").asText());
      events.sendText(
          "{\"type\":\"ide-use\",\"browserSessionId\":\""
              + browserSessionId
              + "\",\"revision\":\"1\",\"views\":[{\"environmentId\":\""
              + environmentId
              + "\",\"viewId\":\""
              + viewId
              + "\",\"claimId\":\""
              + claimId
              + "\",\"action\":\"create\",\"directory\":\""
              + daemon.workspaceDirectory()
              + "\"}]}");
      JsonNode accepted = JSON.readTree(events.nextText());
      while (!"ide-use-accepted".equals(accepted.path("type").asText())) {
        accepted = JSON.readTree(events.nextText());
      }
      JsonNode intent = accepted.path("intents").get(0);
      String openBody =
          "{\"browserSessionId\":\""
              + browserSessionId
              + "\",\"eventNodeId\":\""
              + eventNodeId
              + "\",\"connectionId\":\""
              + connectionId
              + "\",\"claimId\":\""
              + claimId
              + "\",\"intentRevision\":\""
              + intent.path("intentRevision").asText()
              + "\",\"action\":\"create\",\"directory\":\""
              + daemon.workspaceDirectory()
              + "\",\"chatSpaceId\":\""
              + space.id()
              + "\"}";
      HttpResponse<String> response =
          send(
              HttpRequest.newBuilder(
                      URI.create(
                          baseUrl()
                              + "/api/ide/environments/"
                              + environmentId
                              + "/views/"
                              + viewId))
                  .header("Content-Type", "application/json")
                  .header("Origin", baseUrl())
                  .header("Cookie", adminCookieHeader())
                  .PUT(HttpRequest.BodyPublishers.ofString(openBody))
                  .build());
      assertEquals(200, response.statusCode(), response.body());

      chatSpaces.removeMember(spaceOwner.id(), space.id(), adminId);
      assertFalse(chatSpaceAccess.canUseEnv(adminId, environment, space.id()));
      awaitRevokedBinding(environmentId, viewId);
    }
  }

  @AfterEach
  void stopCrossNodeFixtures() {
    if (observerBus != null) {
      observerBus.close();
      observerBus = null;
    }
    if (daemon != null) {
      daemon.close();
      daemon = null;
    }
  }

  private String startEnvironmentAndDaemon() throws Exception {
    JsonNode created =
        postJson(
            "/api/platform/environments",
            "{\"name\":\"ide-cross-node-" + UUID.randomUUID() + "\",\"daemonConfig\":{}}",
            201);
    String environmentId = created.path("id").asText();
    String version = created.path("version").asText();
    assertFalse(environmentId.isBlank());
    Path release = Path.of(System.getProperty("kk-studio.it.ide.code-server-release"));
    assertTrue(Files.isDirectory(release), "the configured code-server release must exist");
    DaemonBinary.BoundCard card =
        DaemonBinary.bind(
            HttpClient.newHttpClient(),
            URI.create(baseUrl()),
            adminCookieHeader(),
            environmentId,
            version);
    records = Files.createTempDirectory("ide-cross-node-records-");
    if (Files.getFileStore(records).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(records, PosixFilePermissions.fromString("rwx------"));
    }
    daemon = ProductionDaemonFixture.start(repoRoot(), release, card, records);
    long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
    String lastStatus = "unknown";
    while (System.nanoTime() < deadline) {
      assertTrue(daemon.alive(), "Daemon exited before READY; see " + daemon.stderrLog());
      JsonNode environment = getJson("/api/platform/environments/" + environmentId);
      lastStatus = environment.path("status").asText("unknown");
      if ("READY".equals(lastStatus)) {
        return environmentId;
      }
      Thread.sleep(200);
    }
    throw new AssertionError("Daemon did not reach READY, last status=" + lastStatus);
  }

  private void awaitRevokedBinding(String environmentId, UUID viewId) throws Exception {
    EnvironmentId id = EnvironmentId.parse(environmentId);
    long deadline = System.nanoTime() + DELIVERY_TIMEOUT.toNanos();
    while (System.nanoTime() < deadline) {
      DaemonConnectionIdentity identity = daemonServer.connectionIdentity(id).orElse(null);
      if (identity != null
          && snapshots
              .snapshot(identity)
              .flatMap(snapshot -> snapshot.find(viewId))
              .map(view -> view.bindingReleased() || view.state() != IdeViewState.OPEN)
              .orElse(false)) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError(
        "the production ACL subscriber did not revoke the IDE binding within " + DELIVERY_TIMEOUT);
  }

  private void awaitReleasedBinding(String environmentId, UUID viewId) throws Exception {
    EnvironmentId id = EnvironmentId.parse(environmentId);
    long deadline = System.nanoTime() + DELIVERY_TIMEOUT.toNanos();
    while (System.nanoTime() < deadline) {
      DaemonConnectionIdentity identity = daemonServer.connectionIdentity(id).orElse(null);
      if (identity != null
          && snapshots
              .snapshot(identity)
              .flatMap(snapshot -> snapshot.find(viewId))
              .map(IdeViewSnapshotStore.View::bindingReleased)
              .orElse(false)) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError(
        "the production owner subscriber did not release the binding within " + DELIVERY_TIMEOUT);
  }

  private MuxWebSocketTestClient connectEvents() throws Exception {
    return MuxWebSocketTestClient.connect(
        HttpClient.newHttpClient(),
        URI.create("ws://127.0.0.1:" + port + "/ws/client"),
        adminCookieHeader(),
        baseUrl());
  }

  private JsonNode postJson(String path, String body, int expectedStatus) throws Exception {
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Content-Type", "application/json")
                .header("Origin", baseUrl())
                .header("Cookie", adminCookieHeader())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());
    assertEquals(expectedStatus, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private JsonNode getJson(String path) throws Exception {
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Origin", baseUrl())
                .header("Cookie", adminCookieHeader())
                .GET()
                .build());
    assertEquals(200, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private static HttpResponse<String> send(HttpRequest request)
      throws IOException, InterruptedException {
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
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
    throw new IllegalStateException("cannot locate the repository root");
  }

  private static void assertNullWithin(
      LinkedBlockingQueue<String> queue, long durationMillis, String message)
      throws InterruptedException {
    String unexpected = queue.poll(durationMillis, TimeUnit.MILLISECONDS);
    assertTrue(unexpected == null, message + ": " + unexpected);
  }
}
