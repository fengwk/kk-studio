package fun.fengwk.kkstudio.web.events;

import static fun.fengwk.kkstudio.web.events.EventTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeBus;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code /ws/client} 的真实端到端覆盖（RANDOM_PORT + testcontainers PG）：真实 Jetty 握手、Mux events 流、
 * 应用事件、资源错误、合法订阅 ack，以及多条事件共享同一流的顺序。
 */
@Import(ApplicationEventWebSocketEndpointIntegrationTest.HookConfiguration.class)
class ApplicationEventWebSocketEndpointIntegrationTest extends WebPostgresTestSupport {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  @LocalServerPort private int port;
  private Long adminId;

  @Autowired private IdeBrowserUseRegistry browserUseRegistry;
  @Autowired private IdeBrowserUseClient browserUseClient;
  @Autowired private StudioAccountService accounts;
  @Autowired private HarnessVisibility visibility;
  @Autowired private WebSocketHooks hooks;
  @Autowired private JdbcClient jdbc;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore harnessStore;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private RealtimeBus realtime;

  @TestConfiguration(proxyBeanMethods = false)
  static class HookConfiguration {
    @Bean
    static WebSocketHooks webSocketHooks() {
      return new WebSocketHooks();
    }
  }

  private record AuthenticationReview(
      String slowToken,
      CountDownLatch slowEntered,
      CountDownLatch releaseSlow,
      String healthyToken,
      CountDownLatch healthyReviewed) {}

  private record AdmissionReview(
      Long memberId, List<Long> threadIds, CountDownLatch admitted, CountDownLatch release) {}

