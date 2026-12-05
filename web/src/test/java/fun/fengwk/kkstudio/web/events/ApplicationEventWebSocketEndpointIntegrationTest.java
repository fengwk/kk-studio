package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * {@code /ws/client} 的真实端到端覆盖（RANDOM_PORT + testcontainers PG）：真实 Jetty 握手、Mux events 流、
 * 应用事件、资源错误、合法订阅 ack，以及多条事件共享同一流的顺序。
 */
class ApplicationEventWebSocketEndpointIntegrationTest extends WebPostgresTestSupport {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  @LocalServerPort private int port;
  private UUID adminId;

  @Autowired private IdeBrowserUseRegistry browserUseRegistry;
  @Autowired private IdeBrowserUseClient browserUseClient;
  @Autowired private StudioAccountService accounts;
  @Autowired private JdbcClient jdbc;

  @BeforeEach
  void resolveAdminId() {
    adminId =
        jdbc.sql("select id from studio_user where username = :username")
            .param("username", WebAccountTestFixture.ADMIN_USERNAME)
            .query(UUID.class)
            .single();
  }

  @Test
  void invalidApplicationFrameSendsErrorAndFinOnEventsStream() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    socket.sendText("{\"op\":\"subscribe\"}", true).get(10, TimeUnit.SECONDS);

