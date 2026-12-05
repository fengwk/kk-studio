package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.RenameThreadCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationChannel;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
  @Autowired private HarnessRuntime runtime;
  @Autowired private ChatSpaceService chatSpaces;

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
  void rejectsGlobalResourceIdMissingScopedIdAndUnknownKind() throws Exception {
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

    FrameCollector unknownCollector = new FrameCollector();
    MuxWebSocketTestClient unknownSocket = connect(unknownCollector);
    assertConnected(unknownCollector);
    unknownSocket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"unknown-kind\",\"id\":\"11111111-1111-1111-1111-111111111111\"}}",
            true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "INVALID_FRAME", MAPPER.readTree(unknownCollector.nextText()).path("code").asText());
    assertTrue(unknownCollector.awaitEventsEnd());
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
  void workspacesChangesAreSelfOnlyAndDoNotExposeWorkspaceIdentity() throws Exception {
    accounts.create("ws-events-other", "StrongPass123!", StudioRole.USER);
    String otherToken = accounts.login("ws-events-other", "StrongPass123!").token();

    FrameCollector ownerCollector = new FrameCollector();
    MuxWebSocketTestClient ownerSocket = connect(ownerCollector);
    assertConnected(ownerCollector);
    ownerSocket.sendText(workspacesSubscribeFrame(), true).get(10, TimeUnit.SECONDS);
    assertEquals(workspacesSubscribedFrame(), ownerCollector.nextText());

    FrameCollector secondTabCollector = new FrameCollector();
    MuxWebSocketTestClient secondTabSocket = connect(secondTabCollector);
    assertConnected(secondTabCollector);
    secondTabSocket.sendText(workspacesSubscribeFrame(), true).get(10, TimeUnit.SECONDS);
    assertEquals(workspacesSubscribedFrame(), secondTabCollector.nextText());

    FrameCollector otherCollector = new FrameCollector();
    MuxWebSocketTestClient otherSocket = connect(otherCollector, otherToken);
    assertConnected(otherCollector);
    otherSocket.sendText(workspacesSubscribeFrame(), true).get(10, TimeUnit.SECONDS);
    assertEquals(workspacesSubscribedFrame(), otherCollector.nextText());

    HttpClient http = HttpClient.newHttpClient();
    String title = "private-space-title-" + UUID.randomUUID();
    String spaceId = createUnassignedSpace(http, title);
    assertNull(ownerCollector.pollText(500), "zero-member creation does not change a member list");
    assignWorkspace(http, spaceId);
    assertEquals(workspacesChangedFrame(), ownerCollector.nextText());
    patchSpace(http, spaceId, 0, "renamed-space-" + UUID.randomUUID(), null);
    assertEquals(workspacesChangedFrame(), ownerCollector.nextText());
    createSpace(http, "active-space-" + UUID.randomUUID());
    assertEquals(workspacesChangedFrame(), ownerCollector.nextText());
    patchSpace(http, spaceId, 1, null, true);
    assertEquals(workspacesChangedFrame(), ownerCollector.nextText());
    // Both connections for the authenticated owner receive all four commits, but the
    // other user sees no hint, including no space identity or change timing.
    for (int i = 0; i < 4; i++) {
      assertEquals(workspacesChangedFrame(), secondTabCollector.nextText());
    }
    assertNull(otherCollector.pollText(500));

    ownerSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
    secondTabSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
    otherSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  @Test
  void removingMembershipRevokesOnlyThatWorkspaceAndRefreshesMemberList(@TempDir Path nodeDirectory)
      throws Exception {
    try (HttpClient http = HttpClient.newHttpClient()) {
      String removedWorkspaceId = createSpace(http, "removed-" + UUID.randomUUID());
      String retainedWorkspaceId = createSpace(http, "retained-" + UUID.randomUUID());
      String removedThreadId = createThread(http, removedWorkspaceId, "shared resource");
      String retainedThreadId = createThread(http, retainedWorkspaceId, "retained resource");
      String memberName = "ws-retained-member";
      UUID memberId = accounts.create(memberName, "StrongPass123!", StudioRole.USER).id();
      assignWorkspace(http, removedWorkspaceId, memberId);
      String memberToken = accounts.login(memberName, "StrongPass123!").token();

      // Only B handles the removal; A can learn about it only through the shared PostgreSQL LISTEN.
      try (ConfigurableApplicationContext nodeB = startSecondNode(nodeDirectory)) {
        int nodeBPort =
            nodeB.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        assertNotEquals(port, nodeBPort);
        FrameCollector collector = new FrameCollector();
        MuxWebSocketTestClient socket = connect(http, collector, adminCookieHeader());
        FrameCollector memberCollector = new FrameCollector();
        MuxWebSocketTestClient memberSocket = null;
        try {
          memberSocket =
              connect(http, memberCollector, StudioBrowserSession.COOKIE + "=" + memberToken);
          var nodeAIdentity = assertConnected(collector);
          assertNotEquals(nodeAIdentity.eventNodeId(), nodeB.getBean("nodeInstanceId", UUID.class));
          assertEquals(nodeAIdentity.eventNodeId(), assertConnected(memberCollector).eventNodeId());
          socket
              .sendText(workspaceSubscribeFrame(removedWorkspaceId), true)
              .get(10, TimeUnit.SECONDS);
          assertEquals(workspaceSubscribedFrame(removedWorkspaceId), collector.nextText());
          socket
              .sendText(workspaceSubscribeFrame(retainedWorkspaceId), true)
              .get(10, TimeUnit.SECONDS);
          assertEquals(workspaceSubscribedFrame(retainedWorkspaceId), collector.nextText());
          socket.sendText(workspacesSubscribeFrame(), true).get(10, TimeUnit.SECONDS);
          assertEquals(workspacesSubscribedFrame(), collector.nextText());
          memberSocket
              .sendText(workspaceSubscribeFrame(removedWorkspaceId), true)
              .get(10, TimeUnit.SECONDS);
          assertEquals(workspaceSubscribedFrame(removedWorkspaceId), memberCollector.nextText());
          notifyThreadSnapshot(removedThreadId);
          assertWorkspaceThread(collector, removedWorkspaceId, removedThreadId);
          assertWorkspaceThread(memberCollector, removedWorkspaceId, removedThreadId);

          URI removal =
              URI.create(
                  "http://127.0.0.1:"
                      + nodeBPort
                      + "/api/admin/workspaces/"
                      + removedWorkspaceId
                      + "/members/"
                      + adminId);
          HttpResponse<String> removed =
              http.send(
                  adminRequest(removal).timeout(Duration.ofSeconds(10)).DELETE().build(),
                  HttpResponse.BodyHandlers.ofString());
          assertEquals(204, removed.statusCode(), removed.body());
          // No resource signal is sent before these frames: an error here proves A processed B's
          // notification.
          assertEquals(
              MAPPER.readTree(
                  """
              {"type":"error","code":"RESOURCE_NOT_FOUND","message":"Resource not found","resource":{"kind":"workspace","id":"%s"}}
              """
                      .formatted(removedWorkspaceId)),
              MAPPER.readTree(collector.nextText()));
          assertEquals(workspacesChangedFrame(), collector.nextText());
          assertEquals(
              404,
              http.send(
                      adminRequest(uri("/api/workspaces/" + removedWorkspaceId + "/tree"))
                          .timeout(Duration.ofSeconds(10))
                          .GET()
                          .build(),
                      HttpResponse.BodyHandlers.ofString())
                  .statusCode());
          assertEquals(
              200,
              http.send(
                      adminRequest(uri("/api/workspaces/" + retainedWorkspaceId + "/tree"))
                          .timeout(Duration.ofSeconds(10))
                          .GET()
                          .build(),
                      HttpResponse.BodyHandlers.ofString())
                  .statusCode());

          // The publisher processes both hints in order. Each socket gets only its still-visible
          // body.
          notifyThreadSnapshot(removedThreadId);
          notifyThreadSnapshot(retainedThreadId);
          assertWorkspaceThread(memberCollector, removedWorkspaceId, removedThreadId);
          assertWorkspaceThread(collector, retainedWorkspaceId, retainedThreadId);
        } finally {
          if (memberSocket != null) {
            memberSocket.abort();
          }
          socket.abort();
        }
      }
    }
  }

  private static ConfigurableApplicationContext startSecondNode(Path nodeDirectory) {
    return new SpringApplicationBuilder(WebTestApplication.class)
        .registerShutdownHook(false)
        .run(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=" + sharedJdbcUrl(),
            "--spring.datasource.username=" + sharedJdbcUsername(),
            "--spring.datasource.password=" + sharedJdbcPassword(),
            "--spring.flyway.enabled=false",
            "--kk-studio.harness.runtime.workers-enabled=false",
            "--kk-studio.harness.runtime.exit-confirmation-directory="
                + nodeDirectory.resolve("execution-exits"),
            "--kk-studio.plugins.resource.temp-directory=" + nodeDirectory,
            "--management.tracing.export.otlp.enabled=false");
  }

  private static void assertWorkspaceThread(
      FrameCollector collector, String workspaceId, String threadId) throws Exception {
    JsonNode frame = MAPPER.readTree(collector.nextText());
    assertEquals("event", frame.path("type").asText());
    assertEquals("threads", frame.path("name").asText());
    assertEquals("workspace", frame.path("resource").path("kind").asText());
    assertEquals(workspaceId, frame.path("resource").path("id").asText());
    assertEquals(threadId, frame.path("data").path("thread").path("id").asText());
  }

  @Test
  void privateDescendantNotificationMapsToPublicRootAndUnplacedRootIsOmitted() throws Exception {
    HttpClient http = HttpClient.newHttpClient();
    String spaceId = createSpace(http, "thread-patch-" + UUID.randomUUID());
    String threadId = createThread(http, spaceId, "thread patch fixture");
    JsonNode tree = getWorkspaceTree(http, spaceId);
    JsonNode session = tree.path("folders").get(0).path("resources").get(0);
    JsonNode expectedThread = session.path("threads").get(0);
    assertEquals(threadId, expectedThread.path("id").asText());

    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);
    socket.sendText(workspaceSubscribeFrame(spaceId), true).get(10, TimeUnit.SECONDS);
    assertEquals(workspaceSubscribedFrame(spaceId), collector.nextText());

    accounts.create("ws-thread-other", "StrongPass123!", StudioRole.USER);
    String otherToken = accounts.login("ws-thread-other", "StrongPass123!").token();
    FrameCollector otherCollector = new FrameCollector();
    MuxWebSocketTestClient otherSocket = connect(otherCollector, otherToken);
    assertConnected(otherCollector);
    otherSocket.sendText(workspaceSubscribeFrame(spaceId), true).get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not found\",\"resource\":{\"kind\":\"workspace\",\"id\":\""
            + spaceId
            + "\"}}",
        otherCollector.nextText());

    notifyThreadSnapshot(threadId);
    JsonNode patch = MAPPER.readTree(collector.nextText());
    assertEquals("event", patch.path("type").asText());
    assertEquals("workspace", patch.path("resource").path("kind").asText());
    assertEquals(spaceId, patch.path("resource").path("id").asText());
    assertEquals("threads", patch.path("name").asText());
    assertEquals("threads", patch.path("data").path("change").asText());
    assertEquals(
        tree.path("treeVersion").asText(), patch.path("data").path("treeVersion").asText());
    assertTrue(patch.path("data").path("treeVersion").isString());
    assertEquals(3, patch.path("data").size());
    assertEquals(expectedThread, patch.path("data").path("thread"));
    assertTrue(patch.path("data").path("thread").path("version").isString());
    assertNull(otherCollector.pollText(500));

    UUID childId = UUID.randomUUID();
    jdbc.sql(
            """
            insert into harness_thread
                (id, session_id, parent_thread_id, head_entry_id, creation_request_hash, name,
                 root_thread_id, yolo_enabled, kind, constraints, execution_control,
                 input_through_sequence, next_command_sequence, version, created_at, updated_at)
            select :child, session_id, id, head_entry_id, :hash, 'private-descendant',
                   root_thread_id, false, 'SUBAGENT', constraints, 'RUNNABLE',
                   0, 1, 0, statement_timestamp(), statement_timestamp()
            from harness_thread where id = :root
            """)
        .param("child", childId)
        .param("hash", "0".repeat(64))
        .param("root", UUID.fromString(threadId))
        .update();
    runtime.renameThread(new RenameThreadCommand(childId, "private-renamed"), 0L);
    JsonNode descendantPatch = MAPPER.readTree(collector.nextText());
    assertEquals(threadId, descendantPatch.path("data").path("thread").path("id").asText());
    assertEquals(
        tree.path("treeVersion").asText(),
        descendantPatch.path("data").path("treeVersion").asText());

    UUID sessionId = UUID.fromString(session.path("id").asText());
    jdbc.sql("delete from workspace_resource where workspace_id = :space and session_id = :session")
        .param("space", UUID.fromString(spaceId))
        .param("session", sessionId)
        .update();
    notifyThreadSnapshot(threadId);
    assertNull(collector.pollText(500));
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
    otherSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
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

  @Test
  void realWebSocketSnapshotHidesPrivateDataAcrossMixedHistorySources() throws Exception {
    HttpClient http = HttpClient.newHttpClient();
    var spaceResponse =
        http.send(
            adminRequest(uri("/api/chat-spaces"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"History privacy\"}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, spaceResponse.statusCode(), spaceResponse.body());
    UUID space = UUID.fromString(MAPPER.readTree(spaceResponse.body()).path("id").asText());
    UUID actor =
        jdbc.sql("select user_id from chat_space_member where chat_space_id = :space")
            .param("space", space)
            .query(UUID.class)
            .single();
    UUID environment = UUID.randomUUID();
    jdbc.sql(
            "insert into environment(id, owner_user_id, name, daemon_config) values (:id, :actor, 'History host', '{}'::jsonb)")
        .param("id", environment)
        .param("actor", actor)
        .update();
    UUID threadId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    jdbc.sql(
            "insert into harness_session(id, name, created_at) values (:id, 'History', current_timestamp)")
        .param("id", sessionId)
        .update();
    jdbc.sql(
            """
        insert into chat_space_item(chat_space_id, position, harness_session_id, environment_id, cwd, created_by_user_id)
        values (:space, 0, :session, :environment, '/history', :actor)
        """)
        .param("space", space)
        .param("session", sessionId)
        .param("environment", environment)
        .param("actor", actor)
        .update();
    var settings = new BranchSettings("history-agent", new ExecutionSelection("local", "{}"));
    var codec = new HistoryEntryPayloadJsonCodec();
    UUID systemId = UUID.randomUUID();
    UUID turnId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    UUID assistantId = UUID.randomUUID();
    UUID endId = UUID.randomUUID();
    UUID followupStart = UUID.randomUUID();
    UUID followupMessage = UUID.randomUUID();
    var historical =
        new TurnIdentity(
            UUID.randomUUID(),
            UUID.randomUUID(),
            new TurnIdentity.AgentSnapshot(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "v1",
                "local",
                settings,
                "{\"marker\":\"private frozen snapshot\"}"),
            null,
            "test",
            systemId);
    var current =
        new TurnIdentity(
            UUID.randomUUID(),
            actor,
            new TurnIdentity.AgentSnapshot(UUID.randomUUID(), actor, "v2", "local", settings, "{}"),
            null,
            "test",
            endId);
    var entries =
        List.of(
            new TestHistoryEntry(rootId, null, new RootPayload(settings)),
            new TestHistoryEntry(
                systemId,
                rootId,
                new SystemPayload(
                    Map.of("agent", "private system instruction"), List.of(), List.of(), true)),
            new TestHistoryEntry(
                turnId,
                systemId,
                new TurnStartPayload(
                    TurnStartReason.INPUT,
                    settings,
                    threadId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    historical)),
            new TestHistoryEntry(
                userId,
                turnId,
                new MessagePayload(
                    AgentMessage.user("shared question"),
                    null,
                    null,
                    "private injected context",
                    List.of())),
            new TestHistoryEntry(
                assistantId,
                userId,
                new MessagePayload(
                    new AgentMessage(
                        AgentMessageRole.ASSISTANT,
                        List.of(new TextMessageContent("shared answer"))),
                    new AssistantMessageMetadata(
                        GenerationStopReason.COMPLETE,
                        new ModelUsage(1, 1, 0, 0, Map.of(), null, null),
                        null,
                        ModelSelection.model("test-model", "default"),
                        null,
                        null),
                    null,
                    null,
                    List.of(
                        new NativeToolCall(
                            "shell",
                            "private native input",
                            "private native output",
                            "completed",
                            0,
                            List.of("private path"))))),
            new TestHistoryEntry(
                endId,
                assistantId,
                new TurnEndPayload(turnId, TurnEndOutcome.COMPLETED, false, null, null)),
            new TestHistoryEntry(
                followupStart,
                endId,
                new TurnStartPayload(
                    TurnStartReason.INPUT,
                    settings,
                    threadId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    current)),
            new TestHistoryEntry(
                followupMessage,
                followupStart,
                new MessagePayload(AgentMessage.user("shared follow-up"), null, null)));
    for (TestHistoryEntry entry : entries) {
      String payload = codec.encodeNode(entry.payload()).toString();
      jdbc.sql(
              "insert into harness_entry (id, session_id, parent_entry_id, entry_type, payload, created_at) "
                  + "values (:id, :sessionId, :parentId, :type, cast(:payload as jsonb), clock_timestamp())")
          .param("id", entry.id())
          .param("sessionId", sessionId)
          .param("parentId", entry.parentId())
          .param("type", entry.payload().type().name())
          .param("payload", payload)
          .update();
    }
    jdbc.sql(
            """
        insert into harness_thread(id, session_id, head_entry_id, creation_request_hash, name, root_thread_id,
            yolo_enabled, kind, constraints, execution_control, next_command_sequence, version, created_at, updated_at)
        values (:thread, :session, :head, repeat('a',64), 'main', :thread, false, 'USER',
            '{"maxOutputTokens":null,"allowAutoCompaction":true}'::jsonb, 'RUNNABLE', 1, 1, current_timestamp, current_timestamp)
        """)
        .param("thread", threadId)
        .param("session", sessionId)
        .param("head", followupMessage)
        .update();

    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);
    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + threadId
                + "\"},\"afterEntryId\":\""
                + rootId
                + "\"}",
            true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + threadId
            + "\"},\"cursor\":\"0\"}",
        collector.nextText());
    JsonNode snapshot = MAPPER.readTree(collector.nextText());
    assertEquals("event", snapshot.path("type").asText(), snapshot::toString);
    assertEquals("snapshot", snapshot.path("name").asText());
    assertEquals(
        threadId.toString(), snapshot.path("data").path("thread").path("threadId").asText());
    assertEquals(rootId.toString(), snapshot.path("data").path("baseEntryId").asText());
    assertTrue(snapshot.path("data").path("entries").isArray());
    assertEquals(7, snapshot.path("data").path("entries").size());
    String serialized = snapshot.path("data").path("entries").toString();
    assertTrue(serialized.contains("shared question"));
    assertTrue(serialized.contains("shared answer"));
    assertTrue(serialized.contains("shared follow-up"));
    assertFalse(serialized.contains("private frozen snapshot"));
    assertFalse(serialized.contains(historical.agent().ownerId().toString()));
    assertTrue(serialized.contains("Native tool operations: 1"));
    assertFalse(serialized.contains("private system instruction"));
    assertFalse(serialized.contains("private injected context"));
    assertFalse(serialized.contains("private native input"));
    assertFalse(serialized.contains("private native output"));
    assertFalse(serialized.contains("private path"));
    HttpResponse<String> delta =
        http.send(
            adminRequest(uri("/api/harness/threads/" + threadId + "?afterEntryId=" + rootId))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, delta.statusCode());
    assertEquals(MAPPER.readTree(delta.body()), snapshot.path("data"));
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  private record TestHistoryEntry(UUID id, UUID parentId, EntryPayload payload) {}

  @Test
  void subscribeExistingThreadAcknowledgesBeforeDurableCatchUp() throws Exception {
    // 走真实 HTTP 首载和 WS 续接，验证 ACK 先于权威 snapshot，而不是 Thread version 通知。
    HttpClient http = HttpClient.newHttpClient();
    String threadId = createChatSpaceThread("hello");
    HttpResponse<String> initial =
        http.send(
            adminRequest(uri("/api/harness/threads/" + threadId)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, initial.statusCode());
    String base = MAPPER.readTree(initial.body()).path("thread").path("headEntryId").asText();
    assertEquals(base, UUID.fromString(base).toString());

    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);
    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + threadId
                + "\"},\"afterEntryId\":\""
                + base
                + "\"}",
            true)
        .get(10, TimeUnit.SECONDS);

    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + threadId
            + "\"},\"cursor\":\"0\"}",
        collector.nextText());
    JsonNode snapshot = MAPPER.readTree(collector.nextText());
    assertEquals("event", snapshot.path("type").asText());
    assertEquals("snapshot", snapshot.path("name").asText());
    assertFalse(snapshot.has("cursor"));
    assertEquals(threadId, snapshot.path("data").path("thread").path("threadId").asText());
    assertEquals(base, snapshot.path("data").path("baseEntryId").asText());
    assertTrue(snapshot.path("data").path("entries").isArray());
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);

    // Compare actual JSON types, not asText(): the browser requires decimal strings for bigint.
    HttpResponse<String> delta =
        http.send(
            adminRequest(uri("/api/harness/threads/" + threadId + "?afterEntryId=" + base))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, delta.statusCode());
    JsonNode httpSnapshot = MAPPER.readTree(delta.body());
    assertTrue(httpSnapshot.path("queuedCommands").path(0).path("sequence").isString());
    assertEquals(httpSnapshot, snapshot.path("data"));
  }

  /**
   * 测试意图：真实 Jetty + PG 上，超出本连接单帧 UTF-8 预算的 Thread 快照不再拖垮 socket，而是改发带真实 DTO version 的 {@code
   * snapshot-ref}；同一物理连接随后仍能收到另一资源的健康快照。
   */
  @Test
  void oversizedThreadSnapshotBecomesSnapshotRefAndKeepsTheRealSocketHealthy() throws Exception {
    HttpClient http = HttpClient.newHttpClient();
    String oversizedThread = createChatSpaceThread("o".repeat(20_000));
    String healthyThread = createChatSpaceThread("hello");
    JsonNode oversizedSnapshot = getThreadSnapshot(http, oversizedThread);
    JsonNode healthySnapshot = getThreadSnapshot(http, healthyThread);

    // 预算由真实 HTTP 快照体积推导：健康快照放得下，超限快照严格放不下（不硬编码字节数）。
    int healthyBytes = utf8(healthySnapshot);
    int oversizedBytes = utf8(oversizedSnapshot);
    assertTrue(
        oversizedBytes > healthyBytes * 2,
        "the oversized fixture must really be much larger than the healthy one");
    long maxBytes = healthyBytes + (oversizedBytes - healthyBytes) / 2L;
    assertTrue(maxBytes > healthyBytes, "the budget must still accept the healthy snapshot");
    assertTrue(maxBytes < oversizedBytes, "the budget must reject the oversized snapshot");
    long originalMaxBytes = updateApplicationEventMaxBytes(http, maxBytes);
    try {
      FrameCollector collector = new FrameCollector();
      MuxWebSocketTestClient socket = connect(collector);
      assertConnected(collector);

      socket.sendText(subscribeThreadFrame(oversizedThread), true).get(10, TimeUnit.SECONDS);
      assertEquals(subscribedFrame(oversizedThread), collector.nextText());

      JsonNode ref = MAPPER.readTree(collector.nextText());
      assertEquals("snapshot-ref", ref.path("type").asText());
      assertEquals("thread", ref.path("resource").path("kind").asText());
      assertEquals(oversizedThread, ref.path("resource").path("id").asText());
      // version 是顶层字段且等于权威 HTTP 快照的真实 DTO version，不是合成 cursor。
      assertEquals(oversizedSnapshot.path("version").asText(), ref.path("version").asText());
      assertEquals(
          oversizedSnapshot.path("version").asText(),
          oversizedSnapshot.path("thread").path("version").asText());
      assertTrue(ref.path("version").isString());
      assertFalse(ref.has("name"));
      assertFalse(ref.has("data"));

      // 同一物理连接继续可用：另一 Thread 的健康快照照常作为普通 event 投递。
      socket.sendText(subscribeThreadFrame(healthyThread), true).get(10, TimeUnit.SECONDS);
      assertEquals(subscribedFrame(healthyThread), collector.nextText());
      JsonNode healthyEvent = MAPPER.readTree(collector.nextText());
      assertEquals("event", healthyEvent.path("type").asText());
      assertEquals("snapshot", healthyEvent.path("name").asText());
      assertEquals(
          healthyThread, healthyEvent.path("data").path("thread").path("threadId").asText());
      assertEquals(healthySnapshot, healthyEvent.path("data"));
      socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
    } finally {
      updateApplicationEventMaxBytes(http, originalMaxBytes);
    }
  }

  private static String subscribeThreadFrame(String threadId) {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
        + threadId
        + "\"}}";
  }

  private static String subscribedFrame(String threadId) {
    return "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"thread\",\"id\":\""
        + threadId
        + "\"},\"cursor\":\"0\"}";
  }

  private static int utf8(JsonNode node) {
    return node.toString().getBytes(StandardCharsets.UTF_8).length;
  }

  /** Creates a Thread whose Session placement uses ChatSpace rather than P2c Workspace storage. */
  private String createChatSpaceThread(String userText) {
    String title = "event-thread-" + UUID.randomUUID();
    UUID spaceId = chatSpaces.create(adminId, title).id();
    UUID environmentId = UUID.randomUUID();
    jdbc.sql(
            """
            insert into environment(id, owner_user_id, name, daemon_config)
            values (:id, :owner, :name, '{}'::jsonb)
            """)
        .param("id", environmentId)
        .param("owner", adminId)
        .param("name", title)
        .update();

    UUID sessionId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    UUID commandId = UUID.randomUUID();
    BranchSettings settings =
        new BranchSettings(
            "default-assistant", BuiltinExecution.of(ModelSelection.group("event-test")));
    runtime.createSession(
        sessionId,
        threadId,
        title,
        settings,
        null,
        placedSessionId ->
            jdbc.sql(
                    """
                    insert into chat_space_item (
                        chat_space_id, harness_session_id, position, environment_id, cwd,
                        created_by_user_id)
                    values (:space, :session, 0, :environment, '/workspace', :creator)
                    """)
                .param("space", spaceId)
                .param("session", placedSessionId)
                .param("environment", environmentId)
                .param("creator", adminId)
                .update(),
        AcceptancePreflight.IDENTITY);
    runtime.acceptCommands(
        new AcceptCommandsCommand(
            new AcceptCommandsTarget.Thread(threadId),
            List.of(
                new NewThreadCommand(
                    new UserMessageCommandPayload(AgentMessage.user(userText)), commandId))),
        AcceptancePreflight.IDENTITY);
    return threadId.toString();
  }

  private void patchSpace(
      HttpClient http, String spaceId, int expectedVersion, String title, Boolean archived)
      throws Exception {
    String body =
        """
        {"expectedVersion":"%s","title":%s,"archived":%s}
        """
            .formatted(
                expectedVersion,
                title == null ? "null" : "\"" + title + "\"",
                archived == null ? "null" : archived.toString());
    HttpResponse<String> response =
        http.send(
            adminRequest(uri("/api/admin/workspaces/" + spaceId))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
  }

  private String createSpace(HttpClient http, String title) throws Exception {
    String workspaceId = createUnassignedSpace(http, title);
    assignWorkspace(http, workspaceId);
    return workspaceId;
  }

  private String createUnassignedSpace(HttpClient http, String title) throws Exception {
    String body =
        """
        {"title":"%s","rootFolderName":"Root","defaultAgentName":"default-assistant"}
        """
            .formatted(title);
    HttpResponse<String> response =
        http.send(
            adminRequest(uri("/api/admin/workspaces"))
                .timeout(Duration.ofSeconds(10))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return MAPPER.readTree(response.body()).path("id").asText();
  }

  private void assignWorkspace(HttpClient http, String workspaceId) throws Exception {
    assignWorkspace(http, workspaceId, adminId);
  }

  private void assignWorkspace(HttpClient http, String workspaceId, UUID memberId)
      throws Exception {
    HttpResponse<String> response =
        http.send(
            adminRequest(uri("/api/admin/workspaces/" + workspaceId + "/members/" + memberId))
                .timeout(Duration.ofSeconds(10))
                .PUT(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(204, response.statusCode(), response.body());
  }

  private String createThread(HttpClient http, String spaceId, String userText) throws Exception {
    String createBody =
        """
        {"message":[{"type":"TEXT","text":"%s"}]}
        """.formatted(userText);
    HttpResponse<String> response =
        http.send(
            adminRequest(uri("/api/workspaces/" + spaceId + "/sessions"))
                .timeout(Duration.ofSeconds(20))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(createBody))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return MAPPER.readTree(response.body()).path("threadId").asText();
  }

  private JsonNode getWorkspaceTree(HttpClient http, String spaceId) throws Exception {
    HttpResponse<String> response =
        http.send(
            adminRequest(uri("/api/workspaces/" + spaceId + "/tree"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return MAPPER.readTree(response.body());
  }

  private void notifyThreadSnapshot(String threadId) {
    jdbc.sql("select pg_notify(:channel, :payload)")
        .param("channel", HarnessNotificationChannel.THREAD_SNAPSHOT)
        .param("payload", threadId)
        .query()
        .listOfRows();
  }

  private JsonNode getThreadSnapshot(HttpClient http, String threadId) throws Exception {
    HttpResponse<String> response =
        http.send(
            adminRequest(uri("/api/harness/threads/" + threadId))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
    return MAPPER.readTree(response.body());
  }

  /**
   * 通过公开设置端点调整后续连接的发送字节预算：完整回送当前聚合，只改一个 advanced 字段。
   *
   * <p>每条连接在建立时冻结当时的设置快照，因此调整必须在 {@link #connect} 之前完成。
   */
  private long updateApplicationEventMaxBytes(HttpClient http, long maxBytes) throws Exception {
    HttpResponse<String> current =
        http.send(
            adminRequest(uri("/api/platform/settings"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, current.statusCode());
    ObjectNode body = (ObjectNode) MAPPER.readTree(current.body());
    // version / createdAt / updatedAt 是只读输出，写请求 DTO 没有这些字段。
    long version = Long.parseLong(body.get("version").asString());
    long previousMaxBytes =
        Long.parseLong(
            ((ObjectNode) body.get("advanced")).get("applicationEventMaxBytes").asString());
    body.remove("version");
    body.remove("createdAt");
    body.remove("updatedAt");
    body.put("expectedVersion", Long.toString(version));
    ((ObjectNode) body.get("advanced")).put("applicationEventMaxBytes", Long.toString(maxBytes));

    HttpResponse<String> response =
        http.send(
            adminRequest(uri("/api/platform/settings"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    assertEquals(
        Long.toString(maxBytes),
        MAPPER
            .readTree(response.body())
            .path("advanced")
            .path("applicationEventMaxBytes")
            .asText());
    return previousMaxBytes;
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

  private static String workspacesSubscribeFrame() {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"workspaces\"}}";
  }

  private static String workspacesSubscribedFrame() {
    return "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"workspaces\"},\"cursor\":\"0\"}";
  }

  private static String workspacesChangedFrame() {
    return "{\"type\":\"event\",\"resource\":{\"kind\":\"workspaces\"},\"name\":\"changed\",\"data\":{\"change\":\"workspaces\"}}";
  }

  private static String workspaceSubscribeFrame(String workspaceId) {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"workspace\",\"id\":\""
        + workspaceId
        + "\"}}";
  }

  private static String workspaceSubscribedFrame(String workspaceId) {
    return "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"workspace\",\"id\":\""
        + workspaceId
        + "\"},\"cursor\":\"0\"}";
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
