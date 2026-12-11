package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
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
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeOpenMode;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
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

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exercises production IDE connection-end publication between independently registered Studio
 * nodes.
 */
@EnabledIfSystemProperty(named = "kk-studio.it.ide.code-server-release", matches = ".*")
class IdeConnectionEndedCrossNodeIntegrationTest extends WebPostgresTestSupport {

  private static final String CLUSTER_SECRET = "ide-connection-ended-cross-node-test-secret";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Duration READY_TIMEOUT = Duration.ofSeconds(120);
  private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration MUX_IDLE_TIMEOUT = Duration.ofSeconds(45);
  private static final String TLS_PASSWORD = "cross-node-test-password";
  private static final Path TLS_DIRECTORY;
  private static final Path TLS_KEY_STORE;
  private static final Path TLS_TRUST_STORE;
  private static final HttpsServer OWNER_INTERNAL_TLS_SERVER;
  private static final URI OWNER_INTERNAL_ORIGIN;
  private static final AtomicReference<URI> OWNER_HTTP_ORIGIN = new AtomicReference<>();
  private static final HttpClient OWNER_FORWARD_CLIENT = HttpClient.newHttpClient();

  static {
    try {
      TLS_DIRECTORY = Files.createTempDirectory("ide-cross-node-tls-");
      if (Files.getFileStore(TLS_DIRECTORY).supportsFileAttributeView("posix")) {
        Files.setPosixFilePermissions(TLS_DIRECTORY, PosixFilePermissions.fromString("rwx------"));
      }
      TLS_KEY_STORE = TLS_DIRECTORY.resolve("event-node.p12");
      TLS_TRUST_STORE = TLS_DIRECTORY.resolve("event-node-trust.p12");
      generateTlsStores();
      OWNER_INTERNAL_TLS_SERVER = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      OWNER_INTERNAL_TLS_SERVER.setHttpsConfigurator(new HttpsConfigurator(serverSslContext()));
      OWNER_INTERNAL_TLS_SERVER.createContext("/", new OwnerInternalForwarder());
      OWNER_INTERNAL_TLS_SERVER.start();
      OWNER_INTERNAL_ORIGIN =
          URI.create("https://localhost:" + OWNER_INTERNAL_TLS_SERVER.getAddress().getPort());
    } catch (Exception error) {
      throw new ExceptionInInitializerError(error);
    }
  }

  @DynamicPropertySource
  static void clusterProperties(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.cluster.secret", () -> CLUSTER_SECRET);
    registry.add("kk-studio.ide.origin", () -> "http://127.0.0.1:80");
    // The local owner uses a loopback TLS facade for its internal HTTPS origin. Its outbound
    // client trusts the ephemeral certificate used by that facade and by the second node.
    registry.add("kk-studio.cluster.internal-url", OWNER_INTERNAL_ORIGIN::toString);
    registry.add("kk-studio.cluster.ssl-bundle", () -> "cross-node-test");
    registry.add(
        "spring.ssl.bundle.jks.cross-node-test.truststore.location",
        () -> "file:" + TLS_TRUST_STORE);
    registry.add("spring.ssl.bundle.jks.cross-node-test.truststore.password", () -> TLS_PASSWORD);
    registry.add("spring.ssl.bundle.jks.cross-node-test.truststore.type", () -> "PKCS12");
  }

  @LocalServerPort private int port;

  @Autowired private EnvironmentDaemonServer daemonServer;

  @MockitoSpyBean private IdeCommandTransport leaseTransport;

  @Autowired private IdeBrowserUseAccess browserUse;

  @Autowired private IdeViewSnapshotStore snapshots;

  @Autowired private JdbcTemplate jdbc;

  @Autowired private ChatSpaceService chatSpaces;

  @Autowired private ChatSpaceShares chatSpaceShares;

  @Autowired private ChatSpaceAccess chatSpaceAccess;

  @Autowired private StudioAccountService accounts;

  @Autowired private ClusterNodeRegistry clusterNodes;

  @Autowired private JdbcClusterNodeRegistry ownerJdbcClusterRegistry;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID ownerNodeId;

  private ProductionDaemonFixture daemon;
  private Path records;
  private ConfigurableApplicationContext eventNodeContext;
  private HttpClient eventNodeClient;

