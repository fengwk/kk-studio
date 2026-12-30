package fun.fengwk.kkstudio.web.events;

import static fun.fengwk.kkstudio.web.events.EventTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_MOCKS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.platform.orchestration.relay.RelayRouter;
import fun.fengwk.kkstudio.studio.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.EventStreamSender.Result;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** ClientWebSocketHandler events state: authorization, refresh, snapshots, and cleanup. */
class ClientWebSocketHandlerTest {

  private static final Long ACTOR = 909L;
  private static final Long THREAD = 1L;
  private static final Long BASE = 2L;
  private static final UUID EVENT_NODE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final Long IDE_ENVIRONMENT = 56294995342131L;
  private static final UUID IDE_DOCUMENT = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID IDE_VIEW = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID IDE_CLAIM = UUID.fromString("66666666-6666-6666-6666-666666666666");
  private static final ResourceKey THREAD_KEY = new ResourceKey(ResourceKind.THREAD, THREAD);
  private static final ResourceKey CHAT_SPACE_KEY = new ResourceKey(ResourceKind.CHAT_SPACE, 2L);
  private static final ResourceKey THREAD_TREE_KEY =
      new ResourceKey(ResourceKind.THREAD_TREE, THREAD);
  private static final int DEFAULT_SENDER_CAPACITY = 512;

  // 测试 fixture 显式提供事件软策略：只注入发送队列容量以驱动 backpressure，
  // 其余维度取仓库默认值（与 SystemSettings.Advanced 默认一致）。
  private static final long TEST_MAX_BYTES = 2L * 1024 * 1024;
  private static final long TEST_SEND_TIMEOUT_MILLIS = 10_000L;
  private static final long TEST_HEARTBEAT_INTERVAL_MILLIS = 20_000L;

  private NotificationInvalidationSource threadSnapshotSource;
  private HarnessChangeNotifications harnessChanges;
  private RealtimeEventSource realtimeSource;
  private RealtimeSubscriptionService realtimeSubscriptions;
  private NotificationInvalidationSource environmentChangeSource;
  private ApplicationEventHub hub;
  private ChatSpaceNotifications chatSpaceNotifications;
  private SpaceAccess chatSpaceAccess;
  private HarnessVisibility harnessVisibility;
  private IdeBrowserUseRegistry browserUseRegistry;
  private ClientWebSocketHandler handler;
  private ClientEventConnection connection;
  private EventStreamSender sender;
  private SentRecorder recorder;
  private AtomicLong nowNanos;
  private StudioAccountService accounts;
  private RelayRouter relays;
  private ScheduledExecutorService heartbeatScheduler;
  private ScheduledExecutorService snapshotScheduler;
  private HarnessThreadService treeThreadService;
  private ThreadTreeEventPublisher threadTreePublisher;
  private final SpaceRelations relations = mock(SpaceRelations.class);
  private ChatSpaceTreeProjection directoryProjection;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    harnessChanges = mock(HarnessChangeNotifications.class);
    threadSnapshotSource = mock(NotificationInvalidationSource.class);
    when(harnessChanges.threadSnapshots()).thenReturn(threadSnapshotSource);
    realtimeSource = mock(RealtimeEventSource.class);
    realtimeSubscriptions = mock(RealtimeSubscriptionService.class);
    environmentChangeSource = mock(NotificationInvalidationSource.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn((AutoCloseable) () -> {});
    when(environmentChangeSource.subscribe(any(), any())).thenReturn(() -> {});
    chatSpaceNotifications = spy(new ChatSpaceNotifications());
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
            () -> 512,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            chatSpaceNotifications,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    browserUseRegistry = new IdeBrowserUseRegistry((environmentId, identity) -> {});
    nowNanos = new AtomicLong(1_000_000_000L);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
  }

  private static ThreadEnvironmentIndex index() {
    return new ThreadEnvironmentIndex(
        new NotificationInvalidationHub(), (id, snapshot) -> Set.of());
  }

  private static Runnable subscribed(AutoCloseable handle) {
    return () -> {
      try {
        handle.close();
      } catch (Exception error) {
        throw new IllegalStateException("cannot close subscription", error);
      }
    };
  }

  @AfterEach
  void tearDown() {
    if (heartbeatScheduler != null) {
      heartbeatScheduler.shutdownNow();
    }
    if (snapshotScheduler != null) {
      snapshotScheduler.shutdownNow();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"ws://localhost/ws/client", "ws://localhost/ws/client?build=old"})
  void buildMismatchClosesSocket(String uri) {
    var webSocketSession = mock(NativeWebSocketSession.class);
    var nativeSession = mock(Session.class);
    when(webSocketSession.getNativeSession()).thenReturn(nativeSession);
    when(webSocketSession.getUri()).thenReturn(URI.create(uri));

    handler.afterConnectionEstablished(webSocketSession);

    verify(nativeSession)
        .close(
            ClientWebSocketHandler.STUDIO_VERSION_CHANGED_CLOSE_CODE,
            "STUDIO_VERSION_CHANGED",
            Callback.NOOP);
    verify(webSocketSession, never()).getAttributes();
  }

  /** 用给定 sender 容量重建 handler 与 recorder mock（容量小可驱动 backpressure 路径）。 */
  private void rebuildHandler(int capacity) throws Exception {
    rebuildHandler(capacity, TEST_MAX_BYTES);
  }

  private void rebuildHandler(int capacity, long maxBytes) throws Exception {
    rebuildHandler(capacity, maxBytes, Runnable::run);
  }

  private void rebuildHandler(int capacity, long maxBytes, Executor treeExecutor) throws Exception {
    if (heartbeatScheduler != null) {
      heartbeatScheduler.shutdownNow();
    }
    heartbeatScheduler = spy(new ScheduledThreadPoolExecutor(1));
    doReturn(mock(ScheduledFuture.class))
        .when(heartbeatScheduler)
        .scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
    directoryProjection = mock(ChatSpaceTreeProjection.class);
    accounts = mock(StudioAccountService.class);
    treeThreadService = mock(HarnessThreadService.class);
    when(treeThreadService.getTree(any(StudioPrincipal.class), any(Long.class)))
        .thenReturn(List.of());
    threadTreePublisher =
        new ThreadTreeEventPublisher(treeThreadService, JsonMapper.builder().build());
    var principal = new StudioPrincipal(ACTOR, StudioRole.ADMIN);
    when(accounts.authenticate("test-session")).thenReturn(Optional.of(principal));
    chatSpaceAccess = mock(SpaceAccess.class);
    harnessVisibility = mock(HarnessVisibility.class);
    when(harnessVisibility.visibleThreads(any(), any()))
        .thenAnswer(
            invocation -> {
              Collection<?> threadIds = invocation.getArgument(1);
              Long threadId = (Long) threadIds.iterator().next();
              return Collections.singletonMap(
                  threadId,
                  new HarnessVisibility.VisibleThread(
                      new ThreadRoot(threadId, threadId, threadId, ThreadKind.USER), null));
            });
    when(chatSpaceAccess.isMember(any(), any())).thenReturn(true);
    relays = mock(RelayRouter.class);
    handler =
        new ClientWebSocketHandler(
            hub,
            testCodec(),
            () ->
                new ApplicationEventSettings(
                    capacity, maxBytes, TEST_SEND_TIMEOUT_MILLIS, TEST_HEARTBEAT_INTERVAL_MILLIS),
            EVENT_NODE,
            browserUseRegistry,
            heartbeatScheduler,
            nowNanos::get,
            accounts,
            chatSpaceAccess,
            harnessVisibility,
            relays,
            new ChatSpaceTreeEventPublisher(directoryProjection, relations),
            threadTreePublisher,
            treeExecutor,
            Runnable::run);
    recorder = new SentRecorder(capacity, maxBytes);
    sender = recorder.sender;
    connection = null;
  }

  private ClientEventConnection openEvents() {
    StudioPrincipal principal = new StudioPrincipal(ACTOR, StudioRole.ADMIN);
    return openEvents("test-session", principal, recorder);
  }

  private ClientEventConnection openEvents(
      String token, StudioPrincipal principal, SentRecorder sentRecorder) {
    return handler.openEvents(
        token,
        principal,
        new ApplicationEventSettings(
            sentRecorder.capacity,
            sentRecorder.maxBytes,
            TEST_SEND_TIMEOUT_MILLIS,
            TEST_HEARTBEAT_INTERVAL_MILLIS),
        sentRecorder.sender,
        state -> {
          state.close();
          sentRecorder.loginRequired = true;
        });
  }

  private void handleMessage(String payload) {
    connection.handle(payload, request -> {}, ignored -> {});
  }

  private static String textMessage(String payload) {
    return payload;
  }

  private static String releaseVersion() throws IOException {
    try (var resource = NodeMuxConnections.class.getResourceAsStream("release-version.txt")) {
      if (resource == null) {
        throw new IOException("Missing generated Studio release version");
      }
      return new String(resource.readAllBytes(), StandardCharsets.UTF_8).strip();
    }
  }

  // 意图：验证 /ws/client 传输层关闭 Jetty 默认 30s 空闲超时，由 MuxSession 的心跳与读超时统一负责保活。
  @Test
  void clientTransportDisablesJettyIdleTimeout() {
    var socket = mock(Session.class);
    new ClientWebSocketTransport(socket, TEST_SEND_TIMEOUT_MILLIS);
    verify(socket).setIdleTimeout(Duration.ZERO);
  }

  private enum RelayAuthCheck {
    FILE_GRANT,
    ACTIVE_RELAY
  }

