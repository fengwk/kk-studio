package fun.fengwk.kkstudio.web.events;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.daemon.protocol.Architecture;
import fun.fengwk.kkstudio.platform.daemon.protocol.ConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.HostInfo;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.OperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.protocol.Ready;
import fun.fengwk.kkstudio.platform.daemon.protocol.Register;
import fun.fengwk.kkstudio.platform.daemon.protocol.RegisterAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeBody;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.daemon.DaemonWebSocketController;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.environment.DaemonBinary.BoundCard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Browser and Daemon peers drive the production Jetty, account, lease and relay paths. */
class ClientWebSocketRelayPostgresIntegrationTest extends WebPostgresTestSupport {
  private record RegisteredDaemon(MuxSession mux, MuxStream control, UUID instanceId)
      implements AutoCloseable {
    @Override
    public void close() {
      mux.close();
    }
  }

  @LocalServerPort private int port;
  @Autowired private ObjectMapper json;
  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService spaces;
  @Autowired private EnvironmentDaemonServer daemonServer;
  @Autowired private JdbcClient jdbc;
  @Autowired private RelayGrants relayGrants;
  @Autowired private TempRelayAuthorization tempAuthorization;
  @MockitoBean private ThreadWorkspaces threadWorkspaces;

  @Test
  @Timeout(45)
  void browserFileGrantWaitsForDaemonAckAndLogoutRevokesIt() throws Exception {
    String cookie = adminCookieHeader();
    String token = cookie.substring(StudioBrowserSession.COOKIE.length() + 1);
    UUID actor = accounts.authenticate(token).orElseThrow().userId();
    UUID space = spaces.create(actor, "File grant lifecycle").id();
    try (var http = HttpClient.newHttpClient()) {
      BoundCard card = createAndBindEnvironment(http, cookie);
      UUID sessionId = UUID.randomUUID();
      jdbc.sql(
              "insert into harness_session(id, title, created_at) values (:id, 'File grant', current_timestamp)")
          .param("id", sessionId)
          .update();
      jdbc.sql(
              """
          insert into chat_space_session(
              space_id, position, session_id, environment_id, cwd, created_by_user_id)
          values (:space, 0, :session, :environment, '/workspace', :actor)
          """)
          .param("space", space)
          .param("session", sessionId)
          .param("environment", UUID.fromString(card.environmentId()))
          .param("actor", actor)
          .update();
      UUID threadId = seedTarget(sessionId, UUID.fromString(card.environmentId()));
      try (var daemon = registerDaemon(http, card);
          var browser =
              MuxWebSocketTestClient.connect(
                  http, ws(ClientWebSocketHandler.PATH), cookie, origin())) {
        assertEquals("connected", json.readTree(browser.nextText()).path("type").asText());
        var target = relayGrants.requireReadyDaemon(UUID.fromString(card.environmentId()));
        UUID operationId = UUID.randomUUID();
        tempAuthorization.authorizeUpload(
            actor, space, target, "/workspace", sessionId, threadId, null, operationId);
        String requestId = UUID.randomUUID().toString();
        browser.sendText(
            json.writeValueAsString(
                Map.of(
                    "type", "file-grant",
                    "mode", "upload",
                    "requestId", requestId,
                    "chatSpaceId", space.toString(),
                    "publicKey",
                        Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),
                    "environmentId", card.environmentId(),
                    "cwd", "/workspace",
                    "operationId", operationId.toString(),
                    "sessionId", sessionId.toString(),
                    "threadId", threadId.toString())));

        try (var io = Executors.newVirtualThreadPerTaskExecutor()) {
          var controlRead = io.submit(() -> readControlFrame(daemon.control().input()));
          String rejected = browser.pollText(2_000);
          if (rejected != null) {
            var failure = json.readTree(rejected);
            assertTrue(
                failure.path("grant").isObject(),
                () -> "File grant was denied with status " + failure.path("status").asText());
          }
          Envelope update = controlRead.get(5, TimeUnit.SECONDS);
          assertEquals(MessageType.GRANT_UPDATE, update.getMessageType());
          assertGrantDetails(update, card, daemon, operationId);
          acknowledge(daemon, update);
        }

        var result = json.readTree(browser.nextText());
        assertEquals("file-grant-result", result.path("type").asText());
        assertEquals(requestId, result.path("requestId").asText());
        assertEquals(card.environmentId(), result.path("grant").path("environmentId").asText());
        assertEquals(
            daemon.instanceId().toString(), result.path("grant").path("daemonInstanceId").asText());
        assertTrue(
            daemonServer
                    .grantRegistry()
                    .entries(
                        EnvironmentId.parse(card.environmentId()), daemon.instanceId().toString())
                    .size()
                >= 2);

        var logout =
            http.send(
                adminRequest(URI.create(origin() + "/api/auth/logout"))
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(204, logout.statusCode());
        try (var io = Executors.newVirtualThreadPerTaskExecutor()) {
          var controlRead = io.submit(() -> readControlFrame(daemon.control().input()));
          String terminal = browser.pollText(2_000);
          if (terminal != null && terminal.startsWith("{")) {
            var frame = json.readTree(terminal);
            assertEquals("file-grant-result", frame.path("type").asText());
          }
          Envelope revoke = controlRead.get(5, TimeUnit.SECONDS);
          assertEquals(MessageType.GRANT_UPDATE, revoke.getMessageType());
          assertEquals(2, revoke.getGrantUpdate().getRevokedCount());
          acknowledge(daemon, revoke);
        }
        var registry = daemonServer.grantRegistry();
        var environmentId = EnvironmentId.parse(card.environmentId());
        String instanceId = daemon.instanceId().toString();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!registry.entries(environmentId, instanceId).isEmpty()
            && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        assertTrue(registry.entries(environmentId, instanceId).isEmpty());
      }
    }
  }