  /**
   * A committed RESUME result and its immediate read-back are lost at the real transport boundary;
   * replay on the same cross-node browser connection must still establish the new local epoch.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void committedResumeWithLostReceiptAppearsInManagedInventory(boolean recoverFirst)
      throws Exception {
    startEventNode();
    String environmentId = startEnvironmentAndDaemon();
    EnvironmentId environment = EnvironmentId.parse(environmentId);
    UUID eventNodeId = eventNodeInstanceId();
    UUID adminId = WebAccountTestFixture.adminUserId(jdbc);
    var spaceOwner =
        accounts.create(
            "ide-lost-receipt-owner-" + UUID.randomUUID().toString().substring(0, 8),
            "ide-lost-receipt-test-password",
            StudioRole.USER);
    var space = chatSpaces.create(spaceOwner.id(), "IDE lost receipt " + UUID.randomUUID());
    chatSpaces.putMember(spaceOwner.id(), space.id(), adminId, Role.MEMBER);
    chatSpaceShares.share(adminId, space.id(), AssetKind.ENVIRONMENT, environment.value());
    assertTrue(chatSpaceAccess.canUseEnv(adminId, environment.value(), space.id()));
    LeaseCapture leaseCapture = new LeaseCapture(environment);
    doAnswer(
            invocation -> {
              EnvironmentId leaseEnvironment = invocation.getArgument(0);
              DaemonIdeLease lease = invocation.getArgument(2);
              invocation.callRealMethod();
              leaseCapture.afterSend(leaseEnvironment, lease);
              return null;
            })
        .when(leaseTransport)
        .sendIdeLease(any(), any(), any());
    UUID sessionId = UUID.randomUUID();
    UUID viewId = UUID.randomUUID();
    UUID originalClaim = UUID.randomUUID();
    UUID resumedClaim = UUID.randomUUID();

    try (MuxWebSocketTestClient events = connectEvents(eventNodeOrigin())) {
      JsonNode connected = JSON.readTree(events.nextText());
      EventIdentity originalIdentity = eventIdentity(connected);
      assertEquals(eventNodeId, originalIdentity.eventNodeId());
      JsonNode createIntent =
          registerUse(
              events,
              sessionId,
              1,
              "{\"environmentId\":\""
                  + environmentId
                  + "\",\"viewId\":\""
                  + viewId
                  + "\",\"claimId\":\""
                  + originalClaim
                  + "\",\"action\":\"create\",\"directory\":\""
                  + daemon.workspaceDirectory()
                  + "\"}");
      JsonNode created =
          openView(
              environmentId,
              viewId,
              sessionId,
              originalIdentity,
              originalClaim,
              createIntent,
              "create",
              null,
              null,
              space.id());
      long originalEpoch = Long.parseLong(created.path("bindingEpoch").asText());
      String daemonInstanceId = created.path("daemonInstanceId").asText();

      JsonNode resumeIntent =
          registerUse(
              events,
              sessionId,
              2,
              "{\"environmentId\":\""
                  + environmentId
                  + "\",\"viewId\":\""
                  + viewId
                  + "\",\"claimId\":\""
                  + resumedClaim
                  + "\",\"action\":\"resume\",\"expectedDaemonInstanceId\":\""
                  + daemonInstanceId
                  + "\",\"expectedBindingEpoch\":\""
                  + originalEpoch
                  + "\"}");
      LostResumeReceipt fault = new LostResumeReceipt();
      doAnswer(
              invocation -> {
                EnvironmentId requestedEnvironment = invocation.getArgument(0);
                IdeCommand command = invocation.getArgument(1);
                if (environment.equals(requestedEnvironment)
                    && command.getAction() == IdeAction.OPEN_VIEW
                    && command.getMode() == IdeOpenMode.RESUME
                    && viewId.toString().equals(command.getViewId())) {
                  IdeRequest sent = (IdeRequest) invocation.callRealMethod();
                  CompletableFuture<IdeResult> lostReply =
                      sent.reply()
                          .thenApply(
                              result -> {
                                fault.resumeCommitted.countDown();
                                throw new CompletionException(
                                    new IllegalStateException("test dropped committed IDE_RESULT"));
                              });
                  return new IdeRequest(sent.identity(), sent.invocationId(), lostReply);
                }
                if (environment.equals(requestedEnvironment)
                    && command.getAction() == IdeAction.LIST_VIEWS
                    && fault.resumeCommitted.getCount() == 0
                    && isResumeReadback()
                    && fault.failReadback.compareAndSet(true, false)) {
                  throw new EnvironmentCapabilitySendUncertainException(
                      "test one-shot failure sending immediate LIST_VIEWS");
                }
                return invocation.callRealMethod();
              })
          .when(leaseTransport)
          .requestIde(any(), any());

      HttpResponse<String> firstAttempt =
          sendOpenView(
              environmentId,
              viewId,
              sessionId,
              originalIdentity,
              resumedClaim,
              resumeIntent,
              "resume",
              daemonInstanceId,
              originalEpoch,
              space.id());
      assertTrue(
          fault.resumeCommitted.await(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
          "the real Daemon must commit RESUME before its IDE_RESULT is suppressed");
      assertEquals(409, firstAttempt.statusCode(), firstAttempt.body());
      assertEquals(
          "IDE_OUTCOME_UNKNOWN", JSON.readTree(firstAttempt.body()).path("reason").asText());
      assertFalse(fault.failReadback.get(), "the one-shot immediate LIST_VIEWS fault must occur");

      if (recoverFirst) {
        UUID recoveryClaim = UUID.randomUUID();
        try (MuxWebSocketTestClient recoveryEvents = connectEvents(eventNodeOrigin())) {
          EventIdentity recoveryIdentity = eventIdentity(JSON.readTree(recoveryEvents.nextText()));
          JsonNode recoveryIntent =
              registerUse(
                  recoveryEvents,
                  sessionId,
                  1,
                  "{\"environmentId\":\""
                      + environmentId
                      + "\",\"viewId\":\""
                      + viewId
                      + "\",\"claimId\":\""
                      + recoveryClaim
                      + "\",\"action\":\"recover\",\"originalClaimId\":\""
                      + resumedClaim
                      + "\",\"originalEventNodeId\":\""
                      + originalIdentity.eventNodeId()
                      + "\",\"originalConnectionId\":\""
                      + originalIdentity.connectionId()
                      + "\",\"expectedDaemonInstanceId\":\""
                      + daemonInstanceId
                      + "\"}");
          HttpResponse<String> recovered =
              sendRecoverView(
                  environmentId,
                  viewId,
                  sessionId,
                  recoveryIdentity,
                  recoveryClaim,
                  recoveryIntent,
                  resumedClaim,
                  originalIdentity,
                  daemonInstanceId,
                  0,
                  space.id(),
                  adminCookieHeader());
          assertEquals(200, recovered.statusCode(), recovered.body());
          JsonNode recoveredBody = JSON.readTree(recovered.body());
          assertTrue(recoveredBody.path("requiresResume").asBoolean());
          assertFalse(recoveredBody.hasNonNull("entryUrl"));
          long recoveredEpoch = Long.parseLong(recoveredBody.path("bindingEpoch").asText());
          assertTrue(recoveredEpoch > originalEpoch);
          assertInventoryBinding(environmentId, viewId);
        }
      }

      HttpResponse<String> replay =
          sendOpenView(
              environmentId,
              viewId,
              sessionId,
              originalIdentity,
              resumedClaim,
              resumeIntent,
              "resume",
              daemonInstanceId,
              originalEpoch,
              space.id());
      assertEquals(200, replay.statusCode(), replay.body());
      long resumedEpoch =
          Long.parseLong(JSON.readTree(replay.body()).path("bindingEpoch").asText());
      assertTrue(resumedEpoch > originalEpoch);
      assertInventoryBinding(environmentId, viewId);

      String wrongUsername =
          "ide-lost-receipt-wrong-" + UUID.randomUUID().toString().substring(0, 8);
      String wrongPassword = "ide-lost-receipt-wrong-password";
      var wrongUser = accounts.create(wrongUsername, wrongPassword, StudioRole.USER);
      chatSpaces.putMember(spaceOwner.id(), space.id(), wrongUser.id(), Role.MEMBER);
      assertTrue(chatSpaceAccess.canUseEnv(wrongUser.id(), environment.value(), space.id()));
      String wrongCookie =
          StudioBrowserSession.COOKIE + "=" + accounts.login(wrongUsername, wrongPassword).token();
      UUID wrongClaim = UUID.randomUUID();
      try (MuxWebSocketTestClient wrongEvents = connectEvents(eventNodeOrigin(), wrongCookie)) {
        EventIdentity wrongIdentity = eventIdentity(JSON.readTree(wrongEvents.nextText()));
        JsonNode wrongIntent =
            registerUse(
                wrongEvents,
                sessionId,
                1,
                "{\"environmentId\":\""
                    + environmentId
                    + "\",\"viewId\":\""
                    + viewId
                    + "\",\"claimId\":\""
                    + wrongClaim
                    + "\",\"action\":\"recover\",\"originalClaimId\":\""
                    + resumedClaim
                    + "\",\"originalEventNodeId\":\""
                    + originalIdentity.eventNodeId()
                    + "\",\"originalConnectionId\":\""
                    + originalIdentity.connectionId()
                    + "\",\"expectedDaemonInstanceId\":\""
                    + daemonInstanceId
                    + "\",\"expectedBindingEpoch\":\""
                    + resumedEpoch
                    + "\"}");
        HttpResponse<String> wrongRecovery =
            sendRecoverView(
                environmentId,
                viewId,
                sessionId,
                wrongIdentity,
                wrongClaim,
                wrongIntent,
                resumedClaim,
                originalIdentity,
                daemonInstanceId,
                resumedEpoch,
                space.id(),
                wrongCookie);
        assertEquals(404, wrongRecovery.statusCode(), wrongRecovery.body());
      }

      registerBoundUse(events, environmentId, sessionId, viewId, resumedClaim, 3, resumedEpoch);
      assertTrue(
          browserUse
              .activeBoundProofs(
                  originalIdentity.eventNodeId(),
                  originalIdentity.connectionId(),
                  sessionId,
                  adminId)
              .isPresent());
      DaemonIdeLease.Binding newBinding =
          new DaemonIdeLease.Binding(viewId, sessionId, resumedEpoch);
      leaseCapture.expectBinding(newBinding);
      DaemonIdeLease nextLease =
          leaseCapture.awaitLeaseContaining(newBinding, Duration.ofSeconds(35));
      assertNotNull(nextLease, "the real IDE_LEASE must carry the replayed binding epoch");
      assertFalse(
          leaseCapture.contains(
              nextLease, new DaemonIdeLease.Binding(viewId, sessionId, originalEpoch)),
          "the old epoch must not be leased after RESUME");

      chatSpaces.removeMember(spaceOwner.id(), space.id(), adminId);
      assertFalse(chatSpaceAccess.canUseEnv(adminId, environment.value(), space.id()));
      awaitRevokedBinding(environmentId, viewId);
    }
  }

  /**
   * A physical connection on an independently registered Studio node releases and resumes a view.
   */
  @Test
  void crossNodeDisconnectReleasesAndResumesTheEnvironmentView() throws Exception {
    startEventNode();
    String environmentId = startEnvironmentAndDaemon();
    EnvironmentId environment = EnvironmentId.parse(environmentId);
    ClusterOwnerRoute readyOwner = clusterNodes.route(environment).orElseThrow();
    assertTrue(readyOwner.local(), "READY environment must remain owned by the main context");
    assertEquals(ownerNodeId, readyOwner.nodeInstanceId());

    UUID eventNodeId = eventNodeInstanceId();
    assertNotEquals(ownerNodeId, eventNodeId, "the event carrier must run on a distinct node");
    URI eventOrigin = eventNodeOrigin();
    assertEquals(
        eventOrigin,
        clusterNodes.liveInternalOrigin(eventNodeId).orElseThrow(),
        "the main node must resolve the second node from its live cluster registration");

    UUID sessionId = UUID.randomUUID();
    UUID viewId = UUID.randomUUID();
    UUID firstClaim = UUID.randomUUID();
    EventIdentity firstIdentity;
    long firstEpoch;
    String daemonInstanceId;
    try (MuxWebSocketTestClient events = connectEvents(eventOrigin)) {
      JsonNode connected = JSON.readTree(events.nextText());
      assertEquals("connected", connected.path("type").asText());
      firstIdentity = eventIdentity(connected);
      assertEquals(eventNodeId, firstIdentity.eventNodeId());
      JsonNode intent =
          registerUse(
              events,
              sessionId,
              1,
              "{\"environmentId\":\""
                  + environmentId
                  + "\",\"viewId\":\""
                  + viewId
                  + "\",\"claimId\":\""
                  + firstClaim
                  + "\",\"action\":\"create\",\"directory\":\""
                  + daemon.workspaceDirectory()
                  + "\"}");
      JsonNode opened =
          openView(
              environmentId, viewId, sessionId, firstIdentity, firstClaim, intent, "create", null);
      firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      daemonInstanceId = opened.path("daemonInstanceId").asText();
      assertTrue(firstEpoch > 0);
    }

    awaitReleasedBinding(environmentId, viewId);
    UUID resumedClaim = UUID.randomUUID();
    try (MuxWebSocketTestClient events = connectEvents(eventOrigin)) {
      JsonNode connected = JSON.readTree(events.nextText());
      EventIdentity resumedIdentity = eventIdentity(connected);
      assertEquals(eventNodeId, resumedIdentity.eventNodeId());
      assertNotEquals(
          firstIdentity.connectionId(),
          resumedIdentity.connectionId(),
          "resume must use a new physical connection on the registered event node");
      JsonNode intent =
          registerUse(
              events,
              sessionId,
              1,
              "{\"environmentId\":\""
                  + environmentId
                  + "\",\"viewId\":\""
                  + viewId
                  + "\",\"claimId\":\""
                  + resumedClaim
                  + "\",\"action\":\"resume\",\"expectedDaemonInstanceId\":\""
                  + daemonInstanceId
                  + "\",\"expectedBindingEpoch\":\""
                  + firstEpoch
                  + "\"}");
      JsonNode resumed =
          openView(
              environmentId,
              viewId,
              sessionId,
              resumedIdentity,
              resumedClaim,
              intent,
              "resume",
              daemonInstanceId,
              firstEpoch);
      long resumedEpoch = Long.parseLong(resumed.path("bindingEpoch").asText());
      assertTrue(resumedEpoch > firstEpoch, "resume must allocate a newer binding epoch");

      HttpResponse<String> staleClose =
          send(
              HttpRequest.newBuilder(
                      URI.create(
                          baseUrl()
                              + "/api/ide/environments/"
                              + environmentId
                              + "/views/"
                              + viewId
                              + "/close"))
                  .header("Content-Type", "application/json")
                  .header("Origin", baseUrl())
                  .header("Cookie", adminCookieHeader())
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          "{\"browserSessionId\":\""
                              + sessionId
                              + "\",\"bindingEpoch\":\""
                              + firstEpoch
                              + "\",\"expectedDaemonInstanceId\":\""
                              + daemonInstanceId
                              + "\",\"discard\":false}"))
                  .build());
      assertEquals(409, staleClose.statusCode(), staleClose.body());
    }
  }

  /**
   * An open browser carrier with no client-to-server Mux frames must expire at the server idle
   * limit.
   */
  @Test
  void silentMuxPeerTimesOutAndReleasesItsEnvironmentBinding() throws Exception {
    startEventNode();
    String environmentId = startEnvironmentAndDaemon();
    UUID eventNodeId = eventNodeInstanceId();
    assertNotEquals(ownerNodeId, eventNodeId);

    UUID sessionId = UUID.randomUUID();
    UUID viewId = UUID.randomUUID();
    UUID claimId = UUID.randomUUID();
    URI origin = eventNodeOrigin();
    IdleTimeoutMuxClient events =
        IdleTimeoutMuxClient.connect(
            eventNodeClient,
            URI.create("wss://" + origin.getRawAuthority() + "/ws/client"),
            adminCookieHeader(),
            origin.toString());
    try {
      JsonNode connected = JSON.readTree(events.nextText());
      EventIdentity identity = eventIdentity(connected);
      assertEquals(eventNodeId, identity.eventNodeId());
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
      JsonNode intent = accepted.path("intents").get(0);
      assertNotNull(intent, "the silent peer must have an accepted CREATE intent");
      JsonNode opened =
          openView(environmentId, viewId, sessionId, identity, claimId, intent, "create", null);
      assertTrue(Long.parseLong(opened.path("bindingEpoch").asText()) > 0);

      events.stopOutboundFrames();
      assertTrue(
          events.awaitWebSocketClose(
              MUX_IDLE_TIMEOUT.plusSeconds(15).toMillis(), TimeUnit.MILLISECONDS),
          "the server must close the carrier after its 45-second Mux read-idle timeout");
      long idleMillis = TimeUnit.NANOSECONDS.toMillis(events.elapsedSinceMuteNanos());
      assertTrue(
          idleMillis >= MUX_IDLE_TIMEOUT.minusSeconds(5).toMillis(),
          "the carrier closed before the server-side idle timeout: " + idleMillis + "ms");
      assertTrue(
          idleMillis <= MUX_IDLE_TIMEOUT.plusSeconds(5).toMillis(),
          "the server did not close the carrier near its Mux idle deadline: " + idleMillis + "ms");
      assertEquals(
          events.outboundFramesAtMute(),
          events.outboundFramesSent(),
          "the client must not transmit any Mux frames after the timeout window starts");
      awaitReleasedBinding(environmentId, viewId);
    } finally {
      events.close();
    }
  }

  /** A later real Daemon lease omits a view after its database authorization is removed. */
  @Test
  void ideLeaseOmitsUnauthorizedViewWhileItsSnapshotRemainsOpen() throws Exception {
    String environmentId = startEnvironmentAndDaemon();
    EnvironmentId environment = EnvironmentId.parse(environmentId);
    UUID adminId = WebAccountTestFixture.adminUserId(jdbc);
    var spaceOwner =
        accounts.create(
            "ide-lease-owner-" + UUID.randomUUID().toString().substring(0, 8),
            "ide-lease-integration-test-password",
            StudioRole.USER);
    var space = chatSpaces.create(spaceOwner.id(), "IDE lease " + UUID.randomUUID());
    chatSpaces.putMember(spaceOwner.id(), space.id(), adminId, Role.MEMBER);
    chatSpaceShares.share(adminId, space.id(), AssetKind.ENVIRONMENT, environment.value());
    assertTrue(chatSpaceAccess.canUseEnv(adminId, environment.value(), space.id()));

    UUID browserSessionId = UUID.randomUUID();
    UUID viewId = UUID.randomUUID();
    UUID claimId = UUID.randomUUID();
    LeaseCapture leaseCapture = new LeaseCapture(environment);
    doAnswer(
            invocation -> {
              EnvironmentId leaseEnvironment = invocation.getArgument(0);
              DaemonIdeLease lease = invocation.getArgument(2);
              invocation.callRealMethod();
              leaseCapture.afterSend(leaseEnvironment, lease);
              return null;
            })
        .when(leaseTransport)
        .sendIdeLease(any(), any(), any());

    try {
      try (MuxWebSocketTestClient events = connectEvents()) {
        JsonNode connected = JSON.readTree(events.nextText());
        UUID eventNodeId = UUID.fromString(connected.path("eventNodeId").asText());
        UUID connectionId = UUID.fromString(connected.path("connectionId").asText());
        JsonNode intent =
            registerUse(
                events,
                browserSessionId,
                1,
                "{\"environmentId\":\""
                    + environmentId
                    + "\",\"viewId\":\""
                    + viewId
                    + "\",\"claimId\":\""
                    + claimId
                    + "\",\"action\":\"create\",\"directory\":\""
                    + daemon.workspaceDirectory()
                    + "\"}");
        JsonNode opened =
            openView(
                environmentId,
                viewId,
                browserSessionId,
                new EventIdentity(eventNodeId, connectionId),
                claimId,
                intent,
                "create",
                null,
                null,
                space.id());
        long bindingEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
        registerBoundUse(events, environmentId, browserSessionId, viewId, claimId, bindingEpoch);
        assertTrue(
            browserUse
                .activeBoundProofs(eventNodeId, connectionId, browserSessionId, adminId)
                .isPresent());
        DaemonIdeLease.Binding expectedBinding =
            new DaemonIdeLease.Binding(viewId, browserSessionId, bindingEpoch);
        leaseCapture.expectBinding(expectedBinding);

        DaemonIdeLease initialLease =
            leaseCapture.awaitLeaseContaining(expectedBinding, Duration.ofSeconds(30));
        assertNotNull(
            initialLease,
            "the running Daemon must receive a real IDE_LEASE containing the OPEN view");
        IdeViewSnapshotStore.View openView = currentView(environment, viewId);
        assertEquals(IdeViewState.OPEN, openView.state());
        assertEquals(space.id(), openView.chatSpaceId());
        assertFalse(openView.bindingReleased());

        // Keep the real authorization row update independent of the chat-space notification path.
        assertEquals(
            1,
            jdbc.update(
                "delete from chat_space_member where chat_space_id = ? and user_id = ?",
                space.id(),
                adminId));
        assertFalse(chatSpaceAccess.canUseEnv(adminId, environment.value(), space.id()));
        leaseCapture.gateUnauthorizedLease();

        assertTrue(
            leaseCapture.awaitOmittedLease(Duration.ofSeconds(30)),
            "a later actual IDE_LEASE must omit the unauthorized view before revocation");
        DaemonIdeLease omittedLease = leaseCapture.omittedLease();
        assertNotNull(omittedLease);
        assertTrue(omittedLease.round() > initialLease.round());
        assertFalse(
            leaseCapture.contains(omittedLease, expectedBinding),
            "the wire lease must omit this exact view/session/epoch tuple");
        openView = currentView(environment, viewId);
        assertEquals(
            IdeViewState.OPEN,
            openView.state(),
            "the lease omission must be observed before the gated revocation changes the snapshot");
        assertFalse(openView.bindingReleased());

        leaseCapture.releaseOmittedLease();
        awaitRevokedBinding(environmentId, viewId);
      }
    } finally {
      leaseCapture.releaseOmittedLease();
      leaseCapture.awaitGatedCallback(Duration.ofSeconds(5));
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

  @AfterAll
  static void stopOwnerInternalTlsServer() throws IOException {
    OWNER_INTERNAL_TLS_SERVER.stop(0);
    Files.deleteIfExists(TLS_KEY_STORE);
    Files.deleteIfExists(TLS_TRUST_STORE);
    Files.deleteIfExists(TLS_DIRECTORY);
  }

  @AfterEach
  void stopCrossNodeFixtures() {
    if (eventNodeContext != null) {
      UUID eventNodeId = eventNodeInstanceId();
      eventNodeContext.close();
      jdbc.update("delete from cluster_node where instance_id = ?", eventNodeId);
      eventNodeContext = null;
      eventNodeClient = null;
    }
    if (daemon != null) {
      daemon.close();
      daemon = null;
    }
  }

  private void startEventNode() throws Exception {
    eventNodeContext =
        SpringApplication.run(
            WebTestApplication.class,
            "--spring.datasource.driver-class-name=" + Driver.class.getName(),
            "--spring.datasource.url=" + sharedJdbcUrl(),
            "--spring.datasource.username=" + sharedJdbcUsername(),
            "--spring.datasource.password=" + sharedJdbcPassword(),
            "--spring.flyway.enabled=false",
            "--kk-studio.harness.runtime.workers-enabled=false",
            "--kk-studio.ide.origin=http://127.0.0.1:80",
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--server.ssl.bundle=ide-event-node",
            "--spring.ssl.bundle.jks.ide-event-node.keystore.location=file:" + TLS_KEY_STORE,
            "--spring.ssl.bundle.jks.ide-event-node.keystore.password=" + TLS_PASSWORD,
            "--spring.ssl.bundle.jks.ide-event-node.keystore.type=PKCS12",
            "--spring.ssl.bundle.jks.cross-node-test.truststore.location=file:" + TLS_TRUST_STORE,
            "--spring.ssl.bundle.jks.cross-node-test.truststore.password=" + TLS_PASSWORD,
            "--spring.ssl.bundle.jks.cross-node-test.truststore.type=PKCS12",
            "--kk-studio.cluster.secret=" + CLUSTER_SECRET,
            "--kk-studio.cluster.ssl-bundle=cross-node-test",
            "--kk-studio.cluster.node-lease=30m",
            "--kk-studio.cluster.heartbeat-interval=10m");
    ServletWebServerApplicationContext webContext =
        (ServletWebServerApplicationContext) eventNodeContext;
    int eventPort = webContext.getWebServer().getPort();
    URI origin = URI.create("https://localhost:" + eventPort);
    UUID nodeId = eventNodeInstanceId();
    eventNodeContext
        .getBean(JdbcClusterNodeRegistry.class)
        .registerLocalNode(origin, Duration.ofMinutes(30));
    eventNodeClient =
        HttpClient.newBuilder()
            .sslContext(trustSslContext())
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    assertEquals(origin, eventNodeOrigin());
    assertEquals(nodeId, eventNodeInstanceId());
  }

  private UUID eventNodeInstanceId() {
    return eventNodeContext.getBean("nodeInstanceId", UUID.class);
  }

  private URI eventNodeOrigin() {
    ServletWebServerApplicationContext webContext =
        (ServletWebServerApplicationContext) eventNodeContext;
    return URI.create("https://localhost:" + webContext.getWebServer().getPort());
  }

  private static SSLContext serverSslContext() throws Exception {
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(TLS_KEY_STORE)) {
      keyStore.load(input, TLS_PASSWORD.toCharArray());
    }
    KeyManagerFactory keyManagers =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keyManagers.init(keyStore, TLS_PASSWORD.toCharArray());
    SSLContext sslContext = SSLContext.getInstance("TLS");
    sslContext.init(keyManagers.getKeyManagers(), null, null);
    return sslContext;
  }

  private static SSLContext trustSslContext() throws Exception {
    KeyStore trustStore = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(TLS_TRUST_STORE)) {
      trustStore.load(input, TLS_PASSWORD.toCharArray());
    }
    TrustManagerFactory trustManagers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trustManagers.init(trustStore);
    SSLContext sslContext = SSLContext.getInstance("TLS");
    sslContext.init(null, trustManagers.getTrustManagers(), null);
    return sslContext;
  }

  private static void generateTlsStores() throws Exception {
    keytool(
        "-genkeypair",
        "-alias",
        "event-node",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-dname",
        "CN=localhost,OU=kk-studio-test",
        "-ext",
        "SAN=dns:localhost",
        "-validity",
        "2",
        "-storetype",
        "PKCS12",
        "-keystore",
        TLS_KEY_STORE.toString(),
        "-storepass",
        TLS_PASSWORD,
        "-keypass",
        TLS_PASSWORD);
    Path certificate = TLS_DIRECTORY.resolve("event-node.cer");
    keytool(
        "-exportcert",
        "-alias",
        "event-node",
        "-keystore",
        TLS_KEY_STORE.toString(),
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
        "event-node",
        "-file",
        certificate.toString(),
        "-storetype",
        "PKCS12",
        "-keystore",
        TLS_TRUST_STORE.toString(),
        "-storepass",
        TLS_PASSWORD);
    Files.deleteIfExists(certificate);
    if (Files.getFileStore(TLS_DIRECTORY).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(TLS_KEY_STORE, PosixFilePermissions.fromString("rw-------"));
      Files.setPosixFilePermissions(TLS_TRUST_STORE, PosixFilePermissions.fromString("rw-------"));
    }
  }

  private static void keytool(String... arguments) throws Exception {
    var command = new ArrayList<String>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
    command.addAll(List.of(arguments));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new IllegalStateException("keytool timed out: " + String.join(" ", command));
    }
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (process.exitValue() != 0) {
      throw new IllegalStateException(
          "keytool failed: " + String.join(" ", command) + System.lineSeparator() + output);
    }
  }

  private MuxWebSocketTestClient connectEvents(URI origin) throws Exception {
    return connectEvents(origin, adminCookieHeader());
  }

  private MuxWebSocketTestClient connectEvents(URI origin, String cookie) throws Exception {
    String endpoint = "wss://" + origin.getRawAuthority() + "/ws/client";
    return MuxWebSocketTestClient.connect(
        eventNodeClient, URI.create(endpoint), cookie, origin.toString());
  }

  private static EventIdentity eventIdentity(JsonNode connected) {
    return new EventIdentity(
        UUID.fromString(connected.path("eventNodeId").asText()),
        UUID.fromString(connected.path("connectionId").asText()));
  }

  private void registerBoundUse(
      MuxWebSocketTestClient events,
      String environmentId,
      UUID sessionId,
      UUID viewId,
      UUID claimId,
      long bindingEpoch)
      throws Exception {
    registerBoundUse(events, environmentId, sessionId, viewId, claimId, 2, bindingEpoch);
  }

  private void registerBoundUse(
      MuxWebSocketTestClient events,
      String environmentId,
      UUID sessionId,
      UUID viewId,
      UUID claimId,
      long revision,
      long bindingEpoch)
      throws Exception {
    events.sendText(
        "{\"type\":\"ide-use\",\"browserSessionId\":\""
            + sessionId
            + "\",\"revision\":\""
            + revision
            + "\",\"views\":[{\"environmentId\":\""
            + environmentId
            + "\",\"viewId\":\""
            + viewId
            + "\",\"claimId\":\""
            + claimId
            + "\",\"bindingEpoch\":\""
            + bindingEpoch
            + "\"}]}");
    JsonNode accepted = JSON.readTree(events.nextText());
    while (!"ide-use-accepted".equals(accepted.path("type").asText())) {
      accepted = JSON.readTree(events.nextText());
    }
    assertEquals(Long.toString(revision), accepted.path("revision").asText());
    assertEquals(0, accepted.path("intents").size());
  }

  private JsonNode registerUse(
      MuxWebSocketTestClient events, UUID sessionId, long revision, String view) throws Exception {
    events.sendText(
        "{\"type\":\"ide-use\",\"browserSessionId\":\""
            + sessionId
            + "\",\"revision\":\""
            + revision
            + "\",\"views\":["
            + view
            + "]}");
    JsonNode accepted = JSON.readTree(events.nextText());
    while (!"ide-use-accepted".equals(accepted.path("type").asText())) {
      accepted = JSON.readTree(events.nextText());
    }
    assertEquals(Long.toString(revision), accepted.path("revision").asText());
    JsonNode intent = accepted.path("intents").get(0);
    assertNotNull(intent, "the event node must acknowledge the pending IDE intent");
    return intent;
  }

  private JsonNode openView(
      String environmentId,
      UUID viewId,
      UUID sessionId,
      EventIdentity identity,
      UUID claimId,
      JsonNode intent,
      String action,
      String daemonInstanceId)
      throws Exception {
    return openView(
        environmentId,
        viewId,
        sessionId,
        identity,
        claimId,
        intent,
        action,
        daemonInstanceId,
        null);
  }

  private JsonNode openView(
      String environmentId,
      UUID viewId,
      UUID sessionId,
      EventIdentity identity,
      UUID claimId,
      JsonNode intent,
      String action,
      String daemonInstanceId,
      Long expectedEpoch)
      throws Exception {
    return openView(
        environmentId,
        viewId,
        sessionId,
        identity,
        claimId,
        intent,
        action,
        daemonInstanceId,
        expectedEpoch,
        null);
  }

  private JsonNode openView(
      String environmentId,
      UUID viewId,
      UUID sessionId,
      EventIdentity identity,
      UUID claimId,
      JsonNode intent,
      String action,
      String daemonInstanceId,
      Long expectedEpoch,
      UUID chatSpaceId)
      throws Exception {
    StringBuilder body =
        new StringBuilder(
            "{\"browserSessionId\":\""
                + sessionId
                + "\",\"eventNodeId\":\""
                + identity.eventNodeId()
                + "\",\"connectionId\":\""
                + identity.connectionId()
                + "\",\"claimId\":\""
                + claimId
                + "\",\"intentRevision\":\""
                + intent.path("intentRevision").asText()
                + "\",\"action\":\""
                + action
                + "\"");
    if ("create".equals(action)) {
      body.append(",\"directory\":\"").append(daemon.workspaceDirectory()).append('"');
      if (chatSpaceId != null) {
        body.append(",\"chatSpaceId\":\"").append(chatSpaceId).append('"');
      }
    } else {
      body.append(",\"expectedDaemonInstanceId\":\"")
          .append(daemonInstanceId)
          .append("\",\"expectedBindingEpoch\":\"")
          .append(expectedEpoch)
          .append('"');
    }
    body.append('}');
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(
                    URI.create(
                        baseUrl() + "/api/ide/environments/" + environmentId + "/views/" + viewId))
                .header("Content-Type", "application/json")
                .header("Origin", baseUrl())
                .header("Cookie", adminCookieHeader())
                .PUT(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build());
    assertEquals(200, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private static boolean isResumeReadback() {
    for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
      if (frame.getClassName().equals(IdeViewService.class.getName())
          && frame.getMethodName().equals("readOpenResult")) {
        return true;
      }
    }
    return false;
  }

  private HttpResponse<String> sendOpenView(
      String environmentId,
      UUID viewId,
      UUID sessionId,
      EventIdentity identity,
      UUID claimId,
      JsonNode intent,
      String action,
      String daemonInstanceId,
      long expectedEpoch,
      UUID chatSpaceId)
      throws Exception {
    String body =
        "{\"browserSessionId\":\""
            + sessionId
            + "\",\"eventNodeId\":\""
            + identity.eventNodeId()
            + "\",\"connectionId\":\""
            + identity.connectionId()
            + "\",\"claimId\":\""
            + claimId
            + "\",\"intentRevision\":\""
            + intent.path("intentRevision").asText()
            + "\",\"action\":\""
            + action
            + "\",\"expectedDaemonInstanceId\":\""
            + daemonInstanceId
            + "\",\"expectedBindingEpoch\":\""
            + expectedEpoch
            + "\",\"chatSpaceId\":\""
            + chatSpaceId
            + "\"}";
    return send(
        HttpRequest.newBuilder(
                URI.create(
                    baseUrl() + "/api/ide/environments/" + environmentId + "/views/" + viewId))
            .header("Content-Type", "application/json")
            .header("Origin", baseUrl())
            .header("Cookie", adminCookieHeader())
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build());
  }

  private void assertInventoryBinding(String environmentId, UUID viewId) throws Exception {
    JsonNode inventory = getJson("/api/ide/environments/" + environmentId + "/views");
    for (JsonNode window : inventory) {
      if (window.path("viewId").asText().equals(viewId.toString())) {
        // Inventory exposes no epoch; its owner-side lookup uses the exact accepted snapshot epoch.
        return;
      }
    }
    fail("read-only retry must immediately put the resumed epoch in inventory: " + inventory);
  }

  private HttpResponse<String> sendRecoverView(
      String environmentId,
      UUID viewId,
      UUID sessionId,
      EventIdentity identity,
      UUID claimId,
      JsonNode intent,
      UUID originalClaim,
      EventIdentity originalIdentity,
      String daemonInstanceId,
      long expectedEpoch,
      UUID chatSpaceId,
      String cookie)
      throws Exception {
    String fence =
        ",\"expectedDaemonInstanceId\":\""
            + daemonInstanceId
            + "\""
            + (expectedEpoch <= 0 ? "" : ",\"expectedBindingEpoch\":\"" + expectedEpoch + "\"");
    String body =
        "{\"browserSessionId\":\""
            + sessionId
            + "\",\"eventNodeId\":\""
            + identity.eventNodeId()
            + "\",\"connectionId\":\""
            + identity.connectionId()
            + "\",\"claimId\":\""
            + claimId
            + "\",\"intentRevision\":\""
            + intent.path("intentRevision").asText()
            + "\",\"action\":\"recover\",\"originalClaimId\":\""
            + originalClaim
            + "\",\"originalEventNodeId\":\""
            + originalIdentity.eventNodeId()
            + "\",\"originalConnectionId\":\""
            + originalIdentity.connectionId()
            + "\""
            + fence
            + ",\"chatSpaceId\":\""
            + chatSpaceId
            + "\"}";
    return send(
        HttpRequest.newBuilder(
                URI.create(
                    baseUrl() + "/api/ide/environments/" + environmentId + "/views/" + viewId))
            .header("Content-Type", "application/json")
            .header("Origin", baseUrl())
            .header("Cookie", cookie)
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build());
  }

  private String startEnvironmentAndDaemon() throws Exception {
    OWNER_HTTP_ORIGIN.set(URI.create(baseUrl()));
    // WebPostgresTestSupport has rebuilt the schema after the main context started, so refresh its
    // actual node registration before publishing a READY environment owner route.
    ownerJdbcClusterRegistry.registerLocalNode(OWNER_INTERNAL_ORIGIN, Duration.ofSeconds(45));
    assertEquals(
        OWNER_INTERNAL_ORIGIN,
        clusterNodes.liveInternalOrigin(ownerNodeId).orElseThrow(),
        "the owner node must publish its reachable TLS internal origin");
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
    String configuredRecords = System.getProperty("kk-studio.it.ide.records-dir");
    records =
        configuredRecords == null
            ? Files.createTempDirectory("ide-cross-node-records-")
            : Path.of(configuredRecords).toAbsolutePath().normalize();
    Files.createDirectories(records);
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

  private IdeViewSnapshotStore.View currentView(EnvironmentId environmentId, UUID viewId) {
    DaemonConnectionIdentity owner = daemonServer.connectionIdentity(environmentId).orElseThrow();
    return snapshots.snapshot(owner).flatMap(snapshot -> snapshot.find(viewId)).orElseThrow();
  }

  private record EventIdentity(UUID eventNodeId, UUID connectionId) {}

  private static final class LostResumeReceipt {

    private final CountDownLatch resumeCommitted = new CountDownLatch(1);
    private final AtomicBoolean failReadback = new AtomicBoolean(true);

    private LostResumeReceipt() {}
  }

  private static final class LeaseCapture {

    private final EnvironmentId environmentId;
    private final BlockingQueue<DaemonIdeLease> leases = new LinkedBlockingQueue<>();
    private final AtomicReference<DaemonIdeLease.Binding> expectedBinding = new AtomicReference<>();
    private final AtomicReference<DaemonIdeLease> omittedLease = new AtomicReference<>();
    private final AtomicBoolean holdOmittedLease = new AtomicBoolean();
    private final AtomicBoolean gateEntered = new AtomicBoolean();
    private final CountDownLatch omittedLeaseSent = new CountDownLatch(1);
    private final CountDownLatch releaseGate = new CountDownLatch(1);
    private final CountDownLatch gateFinished = new CountDownLatch(1);

    private LeaseCapture(EnvironmentId environmentId) {
      this.environmentId = environmentId;
    }

    private void expectBinding(DaemonIdeLease.Binding binding) {
      expectedBinding.set(binding);
    }

    private void gateUnauthorizedLease() {
      holdOmittedLease.set(true);
    }

    private void releaseOmittedLease() {
      releaseGate.countDown();
    }

    private void afterSend(EnvironmentId environmentId, DaemonIdeLease lease) {
      if (!this.environmentId.equals(environmentId)) {
        return;
      }
      leases.add(lease);
      if (holdOmittedLease.get()
          && expectedBinding.get() != null
          && lease.bindings().stream().noneMatch(expectedBinding.get()::equals)
          && gateEntered.compareAndSet(false, true)) {
        omittedLease.set(lease);
        omittedLeaseSent.countDown();
        try {
          if (!releaseGate.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("lease omission observation gate timed out");
          }
        } catch (InterruptedException error) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("interrupted at lease omission observation gate", error);
        } finally {
          gateFinished.countDown();
        }
      }
    }

    private DaemonIdeLease awaitLeaseContaining(DaemonIdeLease.Binding binding, Duration timeout)
        throws InterruptedException {
      long deadline = System.nanoTime() + timeout.toNanos();
      while (System.nanoTime() < deadline) {
        long remaining = deadline - System.nanoTime();
        DaemonIdeLease lease =
            leases.poll(
                Math.max(1, Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250))),
                TimeUnit.NANOSECONDS);
        if (lease != null && contains(lease, binding)) {
          return lease;
        }
      }
      return null;
    }

    private boolean awaitOmittedLease(Duration timeout) throws InterruptedException {
      return omittedLeaseSent.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private DaemonIdeLease omittedLease() {
      return omittedLease.get();
    }

    private static boolean contains(DaemonIdeLease lease, DaemonIdeLease.Binding binding) {
      return lease.bindings().contains(binding);
    }

    private boolean awaitGatedCallback(Duration timeout) throws InterruptedException {
      return !gateEntered.get() || gateFinished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  /** Mux test peer whose WebSocket stays open while client-to-server Mux writes are suppressed. */
  private static final class IdleTimeoutMuxClient implements WebSocket.Listener, MuxTransport {

    private static final long IO_TIMEOUT_SECONDS = 10;
    private static final int MAX_EVENT_BYTES = 64 * 1024 * 1024;

    private final BlockingQueue<byte[]> inbound = new LinkedBlockingQueue<>();
    private final CountDownLatch socketClosed = new CountDownLatch(1);
    private final AtomicInteger sentFrames = new AtomicInteger();
    private final Object outboundLock = new Object();
    private final InputStream input = createInputStream();
    private volatile WebSocket socket;
    private volatile IOException terminal;
    private volatile boolean muted;
    private volatile long mutedAtNanos;
    private volatile int framesAtMute;
    private MuxSession mux;
    private MuxStream events;
    private DataInputStream eventInput;

    private static IdleTimeoutMuxClient connect(
        HttpClient httpClient, URI endpoint, String cookie, String origin) throws Exception {
      IdleTimeoutMuxClient client = new IdleTimeoutMuxClient();
      try {
        var builder = httpClient.newWebSocketBuilder().header("Origin", origin);
        if (cookie != null) {
          builder.header("Cookie", cookie);
        }
        client.socket =
            builder.buildAsync(endpoint, client).get(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        client.mux = MuxSession.plaintext(client, true);
        client.mux.awaitReady();
        client.events = client.mux.open("events", 1, new byte[0]);
        client.events.awaitAcknowledgment();
        client.eventInput = new DataInputStream(client.events.input());
        return client;
      } catch (Exception failure) {
        client.close();
        throw failure;
      }
    }

    private String nextText() throws IOException {
      int length = eventInput.readInt();
      if (length < 0 || length > MAX_EVENT_BYTES) {
        throw new IOException(
            "invalid application event length: " + Integer.toUnsignedString(length));
      }
      byte[] payload = new byte[length];
      eventInput.readFully(payload);
      return new String(payload, StandardCharsets.UTF_8);
    }

    private void sendText(String message) throws IOException {
      byte[] payload = message.getBytes(StandardCharsets.UTF_8);
      events
          .output()
          .write(
              ByteBuffer.allocate(Integer.BYTES + payload.length)
                  .putInt(payload.length)
                  .put(payload)
                  .array());
    }

    private void stopOutboundFrames() {
      synchronized (outboundLock) {
        framesAtMute = sentFrames.get();
        mutedAtNanos = System.nanoTime();
        muted = true;
      }
    }

    private boolean awaitWebSocketClose(long timeout, TimeUnit unit) throws InterruptedException {
      return socketClosed.await(timeout, unit);
    }

    private long elapsedSinceMuteNanos() {
      return System.nanoTime() - mutedAtNanos;
    }

    private int outboundFramesAtMute() {
      return framesAtMute;
    }

    private int outboundFramesSent() {
      return sentFrames.get();
    }

    @Override
    public void onOpen(WebSocket webSocket) {
      webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
      byte[] bytes = new byte[data.remaining()];
      data.get(bytes);
      inbound.add(bytes);
      webSocket.request(1);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
      finish(new IOException("unexpected text frame on Mux WebSocket"));
      webSocket.request(1);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
      finish(new EOFException("WebSocket closed: " + statusCode + " " + reason));
      socketClosed.countDown();
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
      finish(error instanceof IOException io ? io : new IOException(error));
      socketClosed.countDown();
    }

    @Override
    public InputStream input() {
      return input;
    }

    @Override
    public OutputStream output() {
      return new OutputStream() {
        private final ByteArrayOutputStream record = new ByteArrayOutputStream();

        @Override
        public void write(int value) {
          record.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
          record.write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
          byte[] bytes = record.toByteArray();
          record.reset();
          if (bytes.length == 0) {
            return;
          }
          synchronized (outboundLock) {
            if (muted) {
              return;
            }
            try {
              socket
                  .sendBinary(ByteBuffer.wrap(bytes), true)
                  .get(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS);
              sentFrames.incrementAndGet();
            } catch (Exception error) {
              throw error instanceof IOException io
                  ? io
                  : new IOException("sending Mux record failed", error);
            }
          }
        }
      };
    }

    @Override
    public void close() {
      WebSocket active = socket;
      if (active != null) {
        active.abort();
      }
      finish(new EOFException("Mux test peer closed"));
    }

    private InputStream createInputStream() {
      return new InputStream() {
        private byte[] current;
        private int offset;

        @Override
        public int read() throws IOException {
          byte[] single = new byte[1];
          return read(single, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(single[0]);
        }

        @Override
        public int read(byte[] bytes, int start, int length) throws IOException {
          if (length == 0) {
            return 0;
          }
          while (current == null || offset == current.length) {
            if (terminal != null && inbound.isEmpty()) {
              return -1;
            }
            try {
              current = inbound.poll(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException error) {
              Thread.currentThread().interrupt();
              throw new IOException("interrupted reading WebSocket", error);
            }
            offset = 0;
            if (current == null) {
              if (terminal != null) {
                return -1;
              }
              continue;
            }
            if (current.length == 0) {
              if (terminal != null) {
                return -1;
              }
              continue;
            }
          }
          int count = Math.min(length, current.length - offset);
          System.arraycopy(current, offset, bytes, start, count);
          offset += count;
          return count;
        }
      };
    }

    private void finish(IOException failure) {
      if (terminal == null) {
        terminal = failure;
        inbound.add(new byte[0]);
      }
    }
  }

  /**
   * TLS-only loopback facade for the main node's internal origin; the app still handles requests.
   */
  private static final class OwnerInternalForwarder implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      try {
        URI ownerOrigin = OWNER_HTTP_ORIGIN.get();
        if (ownerOrigin == null) {
          exchange.sendResponseHeaders(503, -1);
          return;
        }
        URI target = ownerOrigin.resolve(exchange.getRequestURI().toString());
        byte[] requestBody = exchange.getRequestBody().readAllBytes();
        HttpRequest.Builder request = HttpRequest.newBuilder(target);
        exchange
            .getRequestHeaders()
            .forEach(
                (name, values) -> {
                  if (!isHopByHop(name)) {
                    values.forEach(value -> request.header(name, value));
                  }
                });
        String method = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
          request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
          request.method(method, HttpRequest.BodyPublishers.ofByteArray(requestBody));
        }
        HttpResponse<byte[]> response =
            OWNER_FORWARD_CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        Headers responseHeaders = exchange.getResponseHeaders();
        response
            .headers()
            .map()
            .forEach(
                (name, values) -> {
                  if (!isHopByHop(name)) {
                    responseHeaders.put(name, values);
                  }
                });
        byte[] responseBody = response.body();
        exchange.sendResponseHeaders(
            response.statusCode(), responseBody.length == 0 ? -1 : responseBody.length);
        if (responseBody.length > 0) {
          exchange.getResponseBody().write(responseBody);
        }
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted forwarding owner internal request", error);
      } finally {
        exchange.close();
      }
    }

    private static boolean isHopByHop(String name) {
      return name.equalsIgnoreCase("connection")
          || name.equalsIgnoreCase("content-length")
          || name.equalsIgnoreCase("expect")
          || name.equalsIgnoreCase("host")
          || name.equalsIgnoreCase("keep-alive")
          || name.equalsIgnoreCase("proxy-connection")
          || name.equalsIgnoreCase("te")
          || name.equalsIgnoreCase("trailer")
          || name.equalsIgnoreCase("transfer-encoding")
          || name.equalsIgnoreCase("upgrade");
    }
  }
}