    assertEquals(
        "{\"type\":\"error\",\"code\":\"INVALID_FRAME\",\"message\":\"invalid frame: frame.type must be a string\"}",
        collector.nextText());
    assertTrue(collector.awaitEventsEnd(), "invalid event frame must close the events stream");
    MuxException rejection =
        assertThrows(
            MuxException.class, () -> socket.openStream("unsupported").awaitAcknowledgment());
    assertEquals(MuxException.UNSUPPORTED_STREAM_TYPE, rejection.code());
  }

  @Test
  void retiredWorkspaceResourceKindsAreRejected() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"workspaces\",\"id\":\"11111111-1111-1111-1111-111111111111\"}}",
            true)
        .get(10, TimeUnit.SECONDS);

    JsonNode error = MAPPER.readTree(collector.nextText());
    assertEquals("error", error.path("type").asText());
    assertEquals("INVALID_FRAME", error.path("code").asText());
    assertTrue(collector.awaitEventsEnd(), "invalid event frame must close the events stream");

    FrameCollector missingIdCollector = new FrameCollector();
    MuxWebSocketTestClient missingIdSocket = connect(missingIdCollector);
    assertConnected(missingIdCollector);
    missingIdSocket
        .sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"workspace\"}}", true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "INVALID_FRAME", MAPPER.readTree(missingIdCollector.nextText()).path("code").asText());
    assertTrue(missingIdCollector.awaitEventsEnd());
  }

  @Test
  void unsupportedStreamTypeIsRejectedWithoutAffectingEvents() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient client = connect(collector);
    assertConnected(collector);

    MuxException rejection =
        assertThrows(
            MuxException.class, () -> client.openStream("unsupported").awaitAcknowledgment());
    assertEquals(MuxException.UNSUPPORTED_STREAM_TYPE, rejection.code());

    client.sendText(
        "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\"00000000-0000-0000-0000-000000000999\"}}");
    assertEquals("RESOURCE_NOT_FOUND", MAPPER.readTree(collector.nextText()).path("code").asText());
  }

  @Test
  void malformedApplicationLengthClosesOnlyEventsStream() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient client = connect(collector);
    assertConnected(collector);

    client.sendRawEventBytes(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
    assertTrue(collector.awaitEventsEnd(), "invalid u32 length must terminate the events stream");
    MuxException rejection =
        assertThrows(
            MuxException.class, () -> client.openStream("unsupported").awaitAcknowledgment());
    assertEquals(MuxException.UNSUPPORTED_STREAM_TYPE, rejection.code());
  }

  @Test
  void ideUseOverRealJettyRegistersIntentAndDisconnectRevokesUsage() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    ConnectionIdentity identity = assertConnected(collector);
    UUID browserSessionId = UUID.fromString("44444444-4444-4444-4444-444444444444");
    UUID environmentId = UUID.fromString("33333333-3333-3333-3333-333333333333");
    UUID viewId = UUID.fromString("55555555-5555-5555-5555-555555555555");
    UUID claimId = UUID.fromString("66666666-6666-6666-6666-666666666666");

    socket
        .sendText(ideUseFrame(browserSessionId, environmentId, viewId, claimId), true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", collector.nextText());
    assertTrue(
        browserUseRegistry
            .findExactIntent(
                identity, browserSessionId, EnvironmentId.of(environmentId), viewId, claimId)
            .isPresent());
    assertEquals(
        9L,
        browserUseRegistry
            .activeBoundProofs(identity, browserSessionId)
            .orElseThrow()
            .views()
            .getFirst()
            .bindingEpoch());

    // 同 revision 不同内容被拒绝，但连接保持可用。
    socket
        .sendText(ideUseFrame(browserSessionId, environmentId, viewId, UUID.randomUUID()), true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"error\",\"code\":\"IDE_USE_REJECTED\",\"message\":\"ide-use revision must increase and keep identical content for the same revision\"}",
        collector.nextText());

    // 通过真实 WS 接受 pending 后，本节点 client 使用同一登记一次消费许可。
    String pending =
        ideUseFrame(browserSessionId, environmentId, viewId, claimId)
            .replace("\"revision\":\"1\"", "\"revision\":\"2\"")
            .replace("\"bindingEpoch\":\"9\"", "\"action\":\"create\"");
    socket.sendText(pending, true).get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"2\",\"intents\":["
            + "{\"viewId\":\""
            + viewId
            + "\",\"claimId\":\""
            + claimId
            + "\",\"intentRevision\":\"2\"}]}",
        collector.nextText());
    UUID daemon = UUID.randomUUID();
    var request =
        new IdeOpenAdmission.Request(
            identity,
            adminId,
            browserSessionId,
            EnvironmentId.of(environmentId),
            viewId,
            claimId,
            2,
            new IdeOpenIntent.Create(null),
            daemon);
    assertEquals(
        new IdeOpenAdmission.Result(IdeOpenAdmission.Decision.FIRST, daemon),
        browserUseClient.claimOpenIntent(request));
    assertEquals(
        new IdeOpenAdmission.Result(IdeOpenAdmission.Decision.REPLAY, daemon),
        browserUseClient.claimOpenIntent(request));

    socket.abort();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (browserUseRegistry.usage(identity).isPresent() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertFalse(browserUseRegistry.usage(identity).isPresent());
    assertEquals(
        "STALE_BINDING",
        assertThrows(DomainException.class, () -> browserUseClient.claimOpenIntent(request))
            .reason());
  }

  @Test
  void ideUseAfterHttpLogoutIsRejectedAndRevokesExistingProof() throws Exception {
    HttpClient http = HttpClient.newHttpClient();
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    ConnectionIdentity identity = assertConnected(collector);
    UUID browserSessionId = UUID.fromString("44444444-4444-4444-4444-444444444444");
    UUID environmentId = UUID.fromString("33333333-3333-3333-3333-333333333333");
    UUID viewId = UUID.fromString("55555555-5555-5555-5555-555555555555");
    UUID claimId = UUID.fromString("66666666-6666-6666-6666-666666666666");

    socket
        .sendText(ideUseFrame(browserSessionId, environmentId, viewId, claimId), true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", collector.nextText());
    assertTrue(browserUseRegistry.activeBoundProofs(identity, browserSessionId).isPresent());

    HttpResponse<String> logout =
        http.send(
            adminRequest(uri("/api/auth/logout"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(204, logout.statusCode(), logout.body());

    // 下一次使用证明更新立即触发登录复核，无需等待心跳。
    socket
        .sendText(ideUseFrame(browserSessionId, environmentId, viewId, claimId), true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"error\",\"code\":\"NOT_AUTHENTICATED\",\"message\":\"Login required\"}",
        collector.nextText());
    assertTrue(collector.awaitEventsEnd());
    assertFalse(browserUseRegistry.usage(identity).isPresent());
  }

  @Test
  void ideUseAcceptsTheMaximumViewListOverRealJetty() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    String browserSessionId = UUID.randomUUID().toString();
    String environmentId = UUID.randomUUID().toString();
    String claimId = UUID.randomUUID().toString();
    StringBuilder views = new StringBuilder();
    for (int i = 0; i < 64; i++) {
      if (i > 0) {
        views.append(',');
      }
      views
          .append("{\"environmentId\":\"")
          .append(environmentId)
          .append("\",\"viewId\":\"")
          .append(new UUID(0L, i + 1))
          .append("\",\"claimId\":\"")
          .append(claimId)
          .append("\",\"bindingEpoch\":\"")
          .append(Long.MAX_VALUE)
          .append("\"}");
    }
    String frame =
        "{\"type\":\"ide-use\",\"browserSessionId\":\""
            + browserSessionId
            + "\",\"revision\":\"1\",\"views\":["
            + views
            + "]}";
    assertTrue(frame.length() > 8192, "the maximum list must exercise the default text limit");

    socket.sendText(frame, true).get(10, TimeUnit.SECONDS);

    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", collector.nextText());
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  @Test
  void subscribeUnknownThreadSendsResourceErrorAndKeepsConnectionOpen() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    String unknown = "00000000-0000-0000-0000-000000000999";
    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + unknown
                + "\"}}",
            true)
        .get(10, TimeUnit.SECONDS);

    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not found\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + unknown
            + "\"}}",
        collector.nextText());

    // 连接保持：第二个未知资源仍走资源级 error，而不是被关闭。
    String another = "00000000-0000-0000-0000-000000000998";
    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + another
                + "\"}}",
            true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not found\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + another
            + "\"}}",
        collector.nextText());

    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  @Test
  void applicationEventsRemainOrderedWithinTheMuxStream() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    // Multiple application messages stay ordered on the Mux events stream.
    for (int i = 1; i <= 16; i++) {
      String unknown = new UUID(0L, i).toString();
      socket
          .sendText(
              "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                  + unknown
                  + "\"}}",
              true)
          .get(10, TimeUnit.SECONDS);
    }

    for (int i = 1; i <= 16; i++) {
      String unknown = new UUID(0L, i).toString();
      assertEquals(
          "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not found\",\"resource\":{\"kind\":\"thread\",\"id\":\""
              + unknown
              + "\"}}",
          collector.nextText());
    }
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  private ConnectionIdentity assertConnected(FrameCollector collector) throws Exception {
    JsonNode connected = MAPPER.readTree(collector.nextText());
    assertFalse(connected.has("version"));
    assertEquals("connected", connected.path("type").asText());
    String eventNodeId = connected.path("eventNodeId").asText();
    String connectionId = connected.path("connectionId").asText();
    assertEquals(eventNodeId, UUID.fromString(eventNodeId).toString());
    assertEquals(connectionId, UUID.fromString(connectionId).toString());
    // 真实端到端握手必须声明服务端 heartbeat 间隔，前端失联预算依赖它。
    assertTrue(
        connected.path("heartbeatIntervalMillis").asLong() > 0,
        "connected frame must declare a positive heartbeatIntervalMillis");
    return ConnectionIdentity.parse(eventNodeId, connectionId);
  }

  private static String ideUseFrame(
      UUID browserSessionId, UUID environmentId, UUID viewId, UUID claimId) {
    return """
        {"type":"ide-use","browserSessionId":"%s","revision":"1","views":[
          {"environmentId":"%s","viewId":"%s","claimId":"%s","bindingEpoch":"9"}]}
        """
        .formatted(browserSessionId, environmentId, viewId, claimId);
  }

  private URI uri(String path) {
    return URI.create("http://localhost:" + port + path);
  }

  private String origin() {
    return "http://localhost:" + port;
  }

  private MuxWebSocketTestClient connect(FrameCollector collector) throws Exception {
    String cookie = adminCookieHeader();
    return connect(collector, cookie.substring(cookie.indexOf('=') + 1));
  }

  private MuxWebSocketTestClient connect(FrameCollector collector, String token) throws Exception {
    return connect(
        HttpClient.newHttpClient(), collector, StudioBrowserSession.COOKIE + "=" + token);
  }

  private MuxWebSocketTestClient connect(HttpClient http, FrameCollector collector, String cookie)
      throws Exception {
    MuxWebSocketTestClient client =
        MuxWebSocketTestClient.connect(
            http,
            URI.create("ws://localhost:" + port + ClientWebSocketHandler.PATH),
            cookie,
            origin());
    collector.attach(client);
    return client;
  }

  private static final class FrameCollector {

    private MuxWebSocketTestClient client;

    private void attach(MuxWebSocketTestClient client) {
      this.client = client;
    }

    private String pollText(long timeoutMillis) throws InterruptedException {
      return client.pollText(timeoutMillis);
    }

    private String nextText() throws Exception {
      return client.nextText();
    }

    private boolean awaitEventsEnd() throws InterruptedException {
      return client.awaitEventsEnd(10, TimeUnit.SECONDS);
    }
  }
}