  @ParameterizedTest
  @EnumSource(RelayAuthCheck.class)
  @Timeout(15)
  void relayAuthFailureRevokesAllEventsStateBeforeClosingCarrier(RelayAuthCheck check)
      throws Exception {
    var released = new AtomicBoolean();
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenReturn(subscribed(() -> released.set(true)));
    var identities = new ArrayList<ConnectionIdentity>();
    var stateAtClose = new CompletableFuture<Boolean>();
    var relayAuth = new CompletableFuture<BooleanSupplier>();
    doAnswer(
            invocation -> {
              relayAuth.complete(invocation.getArgument(2));
              return null;
            })
        .when(relays)
        .serve(any(), any(), any());
    var session = mock(NativeWebSocketSession.class);
    var serverSocket = mock(Session.class);
    var clientSocket = mock(Session.class);
    var client = new ClientWebSocketTransport(clientSocket, TEST_SEND_TIMEOUT_MILLIS);
    when(session.getId()).thenReturn("browser");
    when(session.getUri())
        .thenReturn(URI.create("ws://localhost/ws/client?build=" + releaseVersion()));
    when(session.getNativeSession()).thenReturn(serverSocket);
    when(session.getAttributes())
        .thenReturn(
            Map.of(
                StudioAccountHandshakeInterceptor.TOKEN_ATTRIBUTE,
                "test-session",
                StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                new StudioPrincipal(ACTOR, StudioRole.ADMIN)));
    doAnswer(
            invocation -> {
              handler.handleBinaryMessage(
                  session, new BinaryMessage(invocation.<ByteBuffer>getArgument(0)));
              invocation.<Callback>getArgument(1).succeed();
              return null;
            })
        .when(clientSocket)
        .sendBinary(any(), any());
    doAnswer(
            invocation -> {
              client.receive(invocation.getArgument(0));
              invocation.<Callback>getArgument(1).succeed();
              return null;
            })
        .when(serverSocket)
        .sendBinary(any(), any());
    doAnswer(
            invocation -> {
              // Observe at the close call itself: cleanup must be done by then, not only in the
              // events-loop finally.
              stateAtClose.complete(
                  released.get()
                      && identities.stream()
                          .noneMatch(identity -> browserUseRegistry.usage(identity).isPresent()));
              return null;
            })
        .when(serverSocket)
        .close(eq(4001), eq("NOT_AUTHENTICATED"), any());

    handler.afterConnectionEstablished(session);
    try (var mux = MuxSession.plaintext(client, true)) {
      MuxStream events = mux.open("events", 1, new byte[0]);
      MuxStream sibling = mux.open("events", 1, new byte[0]);
      for (MuxStream stream : List.of(events, sibling)) {
        stream.awaitAcknowledgment();
        var input = new DataInputStream(stream.input());
        JsonNode connected = readEvent(input);
        var identity =
            new ConnectionIdentity(
                EVENT_NODE, UUID.fromString(connected.path("connectionId").asText()));
        identities.add(identity);
        sendEvent(stream, subscribeFrame(THREAD));
        assertEquals("subscribed", readEvent(input).path("type").asText());
        sendEvent(stream, ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L));
        assertEquals("ide-use-accepted", readEvent(input).path("type").asText());
        assertTrue(browserUseRegistry.usage(identity).isPresent());
      }
      if (check != RelayAuthCheck.FILE_GRANT) {
        mux.open("relay", 1, new byte[0]);
        assertTrue(relayAuth.get(5, TimeUnit.SECONDS).getAsBoolean());
      }
      when(accounts.authenticate("test-session")).thenReturn(Optional.empty());
      String key = RelayTypes.encodePublicKey(new byte[32]);
      switch (check) {
        case FILE_GRANT -> sendEvent(
            events,
            """
            {"type":"file-grant","mode":"read","requestId":"%s","chatSpaceId":"%s",
             "publicKey":"%s","operationId":"%s","receiptId":"%s"}
            """
                .formatted(IDE_DOCUMENT, BASE, key, IDE_CLAIM, BASE));
        case ACTIVE_RELAY -> assertFalse(relayAuth.get(5, TimeUnit.SECONDS).getAsBoolean());
      }
      assertTrue(stateAtClose.get(5, TimeUnit.SECONDS), "4001 preceded revocation");
    } finally {
      handler.shutdown();
    }
  }

  private static void sendEvent(MuxStream stream, String json) throws IOException {
    byte[] payload = json.getBytes(StandardCharsets.UTF_8);
    stream
        .output()
        .write(
            ByteBuffer.allocate(Integer.BYTES + payload.length)
                .putInt(payload.length)
                .put(payload)
                .array());
  }

  private static JsonNode readEvent(DataInputStream input) throws IOException {
    return JsonMapper.builder().build().readTree(input.readNBytes(input.readInt()));
  }

  @Test
  void activationEnqueuesBufferedSignalsBeforeConcurrentLiveDelivery() throws Exception {
    hub = spy(hub);
    var local = new CompletableFuture<ApplicationEventLocalSubscription>();
    doAnswer(
            invocation -> {
              var handle = (ApplicationEventLocalSubscription) invocation.callRealMethod();
              handle.deliver(new Signal.ThreadSnapshot(versionedSnapshot(4L, "frame")));
              handle.deliver(new Signal.ThreadSnapshot(versionedSnapshot(5L, "frame")));
              local.complete(handle);
              return handle;
            })
        .when(hub)
        .subscribe(eq(THREAD_KEY), any(), nullable(Long.class));
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    connection = openEvents();
    var codec = testCodec();
    String first =
        encoded(codec.event(THREAD_KEY, new Signal.ThreadSnapshot(versionedSnapshot(4L, "frame"))));
    String second =
        encoded(codec.event(THREAD_KEY, new Signal.ThreadSnapshot(versionedSnapshot(5L, "frame"))));
    String live =
        encoded(codec.event(THREAD_KEY, new Signal.ThreadSnapshot(versionedSnapshot(6L, "frame"))));
    var draining = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              draining.countDown();
              assertTrue(resume.await(5, TimeUnit.SECONDS));
              return recorder.enqueue(first, invocation.getArgument(1));
            })
        .when(sender)
        .enqueueEvent(
            argThat(writer -> writer != null && first.equals(encoded(writer))),
            any(BooleanSupplier.class));

    try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> subscribe =
          worker.submit(
              () ->
                  connection.handle(
                      """
          {"type":"subscribe","resource":{"kind":"thread","id":"%s"}}
          """
                          .formatted(THREAD),
                      request -> {},
                      ignored -> {}));
      assertTrue(draining.await(5, TimeUnit.SECONDS));
      var liveDelivery =
          new FutureTask<Void>(
              () -> {
                local.get().deliver(new Signal.ThreadSnapshot(versionedSnapshot(6L, "frame")));
                return null;
              });
      Thread producer = Thread.ofPlatform().start(liveDelivery);
      try {
        // Without the caller lock, the live signal would enter the queue mid-drain.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (producer.getState() != Thread.State.WAITING
            && !liveDelivery.isDone()
            && System.nanoTime() < deadline) {
          Thread.sleep(1);
        }
        assertEquals(Thread.State.WAITING, producer.getState());
      } finally {
        resume.countDown();
      }
      subscribe.get(5, TimeUnit.SECONDS);
      liveDelivery.get(5, TimeUnit.SECONDS);
    }
    recorder.complete(0);
    recorder.complete(1);
    recorder.complete(2);
    assertTrue(recorder.sent.getFirst().contains("subscribed"));
    assertEquals(List.of(first, second, live), recorder.sent.subList(1, 4));
  }

  // An expired LoginSession closes the carrier without waiting for an events terminal frame.
  @Test
  void periodicAuthenticationClosesCarrierWithoutClientTraffic() throws Exception {
    connection = openEvents();
    when(accounts.authenticate("test-session")).thenReturn(Optional.empty());
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();
    assertTrue(recorder.loginRequired);
    assertTrue(recorder.sent.isEmpty());
  }

  /**
   * A failing authentication check closes only its connection and releases its application state.
   */
  @Test
  void heartbeatTickIsolatesAuthenticationFailureBetweenConnections() throws Exception {
    AutoCloseable brokenSubscription = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(brokenSubscription));
    Long healthyUserId = 206414982921147L;
    StudioPrincipal brokenPrincipal = new StudioPrincipal(ACTOR, StudioRole.ADMIN);
    StudioPrincipal healthyPrincipal = new StudioPrincipal(healthyUserId, StudioRole.USER);
    when(accounts.authenticate("broken-session")).thenReturn(Optional.of(brokenPrincipal));
    when(accounts.authenticate("healthy-session")).thenReturn(Optional.of(healthyPrincipal));

    SentRecorder brokenRecorder = new SentRecorder(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES);
    SentRecorder healthyRecorder = new SentRecorder(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES);
    ClientEventConnection broken = openEvents("broken-session", brokenPrincipal, brokenRecorder);
    ClientEventConnection healthy =
        openEvents("healthy-session", healthyPrincipal, healthyRecorder);
    ConnectionIdentity brokenIdentity = identity(brokenRecorder);
    broken.handle(subscribeFrame(THREAD), request -> {}, ignored -> {});
    broken.handle(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L), request -> {}, ignored -> {});
    assertTrue(browserUseRegistry.usage(brokenIdentity).isPresent());

    when(accounts.authenticate("broken-session"))
        .thenThrow(new IllegalStateException("database unavailable"));
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();

    verify(brokenSubscription).close();
    assertFalse(browserUseRegistry.usage(brokenIdentity).isPresent());
    assertTrue(brokenRecorder.failureFrame.contains("Authentication check failed"));
    assertTrue(healthyRecorder.sent.stream().anyMatch(frame -> frame.contains("heartbeat")));
    healthy.handle(subscribeFrame(THREAD), request -> {}, ignored -> {});
    healthyRecorder.complete(healthyRecorder.sent.size() - 1);
    assertTrue(healthyRecorder.sent.stream().anyMatch(frame -> frame.contains("subscribed")));
  }

  /** 测试意图：周期权限复核抛异常时必须移除未确认订阅并按安全失败关闭连接，绝不只吞异常继续推送。 */
  @Test
  void periodicAuthorizationRecheckExceptionFailsClosedAndReleasesSubscriptions() throws Exception {
    AutoCloseable release = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(release));
    connection = openEvents();
    ConnectionIdentity identity = connectedIdentity();
    handleMessage(textMessage(subscribeFrame(THREAD)));
    recorder.complete(0);
    handleMessage(textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    recorder.complete(1);
    assertTrue(browserUseRegistry.usage(identity).isPresent());

    doThrow(new IllegalStateException("database unavailable"))
        .when(harnessVisibility)
        .visibleThreads(any(), any());
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();

    verify(release).close();
    assertFalse(browserUseRegistry.usage(identity).isPresent());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"SEND_FAILED\",\"message\":\"Authorization check failed\"}",
        recorder.sent.getLast());
    recorder.complete(2);
  }

  @Test
  void demotedAccountKeepsInteractionsSubscription() throws Exception {
    AutoCloseable releaseInteractions = mock(AutoCloseable.class);
    Runnable releaseEnvironments = mock(Runnable.class);
    NotificationInvalidationSource interactionSource = mock(NotificationInvalidationSource.class);
    when(harnessChanges.interactions()).thenReturn(interactionSource);
    when(interactionSource.subscribe(any(), any())).thenReturn(subscribed(releaseInteractions));
    when(environmentChangeSource.subscribe(any(), any())).thenReturn(releaseEnvironments);
    connection = openEvents();
    var interactions =
        textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}");
    handleMessage(interactions);
    recorder.complete(0);
    handleMessage(textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"environments\"}}"));
    recorder.complete(1);
    verify(releaseInteractions, never()).close();
    verify(releaseEnvironments, never()).run();

    when(accounts.authenticate("test-session"))
        .thenReturn(Optional.of(new StudioPrincipal(ACTOR, StudioRole.USER)));
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();
    verify(releaseInteractions, never()).close();
    verify(releaseEnvironments, never()).run();
    recorder.complete(2);
    int sentBeforeDuplicateSubscribe = recorder.sent.size();
    handleMessage(interactions);
    assertEquals(sentBeforeDuplicateSubscribe, recorder.sent.size());
  }

  @Test
  void workbenchHintsBindAuthenticatedUserAndForceInitialReload() throws Exception {
    connection = openEvents();
    handleMessage(
        textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"workbench-tabs\"}}"));
    recorder.complete(0);
    String changed =
        "{\"type\":\"event\",\"resource\":{\"kind\":\"workbench-tabs\"},\"name\":\"changed\",\"data\":{}}";
    assertEquals(changed, recorder.sent.get(1));
    recorder.complete(1);
    chatSpaceNotifications.tabs.onNotification("910");
    assertEquals(2, recorder.sent.size());
    chatSpaceNotifications.tabs.onNotification(ACTOR.toString());
    assertEquals(changed, recorder.sent.get(2));
  }

  @ParameterizedTest
  @ValueSource(strings = {"interactions", "actor-threads"})
  void queuedRootHintsAreRecheckedBeforeWriting(String resource) throws Exception {
    NotificationInvalidationSource source = mock(NotificationInvalidationSource.class);
    boolean interactions = resource.equals("interactions");
    if (interactions) {
      when(harnessChanges.interactions()).thenReturn(source);
    } else {
      when(harnessChanges.executionTree()).thenReturn(source);
    }
    Runnable release = mock(Runnable.class);
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> events =
        new AtomicReference<>();
    when(source.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              events.set(invocation.getArgument(1));
              return release;
            });
    recorder.deferAdmissions = true;
    connection = openEvents();
    handleMessage(
        textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"" + resource + "\"}}"));

    Long oldRoot = nextId();
    Long newRoot = nextId();
    when(harnessVisibility.canReadExecutionRoot(any(), eq(oldRoot))).thenReturn(false);
    when(harnessVisibility.canReadExecutionRoot(any(), eq(newRoot))).thenReturn(true);
    events.get().accept(new NotificationInvalidationSource.Event.Changed(oldRoot));
    events.get().accept(new NotificationInvalidationSource.Event.Changed(newRoot));

    recorder.drain();
    assertTrue(
        recorder.sent.stream().noneMatch(frame -> frame.contains(oldRoot.toString())),
        recorder.sent.toString());
    var hints =
        recorder.sent.stream().filter(frame -> frame.contains("\"type\":\"event\"")).toList();
    assertEquals(1, hints.size(), "The inaccessible root must not produce even an empty hint");
    assertEquals(interactions, hints.getFirst().contains(newRoot.toString()));
    verify(harnessVisibility).canReadExecutionRoot(any(), eq(oldRoot));
    verify(release, never()).run();
  }

  @Test
  void connectionStartsWithIdentityFrame() throws Exception {
    connection = openEvents();

    JsonNode connected = JsonMapper.builder().build().readTree(recorder.connectedFrame);
    assertFalse(connected.has("version"));
    assertEquals("connected", connected.path("type").asText());
    assertEquals(EVENT_NODE.toString(), connected.path("eventNodeId").asText());
    UUID connectionId = UUID.fromString(connected.path("connectionId").asText());
    // connected 帧声明服务端实际 heartbeat 间隔，客户端据此推导失联预算而非写死默认值。
    assertEquals(
        TEST_HEARTBEAT_INTERVAL_MILLIS, connected.path("heartbeatIntervalMillis").asLong());
    assertTrue(recorder.sent.isEmpty(), "connected must be the first logical frame");
    ConnectionIdentity identity = new ConnectionIdentity(EVENT_NODE, connectionId);
    assertEquals(ACTOR, browserUseRegistry.userId(identity).orElseThrow());
    assertFalse(browserUseRegistry.usage(identity).isPresent());
  }

  @Test
  void ideUseAcceptsIdenticalRevisionAndAtomicallyReplacesHigherRevision() throws Exception {
    connection = openEvents();
    ConnectionIdentity identity = connectedIdentity();

    handleMessage(textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    assertEquals(1, recorder.sent.size());
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", recorder.sent.get(0));
    recorder.complete(0);
    assertEquals(1L, browserUseRegistry.usage(identity).orElseThrow().revision());

    // 同 revision 同内容幂等 ack，不改变登记。
    handleMessage(textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", recorder.sent.get(1));
    recorder.complete(1);

    // 同 revision 不同内容拒绝，但连接保持可用。
    handleMessage(textMessage(ideUseFrame(IDE_DOCUMENT, "1", UUID.randomUUID(), 5L)));
    assertEquals(
        "{\"type\":\"error\",\"code\":\"IDE_USE_REJECTED\",\"message\":\"ide-use revision must"
            + " increase and keep identical content for the same revision\"}",
        recorder.sent.get(2));
    recorder.complete(2);

    handleMessage(textMessage(ideUseFrame(IDE_DOCUMENT, "2", IDE_CLAIM, 6L)));
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"2\",\"intents\":[]}", recorder.sent.get(3));
    recorder.complete(3);
    IdeBrowserUse accepted = browserUseRegistry.usage(identity).orElseThrow();
    assertEquals(2L, accepted.revision());
    assertEquals(6L, accepted.views().getFirst().bindingEpoch());

    // 已固定的 document 不能在同一物理连接上改变。
    handleMessage(textMessage(ideUseFrame(UUID.randomUUID(), "3", IDE_CLAIM, 7L)));
    assertEquals(
        "{\"type\":\"error\",\"code\":\"IDE_USE_REJECTED\",\"message\":\"browserSessionId is fixed for"
            + " this connection\"}",
        recorder.sent.get(4));
  }

  /** ACK 区分名单 revision 与 pending 首次登记 revision；转为绑定后不再回 pending。 */
  @Test
  void usageAckCarriesStableIntentRevisionUntilThePendingBecomesBound() throws Exception {
    connection = openEvents();
    String expected =
        "{\"type\":\"ide-use-accepted\",\"revision\":\"%s\",\"intents\":["
            + "{\"viewId\":\""
            + IDE_VIEW
            + "\",\"claimId\":\""
            + IDE_CLAIM
            + "\",\"intentRevision\":\"7\"}]}";
    for (int i = 0; i < 2; i++) {
      String revision = Integer.toString(7 + i);
      String pending =
          ideUseFrame(IDE_DOCUMENT, revision, IDE_CLAIM, 5L)
              .replace("\"bindingEpoch\":\"5\"", "\"action\":\"create\"");
      handleMessage(textMessage(pending));
      assertEquals(expected.formatted(revision), recorder.sent.get(i));
      recorder.complete(i);
    }

    handleMessage(textMessage(ideUseFrame(IDE_DOCUMENT, "9", IDE_CLAIM, 5L)));
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"9\",\"intents\":[]}", recorder.sent.get(2));
  }

  @Test
  void threadSubscribeAcknowledgesWithZeroCursor() throws Exception {
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));

    JsonNode ack = JsonMapper.builder().build().readTree(recorder.sent.get(0));
    assertEquals("subscribed", ack.path("type").asText());
    assertEquals("0", ack.path("cursor").asText());
    assertEquals(THREAD.toString(), ack.path("resource").path("id").asText());
  }

  @Test
  void threadSubscribeRequiresHarnessVisibility() throws Exception {
    doReturn(Collections.emptyMap()).when(harnessVisibility).visibleThreads(any(), any());
    connection = openEvents();

    handleMessage(textMessage(subscribeFrame(THREAD)));

    assertTrue(recorder.sent.getFirst().contains("RESOURCE_NOT_FOUND"));
    verify(harnessVisibility).visibleThreads(any(), eq(List.of(THREAD)));
    verify(threadSnapshotSource, never()).subscribe(any(), any());
  }

  @Test
  void duplicateSubscribeIsIdempotent() {
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));
    handleMessage(textMessage(subscribeFrame(THREAD)));

    verify(threadSnapshotSource, times(1)).subscribe(any(), any());
    verify(realtimeSource, times(1)).subscribe(any(), any(), any());
  }

  @Test
  void unsubscribeReleasesTheSubscription() throws Exception {
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(versionHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);
    connection = openEvents();

    handleMessage(textMessage(subscribeFrame(THREAD)));
    handleMessage(textMessage(unsubscribeFrame(THREAD)));

    verify(versionHandle).close();
    verify(realtimeHandle).close();
  }

  /** 刷新拒绝时嵌套退订并因背压关闭连接：每个订阅恰好释放一次，其中一个抛异常不影响其余，异常原样传播。 */
  @Test
  void nestedRefreshReleaseIsolatesFailureAndReleasesEachSubscriptionOnce() throws Exception {
    AtomicInteger threadCloses = new AtomicInteger();
    AtomicInteger spaceCloses = new AtomicInteger();
    AssertionError releaseFailure = new AssertionError("release failed");
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenReturn(
            () -> {
              threadCloses.incrementAndGet();
              throw releaseFailure;
            });
    doReturn((Runnable) spaceCloses::incrementAndGet)
        .when(chatSpaceNotifications)
        .subscribeSpace(any(), any());
    rebuildHandler(2);
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));
    handleMessage(textMessage(spaceSubscribeFrame(CHAT_SPACE_KEY.id())));
    assertEquals(1, recorder.pending.size(), "second ack should occupy the queue");
    doReturn(Collections.emptyMap()).when(harnessVisibility).visibleThreads(any(), any());

    AssertionError thrown =
        assertThrows(
            AssertionError.class,
            () ->
                handleMessage(
                    textMessage(
                        "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                            + THREAD
                            + "\"}}")));

    assertSame(releaseFailure, thrown);
    assertEquals(1, threadCloses.get());
    assertEquals(1, spaceCloses.get());
  }

  /** 背压关闭在持锁路径上推迟释放；发布结束事件抛异常时仍须释放全部订阅，并传播首个异常。 */
  @Test
  void backpressureCloseReleasesSubscriptionsWhenPublishConnectionEndedFails() throws Exception {
    AtomicInteger threadCloses = new AtomicInteger();
    AtomicInteger spaceCloses = new AtomicInteger();
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenReturn(subscribed(threadCloses::incrementAndGet));
    doReturn((Runnable) spaceCloses::incrementAndGet)
        .when(chatSpaceNotifications)
        .subscribeSpace(any(), any());
    RuntimeException publishFailure = new RuntimeException("publish failed");
    IdeBrowserUseRegistry registry = mock(IdeBrowserUseRegistry.class);
    when(registry.register(any(), any(), any())).thenReturn(1L);
    when(registry.unregister(any(), anyLong()))
        .thenReturn(List.of(EnvironmentId.parse(IDE_ENVIRONMENT.toString())));
    doThrow(publishFailure).when(registry).publishConnectionEnded(any(), any());
    browserUseRegistry = registry;
    rebuildHandler(2);
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));
    handleMessage(textMessage(spaceSubscribeFrame(CHAT_SPACE_KEY.id())));
    assertEquals(1, recorder.pending.size(), "second ack should occupy the queue");
    doReturn(Collections.emptyMap()).when(harnessVisibility).visibleThreads(any(), any());

    RuntimeException thrown =
        assertThrows(
            RuntimeException.class,
            () ->
                handleMessage(
                    textMessage(
                        "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                            + THREAD
                            + "\"}}")));

    assertSame(publishFailure, thrown);
    assertEquals(1, threadCloses.get());
    assertEquals(1, spaceCloses.get());
  }

  private static String spaceSubscribeFrame(Long spaceId) {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
        + spaceId
        + "\"}}";
  }

  @Test
  void periodicHarnessVisibilityRevocationReleasesThreadSubscription() throws Exception {
    AutoCloseable release = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(release));
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));
    recorder.completeFirst();

    doReturn(Collections.emptyMap()).when(harnessVisibility).visibleThreads(any(), any());
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();

    verify(release).close();
    assertTrue(recorder.sent.getLast().contains("RESOURCE_NOT_FOUND"));
  }

  @Test
  void invalidFrameSendsErrorThenFailsEventsStream() throws Exception {
    connection = openEvents();
    handleMessage(textMessage("{\"op\":\"subscribe\"}"));

    assertEquals(1, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"INVALID_FRAME\",\"message\":\"invalid frame: frame.type"
            + " must be text\"}",
        recorder.sent.get(0));
    assertEquals(recorder.sent.getFirst(), recorder.failureFrame);
  }

  @Test
  void unknownResourceSendsResourceErrorAndKeepsConnectionOpen() throws Exception {
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenThrow(new IllegalArgumentException("unknown thread: " + THREAD));
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));

    assertEquals(1, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not"
            + " found\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"}}",
        recorder.sent.get(0));
    recorder.complete(0);

    // 连接保持：后续合法帧仍被处理。
    doReturn(subscribed(() -> {})).when(threadSnapshotSource).subscribe(any(), any());
    handleMessage(textMessage(subscribeFrame(THREAD)));
    assertEquals(2, recorder.sent.size());
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"cursor\":\"0\"}",
        recorder.sent.get(1));
  }

  @Test
  void visibleChildThreadUsesRootHintsAndProjectionButKeepsRequestedResourceId() throws Exception {
    NotificationInvalidationSource executionTree = mock(NotificationInvalidationSource.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    doReturn(
            Collections.singletonMap(
                THREAD,
                new HarnessVisibility.VisibleThread(
                    new ThreadRoot(THREAD, BASE, BASE, ThreadKind.SUBAGENT), null)))
        .when(harnessVisibility)
        .visibleThreads(any(), any());
    var root = treeNode("root");
    root.setThreadId(BASE.toString());
    var child = treeNode("child");
    child.setParentThreadId(BASE.toString());
    when(treeThreadService.getTree(any(StudioPrincipal.class), eq(BASE)))
        .thenReturn(List.of(root, child));
    connection = openEvents();

    handleMessage(
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));

    assertTrue(recorder.sent.get(0).contains("\"id\":\"" + THREAD + "\""));
    recorder.complete(0);
    JsonNode snapshot = JsonMapper.builder().build().readTree(recorder.sent.get(1));
    assertEquals(THREAD.toString(), snapshot.path("resource").path("id").asText());
    assertEquals(
        BASE.toString(), snapshot.path("data").path("nodes").get(0).path("threadId").asText());
    verify(executionTree).subscribe(eq(BASE), any());
    verify(treeThreadService).getTree(any(StudioPrincipal.class), eq(BASE));
  }

  @Test
  void queuedTreeRefreshCannotProjectOrDeliverAfterResubscribe() throws Exception {
    // 控制树任务执行时机，让旧订阅的刷新在同名新订阅激活后到达。
    var tasks = new ArrayDeque<Runnable>();
    rebuildHandler(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES, tasks::add);
    var executionTree = mock(NotificationInvalidationSource.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    when(treeThreadService.getTree(any(StudioPrincipal.class), eq(THREAD)))
        .thenReturn(List.of(treeNode("root")));
    connection = openEvents();
    String frame =
        "{\"type\":\"%s\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\"" + THREAD + "\"}}";
    for (int i = 0; i < 2; i++) {
      if (i > 0) {
        handleMessage(textMessage(frame.formatted("unsubscribe")));
      }
      handleMessage(textMessage(frame.formatted("subscribe")));
      recorder.complete(2 * i);
      recorder.complete(2 * i + 1);
      handleMessage(textMessage(frame.formatted("refresh")));
    }
    assertEquals(2, tasks.size());
    tasks.remove().run();
    verify(treeThreadService, times(2)).getTree(any(StudioPrincipal.class), eq(THREAD));
    assertEquals(4, recorder.sent.size());
    tasks.remove().run();
    assertEquals(5, recorder.sent.size());
    assertEquals(
        "snapshot",
        JsonMapper.builder().build().readTree(recorder.sent.get(4)).path("name").asText());
  }

  @Test
  void rejectedTreeHintRequestsResyncButRejectedRefreshReportsFailureAndAllowsRetry()
      throws Exception {
    var rejecting = new AtomicBoolean(true);
    rebuildHandler(
        DEFAULT_SENDER_CAPACITY,
        TEST_MAX_BYTES,
        task -> {
          if (rejecting.get()) {
            throw new RejectedExecutionException("saturated");
          }
          task.run();
        });
    var executionTree = mock(NotificationInvalidationSource.class);
    var change = new AtomicReference<Consumer<NotificationInvalidationSource.Event>>();
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              change.set(invocation.getArgument(1));
              return subscribed(() -> {});
            });
    connection = openEvents();
    String frame =
        "{\"type\":\"%s\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\"" + THREAD + "\"}}";
    handleMessage(textMessage(frame.formatted("subscribe")));
    recorder.complete(0);
    recorder.complete(1);

    change.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    var mapper = JsonMapper.builder().build();
    assertEquals("resync", mapper.readTree(recorder.sent.get(2)).path("type").asText());
    recorder.complete(2);
    handleMessage(textMessage(frame.formatted("refresh")));
    var failure = mapper.readTree(recorder.sent.get(3));
    assertEquals("error", failure.path("type").asText());
    assertEquals("TREE_SNAPSHOT_FAILED", failure.path("code").asText());
    assertEquals(
        mapper.readTree(frame.formatted("refresh")).path("resource"), failure.path("resource"));
    recorder.complete(3);

    rejecting.set(false);
    handleMessage(textMessage(frame.formatted("refresh")));
    assertEquals("snapshot", mapper.readTree(recorder.sent.get(4)).path("name").asText());
    verify(treeThreadService, times(2)).getTree(any(StudioPrincipal.class), eq(THREAD));
  }

  @Test
  void threadTreeBaselineFailureIsReportedWithoutResync() throws Exception {
    NotificationInvalidationSource executionTree = mock(NotificationInvalidationSource.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    when(treeThreadService.getTree(any(StudioPrincipal.class), any(Long.class)))
        .thenThrow(new IllegalStateException("projection failed"));
    connection = openEvents();

    handleMessage(
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));

    assertEquals(1, recorder.sent.size());
    assertTrue(recorder.sent.getFirst().contains("\"code\":\"TREE_SNAPSHOT_FAILED\""));
    assertTrue(recorder.sent.getFirst().contains("\"type\":\"error\""));
    assertFalse(recorder.sent.getFirst().contains("\"type\":\"resync\""));
  }

  @Test
  void threadTreeAdmissionRejectsBeforeSubscription() throws Exception {
    NotificationInvalidationSource executionTree = mock(NotificationInvalidationSource.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    hub.close();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
            () -> 512,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {
              throw new IllegalArgumentException("private execution tree");
            },
            new ChatSpaceNotifications(),
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));

    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    connection = openEvents();
    handleMessage(
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertEquals(1, recorder.sent.size());
    assertTrue(recorder.sent.getFirst().contains("RESOURCE_NOT_FOUND"));
    verify(executionTree, never()).subscribe(any(), any());
  }

  @Test
  void onlyOwnerReceivesTrashHintsAndQueuedHintsAreDeniedAfterDemotion() throws Exception {
    var hints = new AtomicReference<Consumer<NotificationInvalidationSource.Event>>();
    doAnswer(
            invocation -> {
              hints.set(invocation.getArgument(1));
              return (Runnable) () -> hints.set(null);
            })
        .when(chatSpaceNotifications)
        .subscribeTrash(eq(THREAD), any());
    connection = openEvents();
    String frame =
        "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space-trash\",\"id\":\""
            + THREAD
            + "\"}}";
    handleMessage(textMessage(frame));
    assertTrue(recorder.sent.get(0).contains("RESOURCE_NOT_FOUND"));
    recorder.complete(0);
    when(relations.membership(THREAD, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    handleMessage(textMessage(frame));
    recorder.complete(1);
    hints.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertTrue(recorder.sent.get(2).contains("\"name\":\"changed\",\"data\":{}"));
    hints.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    when(relations.membership(THREAD, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.MEMBER));
    recorder.complete(2);
    assertTrue(recorder.sent.get(3).contains("RESOURCE_NOT_FOUND"));
    assertNull(hints.get());
  }

  @Test
  void sameSpaceNoticeInvalidatesAnInFlightTrashAdmission() throws Exception {
    var tasks = new ArrayDeque<Runnable>();
    rebuildHandler(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES, tasks::add);
    when(relations.membership(THREAD, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    connection = openEvents();
    handleMessage(
        """
        {"type":"subscribe","resource":{"kind":"chat-space-trash","id":"%s"}}
        """
            .formatted(THREAD));
    recorder.complete(0);

    var role = new AtomicReference<>(SpaceRelations.Role.OWNER);
    var roleRead = new CountDownLatch(1);
    var resumeAdmission = new CountDownLatch(1);
    when(relations.membership(THREAD, ACTOR))
        .thenAnswer(
            ignored -> {
              var observed = role.get();
              roleRead.countDown();
              assertTrue(resumeAdmission.await(5, TimeUnit.SECONDS));
              return Optional.of(observed);
            });
    var trashNotice = new AtomicReference<Consumer<String>>();
    // Capture the production Trash channel alongside the real space fan-out.
    var bus = mock(NotificationBus.class);
    doAnswer(
            call -> {
              trashNotice.set(call.getArgument(1));
              return null;
            })
        .when(bus)
        .subscribe(eq("space_trash_changed"), any(), any());
    chatSpaceNotifications.setNotificationBus(bus);
    chatSpaceNotifications.afterSingletonsInstantiated();

    // The recorder dispatches on enqueue by default; explicitly start queue-head admission
    // on another thread with no connection lock, as the real EventStreamSender does.
    recorder.deferAdmissions = true;
    trashNotice.get().accept(THREAD.toString());
    try (ExecutorService writer = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> send = writer.submit(recorder::drain);
      try {
        assertTrue(roleRead.await(5, TimeUnit.SECONDS), "queued hint did not reach admission");
        chatSpaceNotifications.onNotification(BASE.toString());
        assertTrue(tasks.isEmpty(), "another space must not trigger a Trash access review");
        role.set(SpaceRelations.Role.MEMBER);
        chatSpaceNotifications.onNotification(THREAD.toString());
        assertEquals(1, tasks.size(), "same-space change schedules an access-only review");
      } finally {
        resumeAdmission.countDown();
      }
      send.get(5, TimeUnit.SECONDS);
    }
    assertEquals(2, recorder.sent.size());
    assertTrue(recorder.sent.get(1).contains("RESOURCE_NOT_FOUND"));
    tasks.remove().run();
    trashNotice.get().accept(THREAD.toString());
    assertEquals(2, recorder.sent.size());
    verify(relations, times(4)).membership(THREAD, ACTOR);
  }

  @Test
  void closingWhileReadingTheFirstDirectorySnapshotReleasesTheUpstream() throws Exception {
    var reading = new CountDownLatch(1);
    var resumeRead = new CountDownLatch(1);
    var released = new CountDownLatch(1);
    doReturn((Runnable) released::countDown)
        .when(chatSpaceNotifications)
        .subscribeSpace(eq(THREAD), any());
    when(directoryProjection.project(ACTOR, THREAD))
        .thenAnswer(
            ignored -> {
              reading.countDown();
              assertTrue(resumeRead.await(5, TimeUnit.SECONDS));
              return directory("abandoned baseline");
            });
    connection = openEvents();
    try (ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> subscribe = worker.submit(() -> subscribeDirectory("1"));
      try {
        assertTrue(reading.await(5, TimeUnit.SECONDS));
        worker.submit(connection::close).get(5, TimeUnit.SECONDS);
        assertTrue(
            released.await(1, TimeUnit.SECONDS), "close must not wait on the directory read");
      } finally {
        resumeRead.countDown();
      }
      subscribe.get(5, TimeUnit.SECONDS);
    }
    assertTrue(recorder.sent.isEmpty());
  }

  @Test
  void directoryReadsAfterListeningAndCoalescesHintsDuringProjection() throws Exception {
    var tasks = new ArrayDeque<Runnable>();
    rebuildHandler(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES, tasks::add);
    var second = directory("second");
    when(directoryProjection.project(ACTOR, THREAD))
        .thenAnswer(
            ignored -> {
              chatSpaceNotifications.onNotification(THREAD.toString());
              return directory("initial");
            })
        .thenAnswer(
            ignored -> {
              chatSpaceNotifications.onNotification(THREAD.toString());
              chatSpaceNotifications.onNotification(THREAD.toString());
              return directory("first");
            })
        .thenReturn(second);
    connection = openEvents();
    subscribeDirectory("1");
    assertDirectoryFrame(0, "subscribed", "1");
    recorder.complete(0);
    assertDirectoryEvent(1, "snapshot", "1", "initial");
    recorder.complete(1);
    assertEquals(1, tasks.size());
    tasks.remove().run();
    assertTrue(tasks.isEmpty());
    assertDirectoryEvent(2, "delta", "1", "first");
    recorder.complete(2);
    assertDirectoryEvent(3, "delta", "1", "second");
  }

  @Test
  void directoryInterruptionAndProjectionFailureRequireNewSnapshots() throws Exception {
    var before = directory("before");
    var afterInterruption = directory("after interruption");
    var afterFailure = directory("after failure");
    when(directoryProjection.project(ACTOR, THREAD))
        .thenReturn(before, afterInterruption)
        .thenThrow(new IllegalStateException("projection failed"))
        .thenReturn(afterFailure);
    connection = openEvents();
    subscribeDirectory("1");
    recorder.complete(0);
    recorder.complete(1);
    chatSpaceNotifications.onResync();
    assertDirectoryFrame(2, "resync", "1");
    recorder.complete(2);
    chatSpaceNotifications.onNotification(THREAD.toString());
    verify(directoryProjection, times(1)).project(ACTOR, THREAD);
    subscribeDirectory("2");
    recorder.complete(3);
    assertDirectoryEvent(4, "snapshot", "2", "after interruption");
    recorder.complete(4);
    chatSpaceNotifications.onNotification(THREAD.toString());
    assertDirectoryFrame(5, "resync", "2");
    recorder.complete(5);
    subscribeDirectory("3");
    recorder.complete(6);
    assertDirectoryEvent(7, "snapshot", "3", "after failure");
  }

  @Test
  void oldDirectoryProjectionCannotDeliverAfterResubscribe() throws Exception {
    var tasks = new ArrayDeque<Runnable>();
    rebuildHandler(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES, tasks::add);
    var before = directory("old baseline");
    var late = directory("late old delta");
    var fresh = directory("new baseline");
    when(directoryProjection.project(ACTOR, THREAD))
        .thenReturn(before)
        .thenAnswer(
            ignored -> {
              handleMessage(
                  textMessage(
                      "{\"type\":\"unsubscribe\",\"resource\":" + directoryResource() + "}"));
              subscribeDirectory("2");
              return late;
            })
        .thenReturn(fresh);
    connection = openEvents();
    subscribeDirectory("1");
    recorder.complete(0);
    recorder.complete(1);
    chatSpaceNotifications.onNotification(THREAD.toString());
    tasks.remove().run();
    assertDirectoryFrame(2, "subscribed", "2");
    recorder.complete(2);
    assertDirectoryEvent(3, "snapshot", "2", "new baseline");
    recorder.complete(3);
    assertEquals(4, recorder.sent.size());
  }

  @Test
  void directoryRevocationDiscardsQueuedDeltaAndTerminatesSubscription() throws Exception {
    var before = directory("before");
    var next = directory("must not be sent");
    when(directoryProjection.project(ACTOR, THREAD)).thenReturn(before, next);
    connection = openEvents();
    subscribeDirectory("1");
    recorder.complete(0);
    chatSpaceNotifications.onNotification(THREAD.toString());
    assertEquals(1, recorder.pending.size());
    when(chatSpaceAccess.isMember(ACTOR, THREAD)).thenReturn(false);
    recorder.complete(1);
    assertEquals("RESOURCE_NOT_FOUND", assertDirectoryFrame(2, "error", "1").get("code").asText());
    recorder.complete(2);
    chatSpaceNotifications.onNotification(THREAD.toString());
    assertEquals(3, recorder.sent.size());
    verify(directoryProjection, times(2)).project(ACTOR, THREAD);
  }

  @Test
  void directoryBackpressureClosesInsteadOfSkippingDelta() throws Exception {
    rebuildHandler(2);
    var before = directory("before");
    var first = directory("first");
    var second = directory("second");
    var third = directory("third");
    when(directoryProjection.project(ACTOR, THREAD)).thenReturn(before, first, second, third);
    connection = openEvents();
    subscribeDirectory("1");
    recorder.complete(0);
    recorder.complete(1);
    chatSpaceNotifications.onNotification(THREAD.toString());
    chatSpaceNotifications.onNotification(THREAD.toString());
    assertEquals(1, recorder.pending.size());
    chatSpaceNotifications.onNotification(THREAD.toString());
    assertTrue(connection.isClosed());
    assertTrue(recorder.pending.isEmpty());
    chatSpaceNotifications.onNotification(THREAD.toString());
    verify(directoryProjection, times(4)).project(ACTOR, THREAD);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void oversizedDirectorySwitchesToInvalidationOnlyUntilResubscribed(boolean oversizedBaseline)
      throws Exception {
    rebuildHandler(DEFAULT_SENDER_CAPACITY, 1024);
    var oversized = directory("x".repeat(2048));
    var small = directory("small");
    when(directoryProjection.project(ACTOR, THREAD))
        .thenReturn(
            oversizedBaseline ? oversized : small, oversizedBaseline ? small : oversized, small);
    connection = openEvents();
    subscribeDirectory("1");
    recorder.complete(0);
    int index = 1;
    if (!oversizedBaseline) {
      assertDirectoryEvent(index, "snapshot", "1", "small");
      recorder.complete(index++);
      chatSpaceNotifications.onNotification(THREAD.toString());
    }
    assertDirectoryFrame(index, "snapshot-ref", "1");
    recorder.complete(index++);
    chatSpaceNotifications.onNotification(THREAD.toString());
    assertDirectoryFrame(index, "snapshot-ref", "1");
    recorder.complete(index++);
    verify(directoryProjection, times(oversizedBaseline ? 1 : 2)).project(ACTOR, THREAD);
    subscribeDirectory("2");
    recorder.complete(index++);
    assertDirectoryEvent(index, "snapshot", "2", "small");
  }

  private static ChatSpaceTreeDTO directory(String name) {
    return ChatSpaceTreeEventPublisherTest.tree(
        List.of(new ChatSpaceTreeDTO.Group(THREAD, null, name, 0)), List.of());
  }

  private static String directoryResource() {
    return "{\"kind\":\"chat-space-tree\",\"id\":\"" + THREAD + "\"}";
  }

  private void subscribeDirectory(String id) {
    handleMessage(
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":"
                + directoryResource()
                + ",\"subscriptionId\":\""
                + new UUID(0, Long.parseLong(id))
                + "\"}"));
  }

  private JsonNode assertDirectoryFrame(int index, String type, String id) {
    var frame = JsonMapper.builder().build().readTree(recorder.sent.get(index));
    assertEquals(type, frame.get("type").asText());
    assertEquals(new UUID(0, Long.parseLong(id)).toString(), frame.get("subscriptionId").asText());
    assertFalse(frame.has("cursor"));
    return frame;
  }

  private void assertDirectoryEvent(int index, String name, String id, String groupName) {
    var frame = assertDirectoryFrame(index, "event", id);
    assertEquals(name, frame.get("name").asText());
    var data = frame.get("data");
    assertEquals(groupName, data.get("groups").get(0).get("name").asText());
    assertFalse(data.has("treeVersion"));
    assertFalse(data.has("fromCursor"));
  }

  @Test
  void chatSpaceSubscriptionAndDeliveryRecheckMembership() throws Exception {
    Long spaceId = nextId();
    connection = openEvents();
    handleMessage(textMessage(chatSpaceSubscribeFrame(spaceId)));
    assertTrue(recorder.sent.stream().anyMatch(frame -> frame.contains("\"type\":\"subscribed\"")));
    verify(chatSpaceAccess, times(2)).isMember(ACTOR, spaceId);
    recorder.complete(0);

    chatSpaceNotifications.onNotification(spaceId.toString());
    assertTrue(
        recorder.sent.stream()
            .anyMatch(
                frame ->
                    frame.contains("\"type\":\"event\"")
                        && frame.contains("\"kind\":\"chat-space\"")
                        && frame.contains("\"name\":\"changed\",\"data\":{}")));
    verify(chatSpaceAccess, times(3)).isMember(ACTOR, spaceId);
    recorder.complete(1);

    when(chatSpaceAccess.isMember(ACTOR, spaceId)).thenReturn(false);
    chatSpaceNotifications.onNotification(spaceId.toString());
    assertTrue(
        recorder.sent.stream()
            .anyMatch(
                frame ->
                    frame.contains("\"code\":\"RESOURCE_NOT_FOUND\"")
                        && frame.contains("\"kind\":\"chat-space\"")));
    assertEquals(
        1,
        recorder.sent.stream()
            .filter(
                frame ->
                    frame.contains("\"type\":\"event\"")
                        && frame.contains("\"kind\":\"chat-space\""))
            .count());
    verify(chatSpaceAccess, times(4)).isMember(ACTOR, spaceId);
  }

  @Test
  void refreshRejectsUnsupportedAndUnsubscribedResources() throws Exception {
    connection = openEvents();
    List<String> unsupported =
        List.of(
            "{\"kind\":\"environments\"}",
            "{\"kind\":\"chat-space\",\"id\":\"" + THREAD + "\"}",
            "{\"kind\":\"chat-space-tree\",\"id\":\"" + THREAD + "\"}",
            "{\"kind\":\"chat-spaces\"}");
    int index = 0;
    for (String resource : unsupported) {
      handleMessage(textMessage("{\"type\":\"refresh\",\"resource\":" + resource + "}"));
      assertEquals(index + 1, recorder.sent.size());
      assertTrue(
          recorder.sent.get(index).contains("\"code\":\"INVALID_REFRESH_RESOURCE\""),
          recorder.sent.get(index));
      recorder.complete(index);
      index++;
    }

    handleMessage(
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertEquals(index + 1, recorder.sent.size());
    assertTrue(recorder.sent.get(index).contains("\"code\":\"RESOURCE_NOT_SUBSCRIBED\""));
    assertTrue(recorder.sent.get(index).contains("\"kind\":\"thread-tree\""));
  }

  @Test
  void refreshWithRevokedSessionClosesCarrierWithoutRequestingSnapshot() throws Exception {
    AutoCloseable release = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(release));
    hub = spy(hub);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    connection = openEvents();
    String resource = "{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}";
    handleMessage(textMessage("{\"type\":\"subscribe\",\"resource\":" + resource + "}"));
    recorder.completeFirst();

    // 不推进时钟：下一次正常 refresh 自身必须发现登录已撤销。
    when(accounts.authenticate("test-session")).thenReturn(Optional.empty());
    handleMessage(textMessage("{\"type\":\"refresh\",\"resource\":" + resource + "}"));

    verify(hub, never()).requestThreadSnapshot(any());
    verify(release).close();
    assertTrue(recorder.loginRequired);
    assertTrue(recorder.sent.getLast().contains("subscribed"));
  }

  @Test
  void refreshChecksOnlyItsTargetWithoutPostponingPeriodicRevalidation() throws Exception {
    NotificationInvalidationSource executionTree = mock(NotificationInvalidationSource.class);
    AutoCloseable releaseTree = mock(AutoCloseable.class);
    AutoCloseable releaseSpace = mock(AutoCloseable.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(releaseTree));
    doReturn(subscribed(releaseSpace)).when(chatSpaceNotifications).subscribeSpace(any(), any());
    hub = spy(hub);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    connection = openEvents();
    String tree = "{\"kind\":\"thread-tree\",\"id\":\"" + THREAD + "\"}";
    String space = "{\"kind\":\"chat-space\",\"id\":\"" + CHAT_SPACE_KEY.id() + "\"}";
    handleMessage(textMessage("{\"type\":\"subscribe\",\"resource\":" + tree + "}"));
    recorder.completeFirst();
    assertTrue(recorder.sent.getLast().contains("\"name\":\"snapshot\""));
    recorder.complete(1);
    handleMessage(textMessage("{\"type\":\"subscribe\",\"resource\":" + space + "}"));
    recorder.complete(2);

    // 两项资源都失权，但主动动作只裁决其目标，空闲订阅仍由原周期回收。
    doReturn(Collections.emptyMap()).when(harnessVisibility).visibleThreads(any(), any());
    when(chatSpaceAccess.isMember(ACTOR, CHAT_SPACE_KEY.id())).thenReturn(false);
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(58));
    handleMessage(textMessage("{\"type\":\"refresh\",\"resource\":" + tree + "}"));

    verify(hub, never()).requestThreadTreeSnapshot(any());
    verify(releaseTree).close();
    verify(releaseSpace, never()).close();
    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not found\",\"resource\":"
            + tree
            + "}",
        recorder.sent.getLast());
    recorder.complete(3);
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(2));
    handler.heartbeatTick();
    verify(releaseSpace).close();
    verify(chatSpaceAccess, times(3)).isMember(ACTOR, CHAT_SPACE_KEY.id());
    assertTrue(recorder.sent.getLast().contains("RESOURCE_NOT_FOUND"));
    assertTrue(recorder.sent.getLast().contains(space));
    recorder.complete(4);
    assertTrue(recorder.sent.getLast().contains("\"type\":\"heartbeat\""));
  }

  @Test
  void refreshRequiresExistingSubscriptionAndRequestsTheSharedPublisher() throws Exception {
    NotificationInvalidationSource executionTree = mock(NotificationInvalidationSource.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    hub = spy(hub);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    connection = openEvents();

    handleMessage(
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    recorder.complete(0);
    assertTrue(recorder.sent.get(1).contains("\"name\":\"snapshot\""));
    recorder.complete(1);

    handleMessage(
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertTrue(recorder.sent.get(2).contains("\"name\":\"snapshot\""));
    recorder.complete(2);
    handleMessage(
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));

    verify(hub, times(2)).requestThreadTreeSnapshot(any());
    verify(executionTree).subscribe(any(), any());
    assertEquals(4, recorder.sent.size());
    assertTrue(recorder.sent.get(3).contains("\"name\":\"snapshot\""));
  }

  @Test
  void resyncCallbackSendsResyncFrame() throws Exception {
    AtomicReference<Runnable> resync = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            inv -> {
              resync.set(inv.getArgument(2));
              return (AutoCloseable) () -> {};
            });
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));

    resync.get().run();
    assertEquals(1, recorder.sent.size(), "resync frame must wait behind the in-flight ack");
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    assertEquals(
        "{\"type\":\"resync\",\"resource\":{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}}",
        recorder.sent.get(1));
  }

  @Test
  void heartbeatEnqueuesApplicationEventAndStopsAfterStreamClose() {
    connection = openEvents();

    handler.heartbeatTick();
    assertTrue(recorder.sent.isEmpty());
    nowNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(TEST_HEARTBEAT_INTERVAL_MILLIS));
    handler.heartbeatTick();
    assertEquals(List.of("{\"type\":\"heartbeat\"}"), recorder.sent);

    connection.close();
    nowNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(TEST_HEARTBEAT_INTERVAL_MILLIS));
    handler.heartbeatTick();
    assertEquals(1, recorder.sent.size());
  }

  @Test
  void subscribedThreadRefreshPublishesFullSnapshotWithoutTransportCursor() throws Exception {
    hub.close();
    snapshotScheduler = Executors.newSingleThreadScheduledExecutor();
    List<List<Long>> cursorsSeen = new ArrayList<>();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            Runnable::run,
            (threadId, cursors) -> {
              cursorsSeen.add(cursors);
              return cursors.stream()
                  .map(
                      cursor -> {
                        HarnessThreadDTO thread = new HarnessThreadDTO();
                        thread.setThreadId(THREAD.toString());
                        thread.setHeadEntryId("7");
                        HarnessThreadSnapshotDTO snapshot = new HarnessThreadSnapshotDTO();
                        snapshot.setThread(thread);
                        snapshot.setBaseEntryId(cursor == null ? null : cursor.toString());
                        snapshot.setEntries(List.of());
                        snapshot.setToolInvocations(List.of());
                        return snapshot;
                      })
                  .toList();
            },
            snapshotScheduler);
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
            () -> DEFAULT_SENDER_CAPACITY,
            publisher,
            ignored -> {},
            new ChatSpaceNotifications(),
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    connection = openEvents();
    String subscribe =
        "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"afterEntryId\":\"2\"}";
    handleMessage(textMessage(subscribe));
    assertEquals(1, recorder.sent.size());
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    JsonNode incremental = JsonMapper.builder().build().readTree(recorder.sent.get(1));
    assertEquals("snapshot", incremental.path("name").asText());
    assertEquals("2", incremental.path("data").path("baseEntryId").asText());
    assertFalse(incremental.has("cursor"));

    handleMessage(
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}}"));
    recorder.complete(1);
    assertEquals(3, recorder.sent.size());
    JsonNode full = JsonMapper.builder().build().readTree(recorder.sent.get(2));
    assertTrue(full.path("data").path("baseEntryId").isNull());
    assertFalse(full.has("cursor"));
    assertEquals(List.of(List.of(BASE), Collections.singletonList(null)), cursorsSeen);
  }

  /**
   * 测试意图：首帧权威快照超出单帧预算时不拖垮连接，只对该资源发带真实 version 的 {@code snapshot-ref}；同一 socket 上随后可发送的变小快照照常作为普通
   * {@code event} 投递，订阅与连接均未暂停。
   */
  @Test
  void oversizedThreadSnapshotSendsSnapshotRefThenHealthySnapshotOnSameConnection()
      throws Exception {
    hub.close();
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> invalidation =
        captureThreadInvalidation();
    HarnessThreadSnapshotDTO oversizedSnapshot = versionedSnapshot(7L, "large-".repeat(300));
    HarnessThreadSnapshotDTO healthySnapshot = versionedSnapshot(8L, "small");
    AtomicReference<HarnessThreadSnapshotDTO> current = new AtomicReference<>(oversizedSnapshot);
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            Runnable::run,
            (threadId, cursors) -> cursors.stream().map(cursor -> current.get()).toList(),
            snapshotScheduler);
    hub = threadHub(publisher);
    // 预算由真实帧体积推导：装得下健康快照与 ref，但装不下那份超限快照。
    long maxBytes = snapshotRefBudget(healthySnapshot);
    assertTrue(
        frameBytes(new Signal.ThreadSnapshot(oversizedSnapshot), THREAD_KEY) > maxBytes,
        "the oversized fixture must really exceed the derived single-frame budget");
    rebuildHandler(DEFAULT_SENDER_CAPACITY, maxBytes);
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));

    assertEquals(1, recorder.sent.size(), "the oversized catch-up waits behind the subscribed ACK");
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    JsonNode ref = JsonMapper.builder().build().readTree(recorder.sent.get(1));
    assertEquals("snapshot-ref", ref.path("type").asText());
    assertEquals("thread", ref.path("resource").path("kind").asText());
    assertEquals(THREAD.toString(), ref.path("resource").path("id").asText());
    // version 是 ref 顶层字段（与 resource 同级）且取 thread.version，不是合成 cursor。
    assertEquals("7", ref.path("version").asText());
    assertTrue(ref.path("version").isString());
    assertFalse(ref.has("name"));
    assertFalse(ref.has("data"));

    // 快照变小后同一 socket 继续收到普通快照，不需要 refresh 或重连。
    recorder.complete(1);
    current.set(healthySnapshot);
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(3, recorder.sent.size());
    JsonNode healthy = JsonMapper.builder().build().readTree(recorder.sent.get(2));
    assertEquals("event", healthy.path("type").asText());
    assertEquals("snapshot", healthy.path("name").asText());
    assertEquals("8", healthy.path("data").path("thread").path("version").asText());
    recorder.complete(2);

    // 正常快照交付后溢出簿记已清除：即使同一 version 再溢出也必须重新提示。
    current.set(oversizedSnapshot);
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(4, recorder.sent.size(), "a normal snapshot must clear the overflow dedup state");
    JsonNode repeatedRef = JsonMapper.builder().build().readTree(recorder.sent.get(3));
    assertEquals("snapshot-ref", repeatedRef.path("type").asText());
    assertEquals("7", repeatedRef.path("version").asText());
  }

  @Test
  void oversizedThreadSnapshotRefDeduplicatesByProjectionAndClearsOnUnsubscribe() throws Exception {
    hub.close();
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> invalidation =
        captureThreadInvalidation();
    AtomicLong version = new AtomicLong(7L);
    AtomicBoolean waiting = new AtomicBoolean();
    AtomicBoolean delta = new AtomicBoolean();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            Runnable::run,
            (threadId, cursors) ->
                cursors.stream()
                    .map(
                        cursor -> {
                          var snapshot = versionedSnapshot(version.get(), "large-".repeat(300));
                          if (delta.get()) {
                            snapshot.setBaseEntryId(cursor.toString());
                          }
                          var tool = new ToolInvocationDTO();
                          tool.setWaitingForEnvironment(waiting.get());
                          snapshot.setToolInvocations(List.of(tool));
                          return snapshot;
                        })
                    .toList(),
            snapshotScheduler);
    hub = threadHub(publisher);
    rebuildHandler(DEFAULT_SENDER_CAPACITY, snapshotRefBudget(versionedSnapshot(7L, "small")));
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());

    // 相同 version 的再次溢出：不再重复提示。
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(2, recorder.sent.size(), "the same overflowed version must not repeat a ref");

    // 更大 version 可以再次提示。
    version.set(9L);
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    recorder.complete(1);
    assertEquals(3, recorder.sent.size());
    assertEquals(
        "9", JsonMapper.builder().build().readTree(recorder.sent.get(2)).path("version").asText());
    recorder.complete(2);

    // 退订后重新订阅同一 version：去重状态已清除，因此可以重新提示。
    handleMessage(textMessage(unsubscribeFrame(THREAD)));
    handleMessage(textMessage(subscribeFrame(THREAD)));
    assertEquals(4, recorder.sent.size(), "resubscribe acks before the ref");
    recorder.complete(3);
    assertEquals(5, recorder.sent.size());
    assertEquals(
        "9", JsonMapper.builder().build().readTree(recorder.sent.get(4)).path("version").asText());
    recorder.complete(4);

    // 显式 refresh 必须回应，即使投影未变。
    handleMessage(
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}}"));
    assertEquals(6, recorder.sent.size());
    assertEquals(recorder.sent.get(4), recorder.sent.get(5));
    recorder.complete(5);
    waiting.set(true);
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(7, recorder.sent.size());
    JsonNode changed = JsonMapper.builder().build().readTree(recorder.sent.get(6));
    assertEquals("9", changed.path("version").asText());
    assertTrue(changed.path("fingerprint").asText().matches("[0-9a-f]{64}"));
    assertFalse(recorder.sent.get(5).equals(recorder.sent.get(6)));
    recorder.complete(6);
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(7, recorder.sent.size());
    delta.set(true);
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(8, recorder.sent.size(), "a head-relative delta differs from the full projection");
    recorder.complete(7);
    invalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(8, recorder.sent.size());
  }

  @Test
  void nonSnapshotFrameTooLargeFallsBackToResourceResyncWithoutClosingStream() throws Exception {
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> environment =
        new AtomicReference<>();
    when(environmentChangeSource.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              environment.set(invocation.getArgument(1));
              return (Runnable) () -> {};
            });
    connection = openEvents();
    handleMessage(textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"environments\"}}"));
    recorder.complete(0);
    recorder.complete(1);
    doReturn(Result.TOO_LARGE).when(sender).enqueueEvent(any(), nullable(BooleanSupplier.class));

    environment.get().accept(new NotificationInvalidationSource.Event.Changed(nextId()));

    assertNull(recorder.terminalFrame);
    assertFalse(connection.isClosed());
    assertEquals(
        "resync",
        JsonMapper.builder().build().readTree(recorder.sent.getLast()).path("type").asText());
  }

  @Test
  void closedSenderDropsControlFrameWithoutBackpressureFailure() {
    connection = openEvents();
    doReturn(Result.CLOSED).when(sender).enqueue(any(String.class));

    connection.heartbeat(nowNanos.get() + TimeUnit.SECONDS.toNanos(21));

    assertNull(recorder.terminalFrame);
    assertFalse(connection.isClosed());
  }

  /**
   * Oversized execution-tree baselines keep the existing HTTP snapshot-ref fallback; later hints
   * continue as deltas rather than resetting the socket.
   */
  @Test
  void oversizedThreadTreeSnapshotSendsRefWithoutVersionAndKeepsConnection() throws Exception {
    NotificationInvalidationSource executionTree = mock(NotificationInvalidationSource.class);
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> treeChange =
        new AtomicReference<>();
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              treeChange.set(invocation.getArgument(1));
              return subscribed(() -> {});
            });
    AtomicBoolean oversized = new AtomicBoolean(true);
    rebuildHandler(DEFAULT_SENDER_CAPACITY, treeSnapshotRefBudget());
    when(treeThreadService.getTree(any(StudioPrincipal.class), eq(THREAD)))
        .thenAnswer(
            ignored -> List.of(oversized.get() ? largeTreeNode("large") : smallTreeNode("small")));
    connection = openEvents();
    handleMessage(
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));

    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    JsonNode ref = JsonMapper.builder().build().readTree(recorder.sent.get(1));
    assertEquals("snapshot-ref", ref.path("type").asText());
    assertEquals("thread-tree", ref.path("resource").path("kind").asText());
    assertEquals(THREAD.toString(), ref.path("resource").path("id").asText());
    assertFalse(ref.has("version"), "thread-tree snapshot-ref must not carry a version");
    assertFalse(ref.has("data"));

    oversized.set(false);
    recorder.complete(1);
    treeChange.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    assertEquals(3, recorder.sent.size());
    JsonNode delta = JsonMapper.builder().build().readTree(recorder.sent.get(2));
    assertEquals("event", delta.path("type").asText());
    assertEquals("delta", delta.path("name").asText());
    assertEquals("small", delta.path("data").path("nodes").get(0).path("name").asText());
    assertTrue(delta.path("data").has("fromCursor"));
    assertTrue(delta.path("data").has("removedThreadIds"));
  }

  @Test
  void disconnectReleasesAllSubscriptions() throws Exception {
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(versionHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));

    connection.close();

    verify(versionHandle).close();
    verify(realtimeHandle).close();
  }

  @Test
  void shutdownFailsLiveStreamsAndReleasesSubscriptions() throws Exception {
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(versionHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);
    connection = openEvents();
    handleMessage(textMessage(subscribeFrame(THREAD)));

    handler.shutdown();

    // Shutdown preserves the in-flight ACK, then terminates with its final error.
    recorder.complete(0);
    verify(versionHandle).close();
    verify(realtimeHandle).close();
    assertEquals(2, recorder.sent.size());
    assertTrue(recorder.failureFrame.contains("event channel is shutting down"));

    // 幂等：再次 shutdown 与后续帧均安全。
    handler.shutdown();
    handleMessage(textMessage(subscribeFrame(THREAD)));
    verify(threadSnapshotSource, times(1)).subscribe(any(), any());
  }

  @Test
  void subscribeAfterConnectionCloseIsIgnored() {
    connection = openEvents();
    connection.close();

    handleMessage(textMessage(subscribeFrame(THREAD)));

    // 关闭后的帧不得再登记订阅或建立上游。
    verify(threadSnapshotSource, never()).subscribe(any(), any());
  }

  @Test
  void connectionCloseDuringSubscribeDoesNotWaitForUpstreamAndReleasesLateHandle()
      throws Exception {
    // 建立上游可能等待数据库；断线不等待，迟到的句柄不得登记或发送 ack。
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    CountDownLatch establishing = new CountDownLatch(1);
    CountDownLatch establishDone = new CountDownLatch(1);
    doAnswer(
            inv -> {
              establishing.countDown();
              establishDone.await();
              return subscribed(versionHandle);
            })
        .when(threadSnapshotSource)
        .subscribe(any(), any());
    connection = openEvents();

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> frame = executor.submit(() -> handleMessage(textMessage(subscribeFrame(THREAD))));
      assertTrue(establishing.await(5, TimeUnit.SECONDS), "subscribe must reach hub establish");
      executor.submit(() -> connection.close()).get(5, TimeUnit.SECONDS);
      establishDone.countDown();
      frame.get(5, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }
    verify(versionHandle).close();
    assertTrue(
        recorder.sent.isEmpty(), "closed connection must not acknowledge the late subscription");
  }

  @Test
  void concurrentDuplicateSubscribeRegistersOnlyOneSubscription() throws Exception {
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(versionHandle));
    CountDownLatch ackEnqueued = new CountDownLatch(1);
    CountDownLatch ackRelease = new CountDownLatch(1);
    CountDownLatch secondTaskStarted = new CountDownLatch(1);
    connection = openEvents();
    doAnswer(
            invocation -> {
              String frame = invocation.getArgument(0);
              if (frame.contains("\"type\":\"subscribed\"")) {
                ackEnqueued.countDown();
                ackRelease.await();
                recorder.sent.add(frame);
              }
              return Result.ACCEPTED;
            })
        .when(sender)
        .enqueue(any(String.class), nullable(BooleanSupplier.class));

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> first =
          executor.submit(
              () -> connection.handle(subscribeFrame(THREAD), request -> {}, ignored -> {}));
      assertTrue(ackEnqueued.await(5, TimeUnit.SECONDS), "first subscribe must reach ack enqueue");
      Future<?> second =
          executor.submit(
              () -> {
                secondTaskStarted.countDown();
                connection.handle(subscribeFrame(THREAD), request -> {}, ignored -> {});
              });
      assertTrue(secondTaskStarted.await(5, TimeUnit.SECONDS), "second frame task must start");
      ackRelease.countDown();
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    verify(threadSnapshotSource, times(1)).subscribe(any(), any());
    connection.handle(unsubscribeFrame(THREAD), request -> {}, ignored -> {});
    verify(versionHandle).close();
  }

  /** 两条真实连接各自刷新一个双方都已订阅的 Thread：快照执行器拒绝时，投递失败不得在持有本连接 closeLock 时同步通知另一条连接。 */
  @Test
  @Timeout(20)
  void concurrentThreadRefreshesReportSnapshotFailuresWithoutDeadlock() throws Exception {
    Long secondThread = 11L;
    AtomicBoolean rejecting = new AtomicBoolean(false);
    CyclicBarrier barrier = new CyclicBarrier(2);
    Executor executor =
        task -> {
          if (!rejecting.get()) {
            task.run();
            return;
          }
          try {
            barrier.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new RejectedExecutionException(error);
          } catch (BrokenBarrierException | TimeoutException error) {
            throw new RejectedExecutionException(error);
          }
          throw new RejectedExecutionException("saturated");
        };
    replaceHubWithPublisher(executor);

    SentRecorder firstRecorder = new SentRecorder(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES);
    SentRecorder secondRecorder = new SentRecorder(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES);
    ClientEventConnection first = openEventsFor(firstRecorder);
    ClientEventConnection second = openEventsFor(secondRecorder);
    for (ClientEventConnection connection : List.of(first, second)) {
      connection.handle(subscribeFrame(THREAD), request -> {}, ignored -> {});
      connection.handle(subscribeFrame(secondThread), request -> {}, ignored -> {});
    }
    rejecting.set(true);

    runConcurrently(
        () ->
            first.handle(
                "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                    + THREAD
                    + "\"}}",
                request -> {},
                ignored -> {}),
        () ->
            second.handle(
                "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                    + secondThread
                    + "\"}}",
                request -> {},
                ignored -> {}));

    firstRecorder.drain();
    secondRecorder.drain();
    for (SentRecorder recorder : List.of(firstRecorder, secondRecorder)) {
      assertSnapshotFailure(recorder, THREAD);
      assertSnapshotFailure(recorder, secondThread);
    }
    first.close();
    second.close();
  }

  /** 同样拒绝快照任务，但两条连接并发建立新订阅：激活路径同样不得在持有 closeLock 时同步通知另一条连接。 */
  @Test
  @Timeout(20)
  void concurrentThreadSubscriptionsReportSnapshotFailuresWithoutDeadlock() throws Exception {
    Long secondThread = 12L;
    AtomicBoolean rejecting = new AtomicBoolean(false);
    CyclicBarrier barrier = new CyclicBarrier(2);
    Executor executor =
        task -> {
          if (!rejecting.get()) {
            task.run();
            return;
          }
          try {
            barrier.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new RejectedExecutionException(error);
          } catch (BrokenBarrierException | TimeoutException error) {
            throw new RejectedExecutionException(error);
          }
          throw new RejectedExecutionException("saturated");
        };
    replaceHubWithPublisher(executor);

    SentRecorder firstRecorder = new SentRecorder(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES);
    SentRecorder secondRecorder = new SentRecorder(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES);
    ClientEventConnection first = openEventsFor(firstRecorder);
    ClientEventConnection second = openEventsFor(secondRecorder);
    first.handle(subscribeFrame(secondThread), request -> {}, ignored -> {});
    second.handle(subscribeFrame(THREAD), request -> {}, ignored -> {});
    rejecting.set(true);

    runConcurrently(
        () -> first.handle(subscribeFrame(THREAD), request -> {}, ignored -> {}),
        () -> second.handle(subscribeFrame(secondThread), request -> {}, ignored -> {}));

    firstRecorder.drain();
    secondRecorder.drain();
    for (SentRecorder recorder : List.of(firstRecorder, secondRecorder)) {
      assertSnapshotFailure(recorder, THREAD);
      assertSnapshotFailure(recorder, secondThread);
    }
    first.close();
    second.close();
  }

  private void replaceHubWithPublisher(Executor executor) throws Exception {
    hub.close();
    snapshotScheduler = Executors.newSingleThreadScheduledExecutor();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            executor,
            (threadId, cursors) ->
                cursors.stream()
                    .map(
                        cursor -> {
                          HarnessThreadSnapshotDTO snapshot = snapshotWithName("snapshot");
                          snapshot.getThread().setThreadId(threadId.toString());
                          return snapshot;
                        })
                    .toList(),
            snapshotScheduler);
    hub = threadHub(publisher);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
  }

  private ClientEventConnection openEventsFor(SentRecorder sentRecorder) {
    StudioPrincipal principal = new StudioPrincipal(ACTOR, StudioRole.ADMIN);
    return openEvents("test-session", principal, sentRecorder);
  }

  private static void runConcurrently(Runnable first, Runnable second) throws Exception {
    CountDownLatch done = new CountDownLatch(2);
    List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
    for (Runnable action : List.of(first, second)) {
      Thread.ofPlatform()
          .daemon()
          .start(
              () -> {
                try {
                  action.run();
                } catch (Throwable failure) {
                  failures.add(failure);
                } finally {
                  done.countDown();
                }
              });
    }
    assertTrue(done.await(5, TimeUnit.SECONDS), "both connections must finish without deadlock");
    assertTrue(failures.isEmpty(), () -> "connection actions failed: " + failures);
  }

  private static void assertSnapshotFailure(SentRecorder recorder, Long threadId) {
    assertTrue(
        recorder.sent.stream()
            .anyMatch(
                frame ->
                    frame.contains("\"code\":\"THREAD_SNAPSHOT_FAILED\"")
                        && frame.contains("\"id\":\"" + threadId + "\"")),
        "expected THREAD_SNAPSHOT_FAILED for " + threadId + " in " + recorder.sent);
  }

  private static String chatSpaceSubscribeFrame(Long spaceId) {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
        + spaceId
        + "\"}}";
  }

  private static String subscribeFrame(Long threadId) {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
        + threadId
        + "\"}}";
  }

  private ConnectionIdentity connectedIdentity() throws Exception {
    JsonNode connected = JsonMapper.builder().build().readTree(recorder.connectedFrame);
    return new ConnectionIdentity(
        EVENT_NODE, UUID.fromString(connected.path("connectionId").asText()));
  }

  private static String ideUseFrame(
      UUID browserSessionId, String revision, UUID claimId, long bindingEpoch) {
    return """
        {"type":"ide-use","browserSessionId":"%s","revision":"%s","publicKey":"%s","views":[
          {"environmentId":"%s","viewId":"%s","claimId":"%s","bindingEpoch":"%d"}]}
        """
        .formatted(
            browserSessionId,
            revision,
            "A".repeat(43),
            IDE_ENVIRONMENT,
            IDE_VIEW,
            claimId,
            bindingEpoch);
  }

  private static String unsubscribeFrame(Long threadId) {
    return "{\"type\":\"unsubscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
        + threadId
        + "\"}}";
  }

  /** 捕获 Thread 快照失效订阅的本地回调，供用例主动驱动重新投影。 */
  private AtomicReference<Consumer<NotificationInvalidationSource.Event>>
      captureThreadInvalidation() {
    snapshotScheduler = Executors.newSingleThreadScheduledExecutor();
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> invalidation =
        new AtomicReference<>();
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              invalidation.set(invocation.getArgument(1));
              return subscribed(() -> {});
            });
    return invalidation;
  }

  /** 用给定 Thread 快照发布器重建 hub（快照使用 Runnable::run 同步投影，便于断言帧顺序）。 */
  private ApplicationEventHub threadHub(ThreadSnapshotPublisher publisher) {
    return new ApplicationEventHub(
        harnessChanges,
        realtimeSource,
        realtimeSubscriptions,
        environmentChangeSource,
        new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
        () -> DEFAULT_SENDER_CAPACITY,
        publisher,
        ignored -> {},
        new ChatSpaceNotifications(),
        threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
  }

  /** 最小可发送的 Thread 快照；名称决定单帧体积。 */
  private static HarnessThreadSnapshotDTO snapshotWithName(String name) {
    HarnessThreadDTO thread = new HarnessThreadDTO();
    thread.setThreadId(THREAD.toString());
    thread.setHeadEntryId("7");
    thread.setName(name);
    HarnessThreadSnapshotDTO snapshot = new HarnessThreadSnapshotDTO();
    snapshot.setThread(thread);
    snapshot.setEntries(List.of());
    snapshot.setToolInvocations(List.of());
    return snapshot;
  }

  /** 带真实 thread.version 的最小 Thread 快照。 */
  private static HarnessThreadSnapshotDTO versionedSnapshot(long version, String name) {
    HarnessThreadSnapshotDTO snapshot = snapshotWithName(name);
    snapshot.getThread().setVersion(version);
    return snapshot;
  }

  /** 写入帧的真实 UTF-8 字节数：测试据此选择单帧预算，不硬编码期望体积。 */
  private static int frameBytes(Signal signal, ResourceKey resource) {
    return EventFrameBuffer.encode(Integer.MAX_VALUE, testCodec().event(resource, signal))
        .orElseThrow()
        .length;
  }

  private static String encoded(Consumer<OutputStream> writer) {
    return new String(
        EventFrameBuffer.encode(Integer.MAX_VALUE, writer).orElseThrow(), StandardCharsets.UTF_8);
  }

  /**
   * 用真实帧体积推导“能装下健康快照 + snapshot-ref、但装不下超限快照”的单帧预算。
   *
   * <p>保证两个不重叠区间：健康快照不超过预算，超限快照严格超过预算，因此用例不依赖硬编码字节数。
   */
  private static long snapshotRefBudget(HarnessThreadSnapshotDTO healthy) {
    // ref 帧远小于任何快照；加上余量仍严格小于被测超限快照的体积。
    return frameBytes(new Signal.ThreadSnapshot(healthy), THREAD_KEY) + 64L;
  }

  private static long treeSnapshotRefBudget() {
    return frameBytes(
            new Signal.ThreadTreeSnapshot("a".repeat(64), List.of(smallTreeNode("small"))),
            THREAD_TREE_KEY)
        + 256L;
  }

  private static EventFrameCodec testCodec() {
    return new EventFrameCodec(new RealtimeEventJsonCodec(), JsonMapper.builder().build());
  }

  private static HarnessThreadTreeNodeDTO largeTreeNode(String name) {
    return treeNode(name + "-" + "large-".repeat(300));
  }

  private static HarnessThreadTreeNodeDTO smallTreeNode(String name) {
    return treeNode(name);
  }

  private static HarnessThreadTreeNodeDTO treeNode(String name) {
    HarnessThreadTreeNodeDTO node = new HarnessThreadTreeNodeDTO();
    node.setThreadId(THREAD.toString());
    node.setName(name);
    node.setUpdatedAt(Instant.parse("2026-08-05T00:00:00Z"));
    return node;
  }

  private static ConnectionIdentity identity(SentRecorder recorder) throws Exception {
    JsonNode connected = JsonMapper.builder().build().readTree(recorder.connectedFrame);
    return new ConnectionIdentity(
        EVENT_NODE, UUID.fromString(connected.path("connectionId").asText()));
  }

  private static final class SentRecorder {
    private record Pending(String frame, BooleanSupplier guard, int bytes) {}

    private final int capacity;
    private final long maxBytes;
    private final EventStreamSender sender = mock(EventStreamSender.class);
    private final List<String> sent = new ArrayList<>();
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private Pending current;
    private Pending active;
    private int activeIndex = -1;
    private int queuedBytes;
    private String connectedFrame;
    private String failureFrame;
    private String terminalFrame;
    private boolean loginRequired;
    private boolean deferAdmissions;
    private boolean accepting = true;

    private SentRecorder(int capacity, long maxBytes) {
      this.capacity = capacity;
      this.maxBytes = maxBytes;
      doAnswer(invocation -> enqueue(invocation.getArgument(0), null))
          .when(sender)
          .enqueue(any(String.class));
      doAnswer(invocation -> enqueue(invocation.getArgument(0), invocation.getArgument(1)))
          .when(sender)
          .enqueue(any(String.class), nullable(BooleanSupplier.class));
      doAnswer(
              invocation -> {
                terminalFrame = invocation.getArgument(0);
                failureFrame = terminalFrame;
                accepting = false;
                discardQueued();
                dispatch();
                return null;
              })
          .when(sender)
          .fail(any(String.class), any(int.class), any(String.class));
      doAnswer(
              invocation -> {
                discardQueued();
                return null;
              })
          .when(sender)
          .discard();
      doAnswer(
              invocation -> {
                @SuppressWarnings("unchecked")
                Predicate<BooleanSupplier> matches = invocation.getArgument(0);
                for (var iterator = pending.iterator(); iterator.hasNext(); ) {
                  Pending item = iterator.next();
                  if (item.guard() != null && matches.test(item.guard())) {
                    iterator.remove();
                    queuedBytes -= item.bytes();
                  }
                }
                if (current != null && current.guard() != null && matches.test(current.guard())) {
                  queuedBytes -= current.bytes();
                  current = null;
                }
                return null;
              })
          .when(sender)
          .discardMatching(any(Predicate.class));
      doAnswer(
              invocation -> {
                if (!accepting) {
                  return Result.CLOSED;
                }
                var payload =
                    EventFrameBuffer.encode(
                        Math.min(maxBytes, EventStreamSender.BROWSER_MAX_FRAME_BYTES),
                        invocation.getArgument(0));
                if (payload.isEmpty()) {
                  return Result.TOO_LARGE;
                }
                return enqueue(
                    new String(payload.get(), StandardCharsets.UTF_8), invocation.getArgument(1));
              })
          .when(sender)
          .enqueueEvent(any(), nullable(BooleanSupplier.class));
    }

    private Result enqueue(String frame, BooleanSupplier guard) {
      int bytes = frame.getBytes(StandardCharsets.UTF_8).length;
      if (!accepting) {
        return Result.CLOSED;
      }
      if (bytes > maxBytes) {
        return Result.TOO_LARGE;
      }
      if (frame.contains("\"type\":\"connected\"")) {
        connectedFrame = frame;
        return Result.ACCEPTED;
      }
      int frameCount = pending.size() + (current == null ? 0 : 1) + (active == null ? 0 : 1);
      if (frameCount >= capacity || bytes > maxBytes - queuedBytes) {
        return Result.BACKPRESSURE;
      }
      pending.addLast(new Pending(frame, guard, bytes));
      queuedBytes += bytes;
      if (!deferAdmissions) {
        dispatch();
      }
      return Result.ACCEPTED;
    }

    private void dispatch() {
      if (active != null || current != null) {
        return;
      }
      while (!pending.isEmpty()) {
        Pending item = current = pending.removeFirst();
        boolean allowed = item.guard() == null || item.guard().getAsBoolean();
        if (current != item) {
          continue;
        }
        current = null;
        if (!allowed) {
          queuedBytes -= item.bytes();
          continue;
        }
        active = item;
        activeIndex = sent.size();
        sent.add(item.frame());
        return;
      }
      if (terminalFrame != null) {
        Pending terminal =
            new Pending(terminalFrame, null, terminalFrame.getBytes(StandardCharsets.UTF_8).length);
        terminalFrame = null;
        active = terminal;
        activeIndex = sent.size();
        queuedBytes += terminal.bytes();
        sent.add(terminal.frame());
      }
    }

    private void complete(int index) {
      if (active != null && index == activeIndex) {
        queuedBytes -= active.bytes();
        active = null;
        activeIndex = -1;
        dispatch();
      }
    }

    private void completeFirst() {
      complete(0);
    }

    private void drain() {
      boolean previous = deferAdmissions;
      deferAdmissions = false;
      dispatch();
      while (active != null || current != null || !pending.isEmpty() || terminalFrame != null) {
        if (active != null) {
          complete(activeIndex);
        } else {
          dispatch();
        }
      }
      deferAdmissions = previous;
    }

    private void discardQueued() {
      for (Pending item : pending) {
        queuedBytes -= item.bytes();
      }
      pending.clear();
      if (current != null) {
        queuedBytes -= current.bytes();
        current = null;
      }
    }
  }
}