  @Test
  @Timeout(45)
  void browserFileGrantTimesOutWithoutDaemonAckAndCompensates() throws Exception {
    String cookie = adminCookieHeader();
    String token = cookie.substring(StudioBrowserSession.COOKIE.length() + 1);
    UUID actor = accounts.authenticate(token).orElseThrow().userId();
    UUID space = spaces.create(actor, "File grant ACK timeout").id();
    try (var http = HttpClient.newHttpClient()) {
      BoundCard card = createAndBindEnvironment(http, cookie);
      UUID sessionId = UUID.randomUUID();
      jdbc.sql(
              "insert into harness_session(id, title, created_at) values (:id, 'File grant timeout', current_timestamp)")
          .param("id", sessionId)
          .update();
      jdbc.sql(
              """
          insert into chat_space_session(
              space_id, position, session_id, environment_id, cwd, created_by_user_id)
          values (:space, 0, :session, :environment, '/workspace', :actor)
          """)
          .param("space", space)
          .param("session", sessionId)
          .param("environment", UUID.fromString(card.environmentId()))
          .param("actor", actor)
          .update();
      UUID threadId = seedTarget(sessionId, UUID.fromString(card.environmentId()));
      try (var daemon = registerDaemon(http, card);
          var browser =
              MuxWebSocketTestClient.connect(
                  http, ws(ClientWebSocketHandler.PATH), cookie, origin())) {
        assertEquals("connected", json.readTree(browser.nextText()).path("type").asText());
        var target = relayGrants.requireReadyDaemon(UUID.fromString(card.environmentId()));
        UUID operationId = UUID.randomUUID();
        tempAuthorization.authorizeUpload(
            actor, space, target, "/workspace", sessionId, threadId, null, operationId);
        String requestId = UUID.randomUUID().toString();
        browser.sendText(
            json.writeValueAsString(
                Map.of(
                    "type", "file-grant",
                    "mode", "upload",
                    "requestId", requestId,
                    "chatSpaceId", space.toString(),
                    "publicKey",
                        Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),
                    "environmentId", card.environmentId(),
                    "cwd", "/workspace",
                    "operationId", operationId.toString(),
                    "sessionId", sessionId.toString(),
                    "threadId", threadId.toString())));

        Envelope update = readControlFrame(daemon.control().input());
        assertGrantDetails(update, card, daemon, operationId);
        long started = System.nanoTime();

        String response = browser.pollText(15_000);
        long elapsed = System.nanoTime() - started;
        assertTrue(response != null, "File grant result did not arrive after the ACK timeout");
        assertTrue(
            elapsed >= TimeUnit.SECONDS.toNanos(9) && elapsed < TimeUnit.SECONDS.toNanos(13),
            () ->
                "File grant did not complete within the expected 10-second Daemon ACK timeout: "
                    + TimeUnit.NANOSECONDS.toMillis(elapsed)
                    + " ms");
        var result = json.readTree(response);
        assertEquals("file-grant-result", result.path("type").asText());
        assertEquals(requestId, result.path("requestId").asText());
        assertEquals("DENIED", result.path("status").asText());
        assertTrue(!result.path("grant").isObject(), "Timed-out grant must not be returned");

        Envelope compensation = readControlFrame(daemon.control().input());
        assertEquals(MessageType.GRANT_UPDATE, compensation.getMessageType());
        assertEquals(0, compensation.getGrantUpdate().getGrantsCount());
        assertEquals(2, compensation.getGrantUpdate().getRevokedCount());
        acknowledge(daemon, update);
        acknowledge(daemon, compensation);
        assertTrue(
            daemonServer
                .grantRegistry()
                .entries(EnvironmentId.parse(card.environmentId()), daemon.instanceId().toString())
                .isEmpty(),
            "Timed-out grant entries must be compensated");
      }
    }
  }

  private void assertGrantDetails(
      Envelope update, BoundCard card, RegisteredDaemon daemon, UUID operationId) throws Exception {
    assertEquals(MessageType.GRANT_UPDATE, update.getMessageType());
    Grant fileGrant =
        update.getGrantUpdate().getGrantsList().stream()
            .filter(grant -> grant.getKey().getStreamType().equals("file"))
            .findFirst()
            .orElseThrow();
    assertEquals(operationId.toString(), fileGrant.getKey().getReference());
    var streamGrant = FileStreamGrant.parseFrom(fileGrant.getParams());
    assertEquals("/workspace", streamGrant.getUpload().getCwd());
    assertTrue(
        daemonServer
            .grantRegistry()
            .entries(EnvironmentId.parse(card.environmentId()), daemon.instanceId().toString())
            .isEmpty());
  }

  private static void acknowledge(RegisteredDaemon daemon, Envelope update) throws Exception {
    var ack =
        Envelope.newBuilder()
            .setEnvironmentId(update.getEnvironmentId())
            .setMessageType(MessageType.GRANT_ACK)
            .setGrantAck(GrantAck.newBuilder().setSequence(update.getGrantUpdate().getSequence()))
            .build();
    daemon.control().output().write(ControlProtocolCodec.encodeFrame(ack));
  }

  private BoundCard createAndBindEnvironment(HttpClient http, String cookie) throws Exception {
    var request =
        adminRequest(URI.create(origin() + "/api/platform/environments"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "{\"name\":\"relay-target\",\"daemonConfig\":{}}"))
            .build();
    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(201, response.statusCode(), response.body());
    var card = json.readTree(response.body());
    return DaemonBinary.bind(
        http,
        URI.create(origin()),
        cookie,
        card.path("id").asText(),
        card.path("version").asText());
  }

  private RegisteredDaemon registerDaemon(HttpClient http, BoundCard card) throws Exception {
    String environment = card.environmentId();
    UUID instanceId = UUID.randomUUID();
    byte[] register =
        Register.newBuilder()
            .setEnvironmentId(environment)
            .setDaemonInstanceId(instanceId.toString())
            .setToken(card.token())
            .setProtocolVersion(ControlProtocolCodec.PROTOCOL_VERSION)
            .build()
            .toByteArray();
    MuxSession daemon =
        MuxWebSocketTestClient.connectNoise(
            http,
            ws(DaemonWebSocketController.PATH + "?environmentId=" + environment),
            KeyPairGenerator.getInstance("X25519").generateKeyPair().getPrivate(),
            Base64.getDecoder().decode(card.studioPublicKey()),
            register);
    try {
      UUID.fromString(RegisterAck.parseFrom(daemon.awaitReady()).getRouteGeneration());
      MuxStream control = daemon.open("control", 0, new byte[0]);
      assertEquals(0, control.awaitAcknowledgment().length);
      assertEquals(MessageType.SETTINGS, readControlFrame(control.input()).getMessageType());
      Envelope config = readControlFrame(control.input());
      assertEquals(MessageType.ENVIRONMENT_CONFIG, config.getMessageType());
      control.output().write(ControlProtocolCodec.encodeFrame(ready(environment, config)));
      EnvironmentId id = EnvironmentId.parse(environment);
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (!daemonServer.connectionIdentity(id).isPresent() && System.nanoTime() < until) {
        Thread.sleep(20);
      }
      assertTrue(daemonServer.connectionIdentity(id).isPresent(), "Daemon READY was not accepted");
      return new RegisteredDaemon(daemon, control, instanceId);
    } catch (Exception | AssertionError failure) {
      daemon.close();
      throw failure;
    }
  }

  private static Envelope ready(String environment, Envelope config) {
    String version = "1.2.3";
    return Envelope.newBuilder()
        .setEnvironmentId(environment)
        .setMessageType(MessageType.READY)
        .setReady(
            Ready.newBuilder()
                .setDaemonVersion(version)
                .setHostInfo(
                    HostInfo.newBuilder()
                        .setOperatingSystem(OperatingSystem.LINUX)
                        .setArchitecture(Architecture.AMD64)
                        .setTimeZone("UTC")
                        .setUserName("daemon")
                        .setHomeDirectory("/opt/daemon-home")
                        .setTempDirectory("/tmp"))
                .setRuntimeStatus(
                    RuntimeSnapshot.newBuilder()
                        .setRevision(1)
                        .setStatus(
                            RuntimeBody.newBuilder()
                                .setDaemonVersion(version)
                                .setConfiguration(
                                    ConfigurationStatus.newBuilder()
                                        .setAppliedVersion(
                                            config.getEnvironmentConfig().getVersion())))))
        .build();
  }

  private UUID seedTarget(UUID sessionId, UUID environmentId) {
    UUID entryId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    jdbc.sql(
            "insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count) values (:id,:session,null,'ROOT','{}',0,0)")
        .param("id", entryId)
        .param("session", sessionId)
        .update();
    jdbc.sql(
            "insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,root_thread_id,kind,execution_control,next_command_sequence,version) values (:id,:session,null,:head,:hash,'target',:id,'USER','RUNNABLE',1,0)")
        .param("id", threadId)
        .param("session", sessionId)
        .param("head", entryId)
        .param("hash", "a".repeat(64))
        .update();
    when(threadWorkspaces.find(threadId))
        .thenReturn(
            Optional.of(
                new Directory(sessionId, environmentId, WorkspaceMode.EXISTING, "/workspace")));
    return threadId;
  }

  private URI ws(String path) {
    return URI.create("ws://127.0.0.1:" + port + path);
  }

  private String origin() {
    return "http://127.0.0.1:" + port;
  }
}