  static final class WebSocketHooks implements BeanPostProcessor {
    private final AtomicReference<AuthenticationReview> authentication = new AtomicReference<>();
    private final AtomicReference<AdmissionReview> admission = new AtomicReference<>();
    private StudioAccountService accounts;
    private HarnessVisibility visibility;

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (bean instanceof StudioAccountService real) {
        // Delegate through the initialized Spring proxy so account methods retain transactions.
        var delegate = delegatesTo(real);
        accounts =
            mock(
                real.getClass(),
                withSettings()
                    .spiedInstance(real)
                    .defaultAnswer(
                        call -> {
                          var review = authentication.get();
                          if (review == null
                              || !call.getMethod().getName().equals("authenticate")) {
                            return delegate.answer(call);
                          }
                          String token = call.getArgument(0);
                          if (review.slowToken().equals(token)) {
                            review.slowEntered().countDown();
                            assertTrue(review.releaseSlow().await(60, TimeUnit.SECONDS));
                          }
                          Object result = delegate.answer(call);
                          if (review.healthyToken().equals(token)) {
                            review.healthyReviewed().countDown();
                          }
                          return result;
                        }));
        return accounts;
      }
      if (bean instanceof HarnessVisibility real) {
        visibility =
            mock(
                HarnessVisibility.class,
                withSettings()
                    .spiedInstance(real)
                    .defaultAnswer(
                        call -> {
                          Object result = call.callRealMethod();
                          var review = admission.get();
                          if (review != null
                              && call.getMethod().getName().equals("visibleThreads")) {
                            StudioPrincipal principal = call.getArgument(0);
                            // Only the queue head runs its guard on the stream writer. The ACK
                            // precedes the tree baseline, regardless of earlier lookup counts.
                            if (review.memberId().equals(principal.userId())
                                && review.threadIds().equals(call.getArgument(1))
                                && StackWalker.getInstance(
                                        StackWalker.Option.RETAIN_CLASS_REFERENCE)
                                    .walk(
                                        frames ->
                                            frames.anyMatch(
                                                frame ->
                                                    frame.getDeclaringClass()
                                                        == EventStreamSender.class))
                                && admission.compareAndSet(review, null)) {
                              assertTrue(
                                  ((Map<?, ?>) result).containsKey(review.threadIds().getFirst()));
                              review.admitted().countDown();
                              assertTrue(review.release().await(15, TimeUnit.SECONDS));
                            }
                          }
                          return result;
                        }));
        return visibility;
      }
      return bean;
    }
  }

  @AfterEach
  void disarmHooks() {
    hooks.authentication.set(null);
    hooks.admission.set(null);
  }

  @BeforeEach
  void resolveAdminId() {
    adminId =
        jdbc.sql("select id from studio_user where username = :username")
            .param("username", WebAccountTestFixture.ADMIN_USERNAME)
            .query(Long.class)
            .single();
  }

  @Test
  void invalidApplicationFrameSendsErrorAndFinOnEventsStream() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    socket.sendText("{\"op\":\"subscribe\"}", true).get(10, TimeUnit.SECONDS);

    assertEquals(
        "{\"type\":\"error\",\"code\":\"INVALID_FRAME\",\"message\":\"invalid frame: frame.type must be text\"}",
        collector.nextText());
    assertTrue(
        socket.awaitEventsFin(10, TimeUnit.SECONDS),
        "invalid event frame must close the events stream");
    MuxException rejection =
        assertThrows(
            MuxException.class, () -> socket.openStream("unsupported").awaitAcknowledgment());
    assertEquals(MuxException.UNSUPPORTED_STREAM_TYPE, rejection.code());
  }

  @Test
  void unknownResourceKindIsRejected() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"unknown-kind\",\"id\":\"11111111-1111-1111-1111-111111111111\"}}",
            true)
        .get(10, TimeUnit.SECONDS);

    JsonNode error = MAPPER.readTree(collector.nextText());
    assertEquals("error", error.path("type").asText());
    assertEquals("INVALID_FRAME", error.path("code").asText());
    assertTrue(
        socket.awaitEventsFin(10, TimeUnit.SECONDS),
        "invalid event frame must close the events stream");
  }

  @Test
  void chatSpaceChangeNotifiesScopedAndListResourcesOverRealJetty() throws Exception {
    ChatSpaceService.Space space = chatSpaces.create(adminId, "WebSocket notifications");
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
                + space.id()
                + "\"}}",
            true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
            + space.id()
            + "\"},\"cursor\":\"0\"}",
        collector.nextText());

    socket
        .sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-spaces\"}}", true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"chat-spaces\"},\"cursor\":\"0\"}",
        collector.nextText());

    chatSpaces.rename(adminId, space.id(), space.version(), "Renamed notifications");

    JsonNode scoped = MAPPER.readTree(collector.nextText());
    JsonNode list = MAPPER.readTree(collector.nextText());
    assertEquals("event", scoped.path("type").asText());
    assertEquals("changed", scoped.path("name").asText());
    assertEquals("chat-space", scoped.path("resource").path("kind").asText());
    assertEquals(space.id().toString(), scoped.path("resource").path("id").asText());
    assertEquals(MAPPER.createObjectNode(), scoped.path("data"));
    assertEquals("event", list.path("type").asText());
    assertEquals("changed", list.path("name").asText());
    assertEquals("chat-spaces", list.path("resource").path("kind").asText());
    assertFalse(list.path("resource").has("id"));
    assertEquals(MAPPER.createObjectNode(), list.path("data"));
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  @Test
  void removingMemberRevokesIdleThreadTreeSubscriptionOnNotify() throws Exception {
    String username = "removed-member";
    String password = "test-member-password";
    Long memberId = accounts.create(username, password, StudioRole.USER).id();
    String token = accounts.login(username, password).token();
    Long spaceId = chatSpaces.create(adminId, "Subscription access").id();
    chatSpaces.putMember(adminId, spaceId, memberId, Role.MEMBER);
    String threadId = createChatSpaceThread(spaceId, "before membership removal");
    FrameCollector collector = new FrameCollector();
    try (var socket = connect(collector, token)) {
      assertConnected(collector);
      socket.sendText(subscribeThreadTreeFrame(threadId, null));
      assertEquals("subscribed", MAPPER.readTree(collector.nextText()).path("type").asText());
      assertEquals("snapshot", MAPPER.readTree(collector.nextText()).path("name").asText());

      // A Thread tree does not consume chat_space_changed. No client refresh or Thread update
      // triggers the denial; only the committed access notification can beat the 59-second check.
      chatSpaces.removeMember(adminId, spaceId, memberId);
      JsonNode denied = MAPPER.readTree(collector.nextText());
      assertEquals("RESOURCE_NOT_FOUND", denied.path("code").asText());
      assertEquals(threadId, denied.path("resource").path("id").asText());
      socket.sendText(
          "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
              + threadId
              + "\"}}");
      assertEquals(
          "RESOURCE_NOT_SUBSCRIBED", MAPPER.readTree(collector.nextText()).path("code").asText());
    }
  }

  @Test
  void realtimeFrameRechecksMembershipWithoutAnAccessNotice() throws Exception {
    String username = "removed-before-realtime";
    String password = "test-member-password";
    Long memberId = accounts.create(username, password, StudioRole.USER).id();
    String token = accounts.login(username, password).token();
    Long spaceId = chatSpaces.create(adminId, "Realtime access").id();
    chatSpaces.putMember(adminId, spaceId, memberId, Role.MEMBER);
    String threadId = createChatSpaceThread(spaceId, "before realtime delta");
    var collector = new FrameCollector();
    try (var socket = connect(collector, token)) {
      assertConnected(collector);
      socket.sendText(subscribeThreadFrame(threadId));
      assertEquals(subscribedFrame(threadId), collector.nextText());
      assertEquals("snapshot", MAPPER.readTree(collector.nextText()).path("name").asText());

      Long invocationId = nextId();
      realtime.append(
          new RealtimeEvent.ModelDelta(
              Long.valueOf(threadId),
              invocationId,
              1,
              1,
              new ProviderStreamEvent.TextDelta("before"),
              Instant.EPOCH));
      assertEquals("realtime", MAPPER.readTree(collector.nextText()).path("name").asText());

      // Commit the fixture change without publishing a LISTEN hint: only send-time admission
      // should observe it, rather than the independent notification review.
      assertEquals(
          1,
          jdbc.sql("delete from chat_space_member where space_id = :space and user_id = :member")
              .param("space", spaceId)
              .param("member", memberId)
              .update());
      realtime.append(
          new RealtimeEvent.ModelDelta(
              Long.valueOf(threadId),
              invocationId,
              1,
              2,
              new ProviderStreamEvent.TextDelta("after"),
              Instant.EPOCH));
      JsonNode denied = MAPPER.readTree(collector.nextText());
      assertEquals("RESOURCE_NOT_FOUND", denied.path("code").asText());
      assertEquals(threadId, denied.path("resource").path("id").asText());

      socket.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"environments\"}}");
      JsonNode marker = MAPPER.readTree(collector.nextText());
      assertEquals("subscribed", marker.path("type").asText());
      assertEquals("environments", marker.path("resource").path("kind").asText());
    }
  }

  @Test
  void membershipNoticeDiscardsPendingAdmissionAndQueuedTreeBaseline() throws Exception {
    String username = "removed-during-admission";
    String password = "test-member-password";
    Long memberId = accounts.create(username, password, StudioRole.USER).id();
    String token = accounts.login(username, password).token();
    Long spaceId = chatSpaces.create(adminId, "Subscription admission race").id();
    chatSpaces.putMember(adminId, spaceId, memberId, Role.MEMBER);
    String threadId = createChatSpaceThread(spaceId, "queued snapshot");
    var removed = new FrameCollector();
    var observer = new FrameCollector();
    var admittedBeforeRemoval = new CountDownLatch(1);
    var releaseAdmission = new CountDownLatch(1);

    try (var member = connect(removed, token);
        var owner = connect(observer)) {
      assertConnected(removed);
      assertConnected(observer);
      owner.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-spaces\"}}");
      assertEquals("subscribed", MAPPER.readTree(observer.nextText()).path("type").asText());
      assertSame(hooks.visibility, visibility);
      hooks.admission.set(
          new AdmissionReview(
              memberId, List.of(Long.valueOf(threadId)), admittedBeforeRemoval, releaseAdmission));

      try {
        member.sendText(subscribeThreadTreeFrame(threadId, null));
        assertTrue(admittedBeforeRemoval.await(5, TimeUnit.SECONDS), "ACK admission did not run");
        chatSpaces.removeMember(adminId, spaceId, memberId);
        // The same committed transaction publishes access before the chat-space list hint on
        // the same LISTEN connection. Observe that hint before allowing the stale read to return.
        JsonNode hint = MAPPER.readTree(observer.nextText());
        assertEquals("chat-spaces", hint.path("resource").path("kind").asText());
        assertEquals(MAPPER.createObjectNode(), hint.path("data"));
      } finally {
        releaseAdmission.countDown();
      }
      JsonNode denied = MAPPER.readTree(removed.nextText());
      assertEquals("RESOURCE_NOT_FOUND", denied.path("code").asText());
      // A later unguarded ACK is a FIFO marker: no queued snapshot may precede it.
      member.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"environments\"}}");
      JsonNode marker = MAPPER.readTree(removed.nextText());
      assertEquals("subscribed", marker.path("type").asText());
      assertEquals("environments", marker.path("resource").path("kind").asText());
    }
  }

  @Test
  void blockedPeriodicAuthenticationDoesNotStallAnotherConnection() throws Exception {
    String slowToken =
        accounts
            .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
            .token();
    String healthyToken =
        accounts
            .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
            .token();
    var slowCollector = new FrameCollector();
    var healthyCollector = new FrameCollector();
    var slowEntered = new CountDownLatch(1);
    var releaseSlow = new CountDownLatch(1);
    var healthyReviewed = new CountDownLatch(1);
    try (var slow = connect(slowCollector, slowToken)) {
      assertConnected(slowCollector);
      assertEquals(
          "heartbeat", MAPPER.readTree(slowCollector.nextHeartbeat()).path("type").asText());
      // Stagger opening so the healthy connection's first periodic review is due after the slow
      // authentication has entered the gate, regardless of connection iteration order.
      try (var healthy = connect(healthyCollector, healthyToken)) {
        assertConnected(healthyCollector);
        assertSame(hooks.accounts, accounts);
        hooks.authentication.set(
            new AuthenticationReview(
                slowToken, slowEntered, releaseSlow, healthyToken, healthyReviewed));
        try {
          assertTrue(
              slowEntered.await(50, TimeUnit.SECONDS), "periodic authentication did not run");
          while (healthyCollector.pollText(0) != null) {
            // Ignore heartbeats sent before the slow call began.
          }
          assertEquals(
              "heartbeat", MAPPER.readTree(healthyCollector.nextHeartbeat()).path("type").asText());
          assertTrue(
              healthyReviewed.await(28, TimeUnit.SECONDS), "healthy authentication did not run");
        } finally {
          releaseSlow.countDown();
        }
      }
    }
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

    client.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\"999\"}}");
    assertEquals("RESOURCE_NOT_FOUND", MAPPER.readTree(collector.nextText()).path("code").asText());
  }

  @Test
  void malformedApplicationLengthClosesOnlyEventsStream() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient client = connect(collector);
    assertConnected(collector);

    client.sendRawEventBytes(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
    assertTrue(
        client.awaitEventsFin(10, TimeUnit.SECONDS),
        "invalid u32 length must terminate the events stream");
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
    Long environmentId = 56294995342131L;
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
        new IdeOpenAdmission.Result(IdeOpenAdmission.Decision.FIRST, daemon, "A".repeat(43)),
        browserUseClient.claimOpenIntent(request));
    assertEquals(
        new IdeOpenAdmission.Result(IdeOpenAdmission.Decision.REPLAY, daemon, "A".repeat(43)),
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
  void disconnectReleasesStreamWhileDirectorySnapshotIsBlockedInPostgres() throws Exception {
    Long spaceId = chatSpaces.create(adminId, "Disconnect during directory read").id();
    var collector = new FrameCollector();
    try (var socket = connect(collector);
        var blocker =
            DriverManager.getConnection(
                sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword())) {
      ConnectionIdentity identity = assertConnected(collector);
      socket.sendText(
          ideUseFrame(UUID.randomUUID(), nextId(), UUID.randomUUID(), UUID.randomUUID()));
      assertEquals("ide-use-accepted", MAPPER.readTree(collector.nextText()).path("type").asText());
      assertTrue(browserUseRegistry.usage(identity).isPresent());

      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.execute("lock table chat_space_group in access exclusive mode");
        socket.sendText(
            """
            {"type":"subscribe","resource":{"kind":"chat-space-tree","id":"%s"},"subscriptionId":"%s"}
            """
                .formatted(spaceId, UUID.randomUUID()));
        awaitPostCommitEffect(
            () ->
                jdbc.sql(
                        """
                    select exists(select 1 from pg_locks where relation = 'chat_space_group'::regclass
                                 and mode = 'AccessShareLock' and not granted)
                    """)
                    .query(Boolean.class)
                    .single(),
            "the directory projection waiting on the group table");
        socket.abort();
        awaitPostCommitEffect(
            () -> browserUseRegistry.usage(identity).isEmpty(),
            "stream released before the blocked PostgreSQL read returns");
      } finally {
        blocker.rollback();
      }
    }
  }

  @Test
  void ideUseAfterHttpLogoutIsRejectedAndRevokesExistingProof() throws Exception {
    HttpClient http = HttpClient.newHttpClient();
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    ConnectionIdentity identity = assertConnected(collector);
    UUID browserSessionId = UUID.fromString("44444444-4444-4444-4444-444444444444");
    Long environmentId = 56294995342131L;
    UUID viewId = UUID.fromString("55555555-5555-5555-5555-555555555555");
    UUID claimId = UUID.fromString("66666666-6666-6666-6666-666666666666");

    socket
        .sendText(ideUseFrame(browserSessionId, environmentId, viewId, claimId), true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", collector.nextText());
    assertTrue(browserUseRegistry.activeBoundProofs(identity, browserSessionId).isPresent());
    MuxStream sibling = socket.openStream("events");
    sibling.awaitAcknowledgment();
    var siblingEnds =
        new FutureTask<>(
            () -> {
              try {
                sibling.input().transferTo(OutputStream.nullOutputStream());
              } catch (IOException carrierClosed) {
                // Mux may report carrier closure as an I/O error rather than EOF.
              }
              return null;
            });
    Thread.startVirtualThread(siblingEnds);

    HttpResponse<String> logout =
        http.send(
            adminRequest(uri("/api/auth/logout"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(204, logout.statusCode(), logout.body());

    // A new ide-use looks the session up again; after logout the whole WebSocket must close, and
    // with
    // it every sibling Mux stream.
    socket.sendText(ideUseFrame(browserSessionId, environmentId, viewId, claimId));
    assertTrue(collector.awaitEventsEnd());
    assertEquals(
        new MuxWebSocketTestClient.SocketClose(4001, "NOT_AUTHENTICATED"),
        socket.awaitSocketClose(5, TimeUnit.SECONDS));
    siblingEnds.get(5, TimeUnit.SECONDS);
    assertFalse(browserUseRegistry.usage(identity).isPresent());
  }

  @Test
  void ideUseAcceptsTheMaximumViewListOverRealJetty() throws Exception {
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);

    String browserSessionId = UUID.randomUUID().toString();
    String environmentId = nextId().toString();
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
            + "\",\"revision\":\"1\",\"publicKey\":\""
            + "A".repeat(43)
            + "\",\"views\":["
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

    String unknown = "999";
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
    String another = "998";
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
      String unknown = Long.toString(100000L + i);
      socket
          .sendText(
              "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                  + unknown
                  + "\"}}",
              true)
          .get(10, TimeUnit.SECONDS);
    }

    for (int i = 1; i <= 16; i++) {
      String unknown = Long.toString(100000L + i);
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
    Long space = Long.valueOf(MAPPER.readTree(spaceResponse.body()).path("id").asText());
    Long actor =
        jdbc.sql("select user_id from chat_space_member where space_id = :space")
            .param("space", space)
            .query(Long.class)
            .single();
    Long environment = nextId();
    jdbc.sql(
            "insert into environment(id, owner_user_id, name, config) values (:id, :actor, 'History host', '{}'::jsonb)")
        .param("id", environment)
        .param("actor", actor)
        .update();
    Long threadId = nextId();
    Long sessionId = nextId();
    Long rootId = nextId();
    jdbc.sql(
            "insert into harness_session(id, title, created_at) values (:id, 'History', current_timestamp)")
        .param("id", sessionId)
        .update();
    jdbc.sql(
            """
        insert into chat_space_session(group_id,workspace_mode, space_id, position, session_id, environment_id, cwd, created_by_user_id)
        values ((select id from chat_space_group where space_id=:space and kind='ROOT'), 'EXISTING',:space, 0, :session, :environment, '/history', :actor)
        """)
        .param("space", space)
        .param("session", sessionId)
        .param("environment", environment)
        .param("actor", actor)
        .update();
    Long deletedAgent = nextId();
    var settings =
        new BranchSettings(
            deletedAgent, new ExecutionSelection("local", "{\"runtime\":\"claude\"}"));
    var codec = new HistoryEntryPayloadJsonCodec();
    Long systemId = nextId();
    Long turnStartEntryId = nextId();
    Long userId = nextId();
    Long assistantId = nextId();
    Long endId = nextId();
    Long followupStart = nextId();
    Long followupMessage = nextId();
    jdbc.sql(
            "insert into agent(id, owner_user_id, name, driver, environment_id, runtime, deleted_at) values (:id, :owner, 'deleted-history-agent', 'local', :environment, 'claude', current_timestamp)")
        .param("id", deletedAgent)
        .param("owner", actor)
        .param("environment", environment)
        .update();
    var historical =
        new TurnIdentity(
            nextId(),
            actor,
            space,
            new TurnIdentity.AgentRef(deletedAgent, actor, "local"),
            new TurnIdentity.Placement(environment, actor, "/history"),
            List.of(),
            0);
    var current =
        new TurnIdentity(
            nextId(),
            actor,
            space,
            new TurnIdentity.AgentRef(deletedAgent, actor, "local"),
            new TurnIdentity.Placement(environment, actor, "/history"),
            List.of(),
            0);
    var entries =
        List.of(
            new TestHistoryEntry(rootId, null, new RootPayload(settings)),
            new TestHistoryEntry(
                systemId,
                rootId,
                new SystemPayload(
                    Map.of(
                        "1-role",
                        "private system instruction",
                        "platform",
                        "private platform text",
                        "4-skills",
                        "private saved skills",
                        "unowned",
                        "unowned text"),
                    List.of(),
                    List.of(),
                    true)),
            new TestHistoryEntry(
                turnStartEntryId,
                systemId,
                new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, historical)),
            new TestHistoryEntry(
                userId,
                turnStartEntryId,
                new MessagePayload(AgentMessage.user("shared question"), null, null)),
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
                        ModelSelection.model(nextId(), "default"),
                        null,
                        null),
                    null)),
            new TestHistoryEntry(
                endId,
                assistantId,
                new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, false, null)),
            new TestHistoryEntry(
                followupStart,
                endId,
                new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, current)),
            new TestHistoryEntry(
                followupMessage,
                followupStart,
                new MessagePayload(AgentMessage.user("shared follow-up"), null, null)));
    int pathTurnCount = 0;
    for (TestHistoryEntry entry : entries) {
      if (entry.payload() instanceof TurnStartPayload) {
        pathTurnCount++;
      }
      String payload = codec.encodeNode(entry.payload()).toString();
      jdbc.sql(
              "insert into harness_entry (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at) "
                  + "values (:id, :sessionId, :parentId, :type, cast(:payload as jsonb), :turnCount, 0, clock_timestamp())")
          .param("id", entry.id())
          .param("sessionId", sessionId)
          .param("parentId", entry.parentId())
          .param("type", entry.payload().type().name())
          .param("payload", payload)
          .param("turnCount", pathTurnCount)
          .update();
    }
    jdbc.sql(
            """
        insert into harness_thread(id, session_id, head_entry_id, request_hash, name, root_thread_id,
            yolo_enabled_by_user_id, kind, max_output_tokens, execution_control, next_command_sequence, version, created_at, updated_at)
        values (:thread, :session, :head, repeat('a',64), 'main', :thread, null, 'USER',
            null, 'RUNNABLE', 1, 1, current_timestamp, current_timestamp)
        """)
        .param("thread", threadId)
        .param("session", sessionId)
        .param("head", followupMessage)
        .update();
    for (TurnIdentity identity : List.of(historical, current)) {
      jdbc.sql(
              """
          insert into harness_control_authorization (control_id, session_id, thread_id, actor_id, space_id,
              agent_id, agent_owner_id, driver_id, environment_id, environment_owner_id, cwd,
              delegation_path, authorization_epoch)
          values (:control, :session, :thread, :actor, :space, :agent, :actor, 'local',
              :environment, :actor, '/history', '{}', 0)
          """)
          .param("control", identity.controlId())
          .param("session", sessionId)
          .param("thread", threadId)
          .param("actor", actor)
          .param("space", space)
          .param("agent", deletedAgent)
          .param("environment", environment)
          .update();
    }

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
    JsonNode entriesView = snapshot.path("data").path("entries");
    String serialized = entriesView.toString();
    assertTrue(serialized.contains("shared question"));
    assertTrue(serialized.contains("shared answer"));
    assertTrue(serialized.contains("shared follow-up"));
    // Wire IDs are decimal strings; a bare digit sequence also matches unrelated IDs and counts.
    assertFalse(
        serialized.contains("\"" + historical.agent().ownerId() + "\""),
        "agent owner ID must not appear in public entries");
    assertTrue(entriesView.findValue("identity") == null, "frozen identity must not be published");
    assertTrue(
        entriesView.findValue("ownerId") == null && entriesView.findValue("agentOwnerId") == null,
        "agent owner fields must not be published");
    assertFalse(serialized.contains("private system instruction"));
    assertFalse(serialized.contains("private platform text"));
    assertFalse(serialized.contains("private saved skills"));
    assertFalse(serialized.contains("unowned text"));
    assertEquals(
        "1-role", entriesView.get(0).path("payload").path("sections").get(0).path("name").asText());
    String sectionUrl = "/api/harness/sessions/" + sessionId + "/entries/" + systemId + "/system/";
    var sectionText =
        http.send(
            adminRequest(uri(sectionUrl + "platform")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, sectionText.statusCode(), sectionText.body());
    assertEquals(
        "private platform text", MAPPER.readTree(sectionText.body()).path("text").asText());
    var deniedSection =
        http.send(
            adminRequest(uri(sectionUrl + "unowned")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(403, deniedSection.statusCode(), deniedSection.body());
    var absentSection =
        http.send(
            adminRequest(uri(sectionUrl + "absent")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(404, absentSection.statusCode(), absentSection.body());
    jdbc.sql("update environment set deleted_at = current_timestamp where id = :id")
        .param("id", environment)
        .update();
    var savedSkills =
        http.send(
            adminRequest(uri(sectionUrl + "4-skills")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, savedSkills.statusCode(), savedSkills.body());
    assertEquals("private saved skills", MAPPER.readTree(savedSkills.body()).path("text").asText());
    var savedRole =
        http.send(
            adminRequest(uri(sectionUrl + "1-role")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, savedRole.statusCode(), savedRole.body());
    assertEquals(
        "private system instruction", MAPPER.readTree(savedRole.body()).path("text").asText());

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

  private record TestHistoryEntry(Long id, Long parentId, EntryPayload payload) {}

  @Test
  void threadTreeResumesFromPostgresAndUnknownCursorRequestsSnapshotOverJetty() throws Exception {
    String threadId = createChatSpaceThread("tree cursor");

    FrameCollector baselineCollector = new FrameCollector();
    MuxWebSocketTestClient baselineSocket = connect(baselineCollector);
    assertConnected(baselineCollector);
    baselineSocket
        .sendText(subscribeThreadTreeFrame(threadId, null), true)
        .get(10, TimeUnit.SECONDS);
    JsonNode baselineAck = MAPPER.readTree(baselineCollector.nextText());
    assertEquals(threadId, baselineAck.path("resource").path("id").asText());
    JsonNode baseline = MAPPER.readTree(baselineCollector.nextText());
    assertEquals("snapshot", baseline.path("name").asText());
    assertEquals(threadId, baseline.path("data").path("nodes").get(0).path("threadId").asText());
    String cursor = baseline.path("cursor").asText();
    baselineSocket.sendClose(WebSocket.NORMAL_CLOSURE, "resume").get(10, TimeUnit.SECONDS);

    jdbc.sql(
            "update harness_thread set name = 'resumed tree', version = version + 1 where id = :id")
        .param("id", Long.valueOf(threadId))
        .update();

    FrameCollector resumedCollector = new FrameCollector();
    MuxWebSocketTestClient resumedSocket = connect(resumedCollector);
    assertConnected(resumedCollector);
    resumedSocket
        .sendText(subscribeThreadTreeFrame(threadId, cursor), true)
        .get(10, TimeUnit.SECONDS);
    JsonNode resumedAck = MAPPER.readTree(resumedCollector.nextText());
    assertEquals(threadId, resumedAck.path("resource").path("id").asText());
    JsonNode delta = MAPPER.readTree(resumedCollector.nextText());
    assertEquals("delta", delta.path("name").asText());
    assertEquals(threadId, delta.path("resource").path("id").asText());
    assertEquals(cursor, delta.path("data").path("fromCursor").asText());
    assertTrue(delta.path("data").path("nodes").toString().contains("resumed tree"));
    resumedSocket.sendClose(WebSocket.NORMAL_CLOSURE, "gap").get(10, TimeUnit.SECONDS);

    FrameCollector gapCollector = new FrameCollector();
    MuxWebSocketTestClient gapSocket = connect(gapCollector);
    assertConnected(gapCollector);
    gapSocket
        .sendText(subscribeThreadTreeFrame(threadId, "0".repeat(64)), true)
        .get(10, TimeUnit.SECONDS);
    assertEquals(
        threadId, MAPPER.readTree(gapCollector.nextText()).path("resource").path("id").asText());
    JsonNode resync = MAPPER.readTree(gapCollector.nextText());
    assertEquals("resync", resync.path("type").asText());
    assertEquals(threadId, resync.path("resource").path("id").asText());
    gapSocket
        .sendText(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + threadId
                + "\"}}",
            true)
        .get(10, TimeUnit.SECONDS);
    JsonNode recovered = MAPPER.readTree(gapCollector.nextText());
    assertEquals("snapshot", recovered.path("name").asText());
    assertEquals(threadId, recovered.path("resource").path("id").asText());
    assertEquals(delta.path("cursor"), recovered.path("cursor"));
    assertEquals("resumed tree", recovered.path("data").path("nodes").get(0).path("name").asText());
    gapSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  private static String subscribeThreadTreeFrame(String threadId, String cursor) {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
        + threadId
        + "\"}"
        + (cursor == null ? "" : ",\"afterTreeCursor\":\"" + cursor + "\"")
        + "}";
  }

  @Test
  void childJobChangesReachTheParentSocketWithoutIncreasingParentVersion() throws Exception {
    String parentId = createChatSpaceThread("parent job subscription");
    Long parent = Long.valueOf(parentId);
    FrameCollector collector = new FrameCollector();
    MuxWebSocketTestClient socket = connect(collector);
    assertConnected(collector);
    socket
        .sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + parentId
                + "\"}}",
            true)
        .get(10, TimeUnit.SECONDS);
    collector.nextText();
    JsonNode baseline = MAPPER.readTree(collector.nextText()).path("data");
    Long child =
        harnessStore.transaction(
            tx -> {
              tx.threads().lockTree(parent);
              var owner = tx.threads().lock(parent).orElseThrow();
              Long id = tx.nextId();
              var now = tx.now();
              tx.threads()
                  .insert(
                      new ThreadState(
                          id,
                          owner.sessionId(),
                          parent,
                          owner.headEntryId(),
                          null,
                          "socket-child",
                          owner.rootThreadId(),
                          null,
                          ThreadKind.SUBAGENT,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0,
                          2,
                          0,
                          now,
                          now));
              var input = new UserMessageCommandPayload(AgentMessage.user("background work"));
              tx.commands()
                  .insert(
                      List.of(
                          new ThreadCommand(
                              id,
                              1,
                              input,
                              UUID.randomUUID(),
                              ThreadCommandPayloadJsonCodec.requestHash(input),
                              null,
                              null,
                              null,
                              now)));
              tx.joins()
                  .insert(
                      new ThreadJoin(
                          tx.nextId(),
                          parent,
                          id,
                          1,
                          null,
                          null,
                          null,
                          now,
                          now,
                          JoinDelivery.NOTIFY_PARENT,
                          "Socket Job",
                          "socket-call"));
              return id;
            });
    JsonNode running = nextJobStatus(collector, "RUNNING");
    assertEquals(child.toString(), running.path("jobs").get(0).path("childThreadId").asText());
    harnessStore.transaction(
        tx -> {
          tx.threads().lockTree(parent);
          var target = tx.threads().lock(child).orElseThrow();
          tx.threads()
              .update(
                  StoreTestSupport.withReservedSequences(
                      target, 1, ThreadExecutionControl.STOPPED, tx.now()));
          return null;
        });
    JsonNode stopping = nextJobStatus(collector, "STOPPING");
    assertEquals(baseline.path("thread").path("version"), stopping.path("thread").path("version"));
    assertFalse(stopping.path("jobs").get(0).path("stoppable").asBoolean());
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
  }

  private static JsonNode nextJobStatus(FrameCollector collector, String status) throws Exception {
    for (int i = 0; i < 8; i++) {
      JsonNode event = MAPPER.readTree(collector.nextText());
      JsonNode data = event.path("data");
      if (event.path("name").asText().equals("snapshot")
          && data.path("jobs").size() == 1
          && data.path("jobs").get(0).path("status").asText().equals(status)) {
        return data;
      }
    }
    throw new AssertionError("parent socket did not receive job status " + status);
  }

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
    assertEquals(base, Long.valueOf(base).toString());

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
   * 测试意图：真实 Jetty + PG 上，超出本连接单帧 UTF-8 预算的 Thread 快照不拖垮 socket，而是改发带真实 DTO version 的 {@code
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
      // version 是 ref 顶层字段且取快照 thread.version，不是合成 cursor。
      assertEquals(
          oversizedSnapshot.path("thread").path("version").asText(), ref.path("version").asText());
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
    return createChatSpaceThread(chatSpaces.create(adminId, title).id(), userText);
  }

  private String createChatSpaceThread(Long spaceId, String userText) {
    String title = "event-thread-" + UUID.randomUUID();
    Long environmentId = nextId();
    jdbc.sql(
            """
            insert into environment(id, owner_user_id, name, config)
            values (:id, :owner, :name, '{}'::jsonb)
            """)
        .param("id", environmentId)
        .param("owner", adminId)
        .param("name", title)
        .update();

    Long sessionId = nextId();
    Long threadId = nextId();
    UUID commandId = UUID.randomUUID();
    BranchSettings settings = new BranchSettings(2L, BuiltinExecution.of(11L, null));
    runtime.createSession(
        sessionId,
        threadId,
        title,
        settings,
        null,
        placedSessionId ->
            jdbc.sql(
                    """
                    insert into chat_space_session (group_id,workspace_mode,
                        space_id, session_id, position, environment_id, cwd,
                        created_by_user_id)
                    values ((select id from chat_space_group where space_id=:space and kind='ROOT'), 'EXISTING',:space, :session, 0, :environment, '/workspace', :creator)
                    """)
                .param("space", spaceId)
                .param("session", placedSessionId)
                .param("environment", environmentId)
                .param("creator", adminId)
                .update(),
        AcceptancePreflight.IDENTITY);
    Long head = runtime.findThreadState(threadId).orElseThrow().headEntryId();
    runtime.submitTurn(
        new TurnCommand.Start(
            threadId,
            adminId,
            commandId,
            head,
            null,
            AgentMessage.user(userText),
            new TurnIdentity.AgentRef(settings.agentId(), adminId, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(environmentId, adminId, "/workspace"),
            spaceId),
        AcceptancePreflight.IDENTITY);
    return threadId.toString();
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
      UUID browserSessionId, Long environmentId, UUID viewId, UUID claimId) {
    return """
        {"type":"ide-use","browserSessionId":"%s","revision":"1","publicKey":"%s","views":[
          {"environmentId":"%s","viewId":"%s","claimId":"%s","bindingEpoch":"9"}]}
        """
        .formatted(browserSessionId, "A".repeat(43), environmentId, viewId, claimId);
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

    private String nextHeartbeat() throws InterruptedException {
      String message = pollText(25_000);
      assertTrue(
          message != null, "expected heartbeat within advertised interval and scheduling margin");
      return message;
    }

    private String nextText() throws Exception {
      return client.nextText();
    }

    private boolean awaitEventsEnd() throws InterruptedException {
      return client.awaitEventsEnd(10, TimeUnit.SECONDS);
    }
  }
}
