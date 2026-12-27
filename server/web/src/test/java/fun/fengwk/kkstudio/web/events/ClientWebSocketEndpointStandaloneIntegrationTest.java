package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.ide.IdeAutoConfiguration;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.mux.Frame;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.platform.PlatformAutoConfiguration;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.relay.FileGrants;
import fun.fengwk.kkstudio.platform.orchestration.relay.RelayRouter;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisAutoConfiguration;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliAutoConfiguration;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.StudioAccountFilter;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Exercises the real Jetty endpoint without booting the database-backed application fixture. */
class ClientWebSocketEndpointStandaloneIntegrationTest {

  private static final String TOKEN = "standalone-test-session";
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(
          UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), StudioRole.ADMIN);
  private static final UUID INTERACTION_ROOT =
      UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private static ServletWebServerApplicationContext context;
  private static int port;
  private static ApplicationEventHub hub;

  @BeforeAll
  static void startJetty() {
    context =
        (ServletWebServerApplicationContext)
            SpringApplication.run(TestApplication.class, "--server.port=0");
    port = context.getWebServer().getPort();
    hub = context.getBean(ApplicationEventHub.class);
  }

  @AfterAll
  static void stopJetty() {
    if (context != null) {
      context.close();
    }
  }

  @Test
  void authenticatedMuxSubscriptionStreamsSignalAndRejectsUnsupportedStreamWithoutClosingCarrier()
      throws Exception {
    AtomicReference<ApplicationEventHub.Sink> sink = new AtomicReference<>();
    ApplicationEventHub.Subscription subscription = mock(ApplicationEventHub.Subscription.class);
    doAnswer(
            invocation -> {
              sink.set(invocation.getArgument(1));
              return subscription;
            })
        .when(hub)
        .subscribe(any(), any(), any());

    try (MuxWebSocketTestClient socket = connect(TOKEN, origin())) {
      assertEquals("connected", MAPPER.readTree(socket.nextText()).path("type").asText());
      socket
          .sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}", true)
          .get(10, TimeUnit.SECONDS);
      JsonNode ack = MAPPER.readTree(socket.nextText());
      assertEquals("subscribed", ack.path("type").asText());
      assertEquals("0", ack.path("cursor").asText());
      assertTrue(sink.get() != null, "valid subscription must reach the event hub");

      sink.get().accept(new ApplicationEventHub.Signal.InteractionsChanged(INTERACTION_ROOT));
      JsonNode event = MAPPER.readTree(socket.nextText());
      assertEquals("event", event.path("type").asText());
      assertEquals("changed", event.path("name").asText());
      assertEquals(INTERACTION_ROOT.toString(), event.path("data").path("rootThreadId").asText());

      MuxException unsupported =
          assertThrows(
              MuxException.class, () -> socket.openStream("unsupported").awaitAcknowledgment());
      assertEquals(MuxException.UNSUPPORTED_STREAM_TYPE, unsupported.code());
      socket.openStream("events").awaitAcknowledgment();
    }
  }

  @Test
  void splitEventPrefixUsesBufferedMuxReadsAndReturnsCreditInOneUpdate() throws Exception {
    var subscribed = new CountDownLatch(1);
    var releaseSubscribe = new CountDownLatch(1);
    var unsubscribed = new CountDownLatch(1);
    var subscription = mock(ApplicationEventHub.Subscription.class);
    doAnswer(
            call -> {
              unsubscribed.countDown();
              return null;
            })
        .when(subscription)
        .close();
    doAnswer(
            call -> {
              subscribed.countDown();
              assertTrue(releaseSubscribe.await(10, TimeUnit.SECONDS));
              return subscription;
            })
        .when(hub)
        .subscribe(any(), any(), any());
    var credits = new LinkedBlockingQueue<Integer>();
    byte[] subscribe = subscriptionJson("subscribe");
    byte[] unsubscribe = subscriptionJson("unsubscribe");
    byte[] messages =
        ByteBuffer.allocate(2 * Integer.BYTES + subscribe.length + unsubscribe.length)
            .putInt(subscribe.length)
            .put(subscribe)
            .putInt(unsubscribe.length)
            .put(unsubscribe)
            .array();

    try (var socket =
        MuxWebSocketTestClient.connect(
            HttpClient.newHttpClient(),
            endpoint(),
            "studio_session=" + TOKEN,
            origin(),
            frame -> {
              if (frame.type() == Frame.Type.WINDOW_UPDATE && frame.streamId() != 0) {
                credits.add(ByteBuffer.wrap(frame.payload()).getInt());
              }
            })) {
      try {
        assertEquals("connected", MAPPER.readTree(socket.nextText()).path("type").asText());

        // Wait for credit on the first byte before sending a split prefix and the following
        // message together. Subscribe is held so only reading ahead can credit the second message.
        socket.sendRawEventBytes(new byte[] {messages[0]});
        assertEquals(1, credits.poll(5, TimeUnit.SECONDS));
        socket.sendRawEventBytes(Arrays.copyOfRange(messages, 1, messages.length));
        assertTrue(subscribed.await(5, TimeUnit.SECONDS));
        assertEquals(messages.length - 1, credits.poll(5, TimeUnit.SECONDS));
      } finally {
        releaseSubscribe.countDown();
      }
      assertEquals("subscribed", MAPPER.readTree(socket.nextText()).path("type").asText());
      assertTrue(
          unsubscribed.await(5, TimeUnit.SECONDS), "the buffered unsubscribe must be handled");
    }
  }

  @Test
  void unauthenticatedAndCrossOriginHandshakeAreRejected() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    URI endpoint = endpoint();
    assertHandshakeRejected(client, endpoint, null, origin(), 401);
    assertHandshakeRejected(client, endpoint, TOKEN, "http://localhost:" + port, 403);
  }

  @Test
  void clientFrameLargerThanOutboundBudgetIsStillAccepted() throws Exception {
    try (MuxWebSocketTestClient socket = connect(TOKEN, origin())) {
      assertEquals("connected", MAPPER.readTree(socket.nextText()).path("type").asText());
      String body = "\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}";
      int maxBody = 2 * 1024 * 1024 - 4;
      String exactMaxFrame = "{" + " ".repeat(maxBody - body.length() - 2) + body + "}";
      assertEquals(maxBody, exactMaxFrame.getBytes(StandardCharsets.UTF_8).length);
      socket.sendText(exactMaxFrame, true).get(10, TimeUnit.SECONDS);
      assertEquals("subscribed", MAPPER.readTree(socket.nextText()).path("type").asText());

      socket.sendRawEventBytes(ByteBuffer.allocate(4).putInt(maxBody + 1).array());
      assertEquals("INVALID_FRAME", MAPPER.readTree(socket.nextText()).path("code").asText());
      assertTrue(socket.awaitEventsEnd(10, TimeUnit.SECONDS));
    }
  }

  @Test
  void malformedLengthEndsEventsStreamButKeepsMuxCarrierAlive() throws Exception {
    try (MuxWebSocketTestClient socket = connect(TOKEN, origin())) {
      socket.sendRawEventBytes(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff});
      assertTrue(
          socket.awaitEventsEnd(10, TimeUnit.SECONDS),
          "an invalid unsigned event length must terminate only the events stream");
      MuxException unsupported =
          assertThrows(
              MuxException.class, () -> socket.openStream("unsupported").awaitAcknowledgment());
      assertEquals(MuxException.UNSUPPORTED_STREAM_TYPE, unsupported.code());
    }
  }

  // Revoked login is a carrier-level failure, unlike an application protocol error.
  @Test
  void revokedLoginClosesCarrierInsteadOfSendingTerminalEvent() throws Exception {
    StudioAccountService accounts = context.getBean(StudioAccountService.class);
    try (MuxWebSocketTestClient socket = connect(TOKEN, origin())) {
      assertEquals("connected", MAPPER.readTree(socket.nextText()).path("type").asText());
      when(accounts.authenticate(TOKEN)).thenReturn(Optional.empty());
      socket.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}");
      assertEquals(
          new MuxWebSocketTestClient.SocketClose(4001, "NOT_AUTHENTICATED"),
          socket.awaitSocketClose(10, TimeUnit.SECONDS));
      assertTrue(socket.awaitEventsEnd(10, TimeUnit.SECONDS));
    } finally {
      when(accounts.authenticate(TOKEN)).thenReturn(Optional.of(PRINCIPAL));
    }
  }

  private static byte[] subscriptionJson(String type) {
    return ("{\"type\":\"" + type + "\",\"resource\":{\"kind\":\"interactions\"}}")
        .getBytes(StandardCharsets.UTF_8);
  }

  private MuxWebSocketTestClient connect(String token, String origin) throws Exception {
    return MuxWebSocketTestClient.connect(
        HttpClient.newHttpClient(),
        endpoint(),
        token == null ? null : "studio_session=" + token,
        origin);
  }

  private URI endpoint() {
    return URI.create("ws://127.0.0.1:" + port + ClientWebSocketHandler.PATH);
  }

  private String origin() {
    return "http://127.0.0.1:" + port;
  }

  private static void assertHandshakeRejected(
      HttpClient client, URI endpoint, String token, String origin, int status) throws Exception {
    var builder = client.newWebSocketBuilder().header("Origin", origin);
    if (token != null) {
      builder.header("Cookie", "studio_session=" + token);
    }
    var rejected =
        assertThrows(
            ExecutionException.class,
            () ->
                builder
                    .buildAsync(endpoint, new WebSocket.Listener() {})
                    .get(10, TimeUnit.SECONDS));
    assertEquals(
        status, ((WebSocketHandshakeException) rejected.getCause()).getResponse().statusCode());
  }

  @TestConfiguration(proxyBeanMethods = false)
  @EnableAutoConfiguration(
      exclude = {
        DataSourceAutoConfiguration.class,
        FlywayAutoConfiguration.class,
        PlatformAutoConfiguration.class,
        IdeAutoConfiguration.class,
        MiniMaxMavisAutoConfiguration.class,
        OpenCliAutoConfiguration.class
      })
  @Import({
    ClientWebSocketConfiguration.class,
    ClientWebSocketHandler.class,
    StudioAccountFilter.class,
    StudioAccountHandshakeInterceptor.class,
    ProblemAdvice.class
  })
  static class TestApplication {

    @Bean
    StudioAccountService accounts() {
      StudioAccountService accounts = mock(StudioAccountService.class);
      when(accounts.authenticate(TOKEN)).thenReturn(Optional.of(PRINCIPAL));
      return accounts;
    }

    @Bean
    NotificationBus notifications() {
      return mock(NotificationBus.class);
    }

    @Bean
    MessageService messages() {
      return mock(MessageService.class);
    }

    @Bean
    ApplicationEventHub eventHub() {
      ApplicationEventHub hub = mock(ApplicationEventHub.class);
      return hub;
    }

    @Bean
    EventFrameCodec eventFrameCodec() {
      return new EventFrameCodec(new RealtimeEventJsonCodec(), JsonMapper.builder().build());
    }

    @Bean
    @Qualifier("nodeInstanceId")
    UUID nodeInstanceId() {
      return UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
    }

    @Bean
    IdeBrowserUseRegistry browserUseRegistry() {
      return new IdeBrowserUseRegistry((environmentId, identity) -> {});
    }

    @Bean(name = "applicationEventHeartbeatScheduler", destroyMethod = "shutdownNow")
    ScheduledExecutorService heartbeatScheduler() {
      return new ScheduledThreadPoolExecutor(1);
    }

    @Bean
    Supplier<ApplicationEventSettings> applicationEventSettingsProvider() {
      return () -> new ApplicationEventSettings(16, 4096, 10_000, 20_000);
    }

    @Bean
    HarnessVisibility harnessVisibility() {
      HarnessVisibility visibility = mock(HarnessVisibility.class);
      when(visibility.canReadExecutionRoot(any(), any())).thenReturn(true);
      return visibility;
    }

    @Bean
    FileGrants fileGrants() {
      return mock(FileGrants.class);
    }

    @Bean
    RelayRouter relayRouter() {
      return mock(RelayRouter.class);
    }

    @Bean
    ChatSpaceTreeEventPublisher chatSpaceTreeEventPublisher() {
      return mock(ChatSpaceTreeEventPublisher.class);
    }

    @Bean
    ThreadTreeEventPublisher threadTreeEventPublisher() {
      return mock(ThreadTreeEventPublisher.class);
    }

    @Bean("applicationEventTreeExecutor")
    Executor applicationEventTreeExecutor() {
      return Runnable::run;
    }

    @Bean
    SpaceAccess chatSpaceAccess() {
      return mock(SpaceAccess.class);
    }
  }
}
