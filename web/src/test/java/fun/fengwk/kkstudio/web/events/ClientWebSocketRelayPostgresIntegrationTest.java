package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.daemon.protocol.Architecture;
import fun.fengwk.kkstudio.platform.daemon.protocol.ConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.HostInfo;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.OperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.protocol.Ready;
import fun.fengwk.kkstudio.platform.daemon.protocol.Register;
import fun.fengwk.kkstudio.platform.daemon.protocol.RegisterAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeBody;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.daemon.DaemonWebSocketController;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.environment.DaemonBinary.BoundCard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Browser and Daemon peers drive the production Jetty, account, lease and relay paths. */
class ClientWebSocketRelayPostgresIntegrationTest extends WebPostgresTestSupport {
  private enum SessionEnd {
    LOGOUT,
    EXPIRY
  }

  @LocalServerPort private int port;
  @Autowired private ObjectMapper json;
  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService spaces;
  @Autowired private EnvironmentDaemonServer daemonServer;
  @Autowired private JdbcClient jdbc;

  @ParameterizedTest
  @EnumSource(SessionEnd.class)
  @Timeout(45)
  void loginInvalidationClosesBrowserAndBothRelayHalves(SessionEnd end) throws Exception {
    String cookie = adminCookieHeader();
    String token = cookie.substring(StudioBrowserSession.COOKIE.length() + 1);
    UUID actor = accounts.authenticate(token).orElseThrow().userId();
    UUID space = spaces.create(actor, "Relay login lifecycle").id();
    try (var http = HttpClient.newHttpClient();
        var io = Executors.newVirtualThreadPerTaskExecutor()) {
      BoundCard card = createAndBindEnvironment(http, cookie);
      try (var daemon = registerDaemon(http, card);
          var browser =
              MuxWebSocketTestClient.connect(
                  http, ws(ClientWebSocketHandler.PATH), cookie, origin())) {
        assertEquals("connected", json.readTree(browser.nextText()).path("type").asText());
        String ticketRef = requestUploadTicket(browser, space, card.environmentId());
        var source =
            browser.openStream(
                "relay",
                json.writeValueAsBytes(
                    Map.of("ticketRef", ticketRef, "targetEnvironmentId", card.environmentId())));
        var target = daemon.accept();
        assertEquals("relay", target.name());
        assertEquals(ticketRef, json.readTree(target.parameters()).path("ticketRef").asText());
        target.acknowledge(new byte[0]);
        assertEquals(0, source.awaitAcknowledgment().length);
        exchangeBytes(io, source, target, 41);
        exchangeBytes(io, target, source, 42);

        var sourceEnd = io.submit(() -> source.input().read());
        var targetEnd = io.submit(() -> target.input().read());
        if (end == SessionEnd.LOGOUT) {
          var response =
              http.send(
                  adminRequest(URI.create(origin() + "/api/auth/logout"))
                      .timeout(Duration.ofSeconds(10))
                      .POST(HttpRequest.BodyPublishers.noBody())
                      .build(),
                  HttpResponse.BodyHandlers.discarding());
          assertEquals(204, response.statusCode());
          // Exercise detection by another stream while the relay is still open.
          browser.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}");
        } else {
          byte[] hash =
              MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
          assertEquals(
              1,
              jdbc.sql(
                      "update login_session set expires_at = statement_timestamp() where token_hash = :hash")
                  .param("hash", hash)
                  .update());
          // No events traffic: the relay's own periodic authentication must notice expiry.
        }

        var targetFailure =
            assertThrows(ExecutionException.class, () -> targetEnd.get(18, TimeUnit.SECONDS));
        assertEquals(
            MuxException.CANCEL,
            assertInstanceOf(MuxException.class, targetFailure.getCause()).code());
        var sourceFailure =
            assertThrows(ExecutionException.class, () -> sourceEnd.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, sourceFailure.getCause());
        assertEquals(
            new MuxWebSocketTestClient.SocketClose(4001, "NOT_AUTHENTICATED"),
            browser.awaitSocketClose(5, TimeUnit.SECONDS));
        assertTrue(browser.awaitEventsEnd(5, TimeUnit.SECONDS));
        assertTrue(
            daemonServer.isReady(EnvironmentId.parse(card.environmentId())),
            "close the Daemon relay, not its carrier or its READY route");
      }
    }
  }

  private static void exchangeBytes(ExecutorService io, MuxStream from, MuxStream to, int value)
      throws Exception {
    from.output().write(value);
    assertEquals(value, io.submit(() -> to.input().read()).get(5, TimeUnit.SECONDS));
  }

  private String requestUploadTicket(MuxWebSocketTestClient browser, UUID space, String environment)
      throws Exception {
    String key =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                MuxSession.noisePublicKey(
                    KeyPairGenerator.getInstance("X25519").generateKeyPair().getPrivate()));
    String requestId = UUID.randomUUID().toString();
    browser.sendText(
        json.writeValueAsString(
            Map.of(
                "type",
                "relay-ticket",
                "mode",
                "upload",
                "requestId",
                requestId,
                "chatSpaceId",
                space.toString(),
                "publicKey",
                key,
                "environmentId",
                environment,
                "cwd",
                "/workspace",
                "operationId",
                UUID.randomUUID().toString(),
                "createKey",
                UUID.randomUUID().toString())));
    var reply = json.readTree(browser.nextText());
    assertEquals("relay-ticket-result", reply.path("type").asText());
    assertEquals(requestId, reply.path("requestId").asText());
    assertTrue(
        reply.path("issued").hasNonNull("ticketRef"),
        () -> "Ticket status: " + reply.path("status").asText());
    return reply.path("issued").path("ticketRef").asText();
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

  private MuxSession registerDaemon(HttpClient http, BoundCard card) throws Exception {
    String environment = card.environmentId();
    byte[] register =
        Register.newBuilder()
            .setEnvironmentId(environment)
            .setDaemonInstanceId(UUID.randomUUID().toString())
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
      assertEquals(
          MessageType.SETTINGS, ControlProtocolCodec.readFrame(control.input()).getMessageType());
      Envelope config = ControlProtocolCodec.readFrame(control.input());
      assertEquals(MessageType.ENVIRONMENT_CONFIG, config.getMessageType());
      control.output().write(ControlProtocolCodec.encodeFrame(ready(environment, config)));
      EnvironmentId id = EnvironmentId.parse(environment);
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (!daemonServer.isReady(id) && System.nanoTime() < until) {
        Thread.sleep(20);
      }
      assertTrue(daemonServer.isReady(id), "Daemon READY was not accepted");
      return daemon;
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

  private URI ws(String path) {
    return URI.create("ws://127.0.0.1:" + port + path);
  }

  private String origin() {
    return "http://127.0.0.1:" + port;
  }
}
