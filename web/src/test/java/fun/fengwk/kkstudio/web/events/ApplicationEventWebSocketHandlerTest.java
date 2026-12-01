package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.canvas.notification.CanvasVersionEventSource;
import fun.fengwk.kkstudio.harness.api.HarnessChangeSubscription;
import fun.fengwk.kkstudio.harness.api.HarnessChangeSubscriptions;
import fun.fengwk.kkstudio.harness.api.HarnessInvalidationChanges;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.events.SourceSubscribed;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications;
import fun.fengwk.kkstudio.workspace.WorkspaceService;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** ApplicationEventWebSocketHandler：帧路由、ack 先行、幂等、资源错误保活、backpressure 与断线释放。 */
class ApplicationEventWebSocketHandlerTest {

  private static final UUID THREAD = new UUID(0L, 1L);
  private static final UUID BASE = new UUID(0L, 2L);
  private static final UUID EVENT_NODE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID IDE_ENVIRONMENT =
      UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID IDE_DOCUMENT = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID IDE_VIEW = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID IDE_CLAIM = UUID.fromString("66666666-6666-6666-6666-666666666666");
  private static final ResourceKey THREAD_KEY = new ResourceKey(ResourceKind.THREAD, THREAD);
  private static final ResourceKey CANVAS_KEY =
      new ResourceKey(ResourceKind.CANVAS, new UUID(0L, 2L));
  private static final ResourceKey THREAD_TREE_KEY =
      new ResourceKey(ResourceKind.THREAD_TREE, THREAD);
  private static final int DEFAULT_SENDER_CAPACITY = 512;

  // 测试 fixture 显式提供事件软策略：只注入发送队列容量以驱动 backpressure，
  // 其余维度取仓库默认值（与 SystemSettings.Advanced 默认一致）。
  private static final long TEST_MAX_BYTES = 2L * 1024 * 1024;
  private static final long TEST_SEND_TIMEOUT_MILLIS = 10_000L;
  private static final long TEST_HEARTBEAT_INTERVAL_MILLIS = 20_000L;

  private HarnessInvalidationChanges threadSnapshotSource;
  private HarnessChangeSubscriptions harnessChanges;
  private RealtimeEventSource realtimeSource;
  private RealtimeSubscriptionService realtimeSubscriptions;
  private CanvasVersionEventSource canvasVersionSource;
  private NotificationInvalidationSource environmentChangeSource;
  private ApplicationEventHub hub;
  private WorkspaceNotifications workspaceNotifications;
  private WorkspaceService workspaces;
  private IdeBrowserUseRegistry browserUseRegistry;
  private ApplicationEventWebSocketHandler handler;
  private WebSocketSession springSession;
  private SentRecorder recorder;
  private AtomicLong nowNanos;
  private StudioAccountService accounts;
  private ResourceAccess access;
  private ScheduledExecutorService heartbeatScheduler;
  private ScheduledExecutorService snapshotScheduler;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    harnessChanges = mock(HarnessChangeSubscriptions.class);
    threadSnapshotSource = mock(HarnessInvalidationChanges.class);
    when(harnessChanges.threadSnapshots()).thenReturn(threadSnapshotSource);
    realtimeSource = mock(RealtimeEventSource.class);
    realtimeSubscriptions = mock(RealtimeSubscriptionService.class);
    canvasVersionSource = mock(CanvasVersionEventSource.class);
    environmentChangeSource = mock(NotificationInvalidationSource.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, () -> {}));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn((AutoCloseable) () -> {});
    when(canvasVersionSource.subscribe(any(), any()))
        .thenReturn(new SourceSubscribed(3L, () -> {}));
    when(environmentChangeSource.subscribe(any(), any())).thenReturn(() -> {});
    workspaceNotifications = new WorkspaceNotifications();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> 512,
            treePublisher(),
            null,
            null,
            null,
            workspaceNotifications);
    browserUseRegistry = new IdeBrowserUseRegistry();
    nowNanos = new AtomicLong(1_000_000_000L);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
  }

  /** 公开订阅句柄：release 收敛 handle 的 checked exception，便于断言上游真实关闭。 */
  private static HarnessChangeSubscription subscribed(long cursor, AutoCloseable handle) {
    return new HarnessChangeSubscription(
        cursor,
        () -> {
          try {
            handle.close();
          } catch (Exception error) {
            throw new IllegalStateException("cannot close subscription", error);
          }
        });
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

  /** 用给定 sender 容量重建 handler 与 recorder mock（容量小可驱动 backpressure 路径）。 */
  private void rebuildHandler(int capacity) throws Exception {
    rebuildHandler(capacity, TEST_MAX_BYTES);
  }

  private void rebuildHandler(int capacity, long maxBytes) throws Exception {
    rebuildHandler(capacity, maxBytes, Runnable::run);
  }

  private void rebuildHandler(int capacity, long maxBytes, Executor admissionExecutor)
      throws Exception {
    if (heartbeatScheduler != null) {
      heartbeatScheduler.shutdownNow();
    }
    heartbeatScheduler = spy(new ScheduledThreadPoolExecutor(1));
    // 心跳和 ping 由测试主动驱动，发送超时仍使用实际调度器。
    doReturn(mock(ScheduledFuture.class))
        .when(heartbeatScheduler)
        .scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
    accounts = mock(StudioAccountService.class);
    var principal = new StudioPrincipal(EVENT_NODE, "event-admin", StudioRole.ADMIN);
    when(accounts.authenticate("test-session")).thenReturn(Optional.of(principal));
    access = mock(ResourceAccess.class);
    when(access.allowsThread(any(), any())).thenReturn(true);
    when(access.allows(any(), any(), any())).thenReturn(true);
    workspaces = mock(WorkspaceService.class);
    handler =
        new ApplicationEventWebSocketHandler(
            hub,
            new EventFrameCodec(new RealtimeEventJsonCodec(), JsonMapper.builder().build()),
            new ApplicationEventSettings(
                capacity, maxBytes, TEST_SEND_TIMEOUT_MILLIS, TEST_HEARTBEAT_INTERVAL_MILLIS),
            EVENT_NODE,
            browserUseRegistry,
            heartbeatScheduler,
            admissionExecutor,
            nowNanos::get,
            accounts,
            access,
            workspaces);
    recorder = new SentRecorder();
    Session jettySession = mock(Session.class);
    doAnswer(
            inv -> {
              String text = inv.getArgument(0);
              Callback callback = inv.getArgument(1);
              if (text.contains("\"type\":\"connected\"")) {
                // connected 是最先发出的帧；测试自动完成它，后续断言仍以订阅/IDE 帧起点。
                recorder.connectedFrame = text;
                callback.succeed();
                return null;
              }
              recorder.sent.add(text);
              recorder.callbacks.add(callback);
              return null;
            })
        .when(jettySession)
        .sendText(any(String.class), any(Callback.class));
    doAnswer(
            inv -> {
              recorder.pings.add(inv.getArgument(0));
              Callback callback = inv.getArgument(1);
              if (callback != null) {
                callback.succeed();
              }
              return null;
            })
        .when(jettySession)
        .sendPing(any(ByteBuffer.class), any(Callback.class));
    springSession =
        mock(WebSocketSession.class, withSettings().extraInterfaces(NativeWebSocketSession.class));
    when(springSession.getId()).thenReturn("session-1");
    when(springSession.getAttributes())
        .thenReturn(
            Map.of(
                StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                principal,
                StudioAccountHandshakeInterceptor.TOKEN_ATTRIBUTE,
                "test-session"));
    when(((NativeWebSocketSession) springSession).getNativeSession()).thenReturn(jettySession);
  }

  /** A queued frame must not use an old permission, with or without a delivered removal hint. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void queuedWorkspaceFramesCannotPassRevocation(boolean notificationArrivesDuringCheck)
      throws Exception {
    Queue<Runnable> admission = new ArrayDeque<>();
    rebuildHandler(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES, admission::add);
    UUID revoked = UUID.randomUUID();
    UUID unaffected = UUID.randomUUID();
    when(workspaces.allows(any(), any())).thenReturn(true);
    handler.afterConnectionEstablished(springSession);
    for (UUID workspaceId : List.of(revoked, unaffected)) {
      handler.handleTextMessage(
          springSession,
          textMessage(
              "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"workspace\",\"id\":\""
                  + workspaceId
                  + "\"}}"));
      admission.remove().run();
      recorder.complete(recorder.sent.size() - 1);
    }
    workspaceNotifications.onNotification(revoked + ":workspace:1");
    workspaceNotifications.onNotification(revoked + ":workspace:2");
    workspaceNotifications.onNotification(unaffected + ":workspace:1");
    assertEquals(2, recorder.sent.size());
    when(workspaces.allows(any(), eq(revoked)))
        .thenAnswer(
            invocation -> {
              if (notificationArrivesDuringCheck) {
                workspaceNotifications.onWorkspacesNotification(
                    EVENT_NODE + ":" + revoked + ":removed");
                return true; // A pre-removal read may finish after the listener has invalidated its
                // scope.
              }
              return false; // Without LISTEN delivery the fresh DB result still rejects the queued
              // frame.
            });
    admission.remove().run();
    assertEquals(2, recorder.sent.size());
    admission.remove().run();
    assertTrue(recorder.sent.getLast().contains("\"type\":\"event\""));
    assertTrue(recorder.sent.getLast().contains(unaffected.toString()));
    recorder.complete(2);
    assertTrue(recorder.sent.getLast().contains("RESOURCE_NOT_FOUND"));
    assertTrue(recorder.sent.getLast().contains(revoked.toString()));
    recorder.complete(3);
    assertTrue(admission.isEmpty());
    assertEquals(4, recorder.sent.size());
  }

  @Test
  void removingThenReaddingMembershipDoesNotReplayQueuedInboxRoots() throws Exception {
    Queue<Runnable> admission = new ArrayDeque<>();
    rebuildHandler(DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES, admission::add);
    var source = mock(HarnessInvalidationChanges.class);
    when(harnessChanges.interactions()).thenReturn(source);
    var release = mock(Runnable.class);
    AtomicReference<Consumer<HarnessInvalidationChanges.Event>> inboxEvents =
        new AtomicReference<>();
    when(source.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              inboxEvents.set(invocation.getArgument(1));
              return new HarnessChangeSubscription(0L, release);
            });
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(
        springSession,
        textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}"));
    UUID workspace = UUID.randomUUID();
    UUID oldRoot = UUID.randomUUID();
    UUID newRoot = UUID.randomUUID();
    // Hold the ack in transport so the old hint cannot start its permission check.
    inboxEvents.get().accept(new HarnessInvalidationChanges.Event.Changed(oldRoot));
    workspaceNotifications.onWorkspacesNotification(EVENT_NODE + ":" + workspace + ":removed");
    workspaceNotifications.onWorkspacesNotification(EVENT_NODE + ":" + workspace + ":added");
    when(access.allowInteractionRoot(any(), any())).thenReturn(true);
    inboxEvents.get().accept(new HarnessInvalidationChanges.Event.Changed(newRoot));

    recorder.complete(0);
    assertEquals(
        "{\"type\":\"resync\",\"resource\":{\"kind\":\"interactions\"}}", recorder.sent.getLast());
    assertTrue(admission.isEmpty());
    recorder.complete(1);
    admission.remove().run();
    assertTrue(recorder.sent.getLast().contains(newRoot.toString()));
    recorder.complete(2);
    assertEquals(3, recorder.sent.size());
    verify(access, never()).allowInteractionRoot(any(), eq(oldRoot));
    verify(access, never()).rootSession(any());
    verify(release, never()).run();
  }

  @Test
  void periodicAuthenticationClosesRevokedSessionWithoutClientTraffic() throws Exception {
    handler.afterConnectionEstablished(springSession);
    when(accounts.authenticate("test-session")).thenReturn(Optional.empty());
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();
    assertTrue(recorder.sent.getFirst().contains("NOT_AUTHENTICATED"));
    recorder.complete(0);
    var nativeSession = (Session) ((NativeWebSocketSession) springSession).getNativeSession();
    verify(nativeSession).close(eq(4001), eq("NOT_AUTHENTICATED"), any(Callback.class));
  }

  /**
   * 测试意图：单个连接的鉴权复核抛出运行时异常时，必须按安全失败立即撤销该连接的订阅与 IDE 证明并关闭会话，且不得中断同节点的其他连接或杀死 scheduleAtFixedRate
   * 定时任务。
   */
  @Test
  void heartbeatTickIsolatesAuthenticationRecheckExceptionAndKeepsOtherConnectionsAndScheduleAlive()
      throws Exception {
    AutoCloseable brokenSubscription = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenReturn(subscribed(0L, brokenSubscription))
        .thenReturn(subscribed(0L, () -> {}));

    ScheduledExecutorService realScheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      StudioPrincipal principal = new StudioPrincipal(EVENT_NODE, "event-admin", StudioRole.ADMIN);
      UUID healthyUserId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
      StudioPrincipal healthyPrincipal =
          new StudioPrincipal(healthyUserId, "healthy-user", StudioRole.USER);
      when(accounts.authenticate("broken-session")).thenReturn(Optional.of(principal));
      when(accounts.authenticate("healthy-session")).thenReturn(Optional.of(healthyPrincipal));

      ApplicationEventWebSocketHandler scheduledHandler =
          new ApplicationEventWebSocketHandler(
              hub,
              new EventFrameCodec(new RealtimeEventJsonCodec(), JsonMapper.builder().build()),
              new ApplicationEventSettings(
                  DEFAULT_SENDER_CAPACITY, TEST_MAX_BYTES, 10_000L, 1_000L),
              EVENT_NODE,
              browserUseRegistry,
              realScheduler,
              Runnable::run,
              nowNanos::get,
              accounts,
              access,
              mock(WorkspaceService.class));
      try {
        SentRecorder brokenRecorder = new SentRecorder();
        WebSocketSession brokenSession =
            newMockSession("session-broken", principal, "broken-session", brokenRecorder);
        SentRecorder healthyRecorder = new SentRecorder();
        CountDownLatch healthySecondHeartbeat = new CountDownLatch(2);
        WebSocketSession healthySession =
            newMockSession(
                "session-healthy",
                healthyPrincipal,
                "healthy-session",
                healthyRecorder,
                text -> {
                  if (text.contains("\"type\":\"heartbeat\"")) {
                    healthySecondHeartbeat.countDown();
                  }
                });

        scheduledHandler.afterConnectionEstablished(brokenSession);
        scheduledHandler.afterConnectionEstablished(healthySession);

        ConnectionIdentity brokenIdentity =
            new ConnectionIdentity(
                EVENT_NODE,
                UUID.fromString(
                    JsonMapper.builder()
                        .build()
                        .readTree(brokenRecorder.connectedFrame)
                        .path("connectionId")
                        .asText()));
        scheduledHandler.handleTextMessage(brokenSession, textMessage(subscribeFrame(THREAD)));
        brokenRecorder.complete(0);
        scheduledHandler.handleTextMessage(
            brokenSession, textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
        brokenRecorder.complete(1);
        assertTrue(browserUseRegistry.usage(brokenIdentity).isPresent());

        // 数据库复核对 broken-session 抛异常，不得杀死定时任务或放行未确认连接。
        when(accounts.authenticate("broken-session"))
            .thenThrow(new IllegalStateException("database unavailable"));
        nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));

        // 等待真实 scheduleAtFixedRate 至少成功跑完两轮（推进时钟触发第二轮 heartbeat），证明定时任务未死亡。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean advancedForSecondTick = false;
        while (healthySecondHeartbeat.getCount() > 0 && System.nanoTime() < deadline) {
          if (healthySecondHeartbeat.getCount() == 1 && !advancedForSecondTick) {
            for (int i = 0; i < healthyRecorder.callbacks.size(); i++) {
              healthyRecorder.complete(i);
            }
            nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(2));
            advancedForSecondTick = true;
          }
          healthySecondHeartbeat.await(50, TimeUnit.MILLISECONDS);
        }
        assertEquals(
            0L,
            healthySecondHeartbeat.getCount(),
            "scheduleAtFixedRate must remain alive and deliver subsequent heartbeats");

        verify(brokenSubscription).close();
        assertFalse(browserUseRegistry.usage(brokenIdentity).isPresent());
        assertEquals(
            "{\"type\":\"error\",\"code\":\"SEND_FAILED\",\"message\":\"Authentication check"
                + " failed\"}",
            brokenRecorder.sent.getLast());
        brokenRecorder.complete(brokenRecorder.callbacks.size() - 1);
        verify((Session) ((NativeWebSocketSession) brokenSession).getNativeSession())
            .close(eq(StatusCode.SERVER_ERROR), eq("SEND_FAILED"), any(Callback.class));
        verify((Session) ((NativeWebSocketSession) healthySession).getNativeSession(), never())
            .close(any(int.class), any(String.class), any(Callback.class));
      } finally {
        scheduledHandler.shutdown();
      }
    } finally {
      realScheduler.shutdownNow();
    }
  }

  /** 测试意图：周期权限复核抛异常时必须移除未确认订阅并按安全失败关闭连接，绝不只吞异常继续推送。 */
  @Test
  void periodicAuthorizationRecheckExceptionFailsClosedAndReleasesSubscriptions() throws Exception {
    AutoCloseable release = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, release));
    handler.afterConnectionEstablished(springSession);
    ConnectionIdentity identity = connectedIdentity();
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    recorder.complete(0);
    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    recorder.complete(1);
    assertTrue(browserUseRegistry.usage(identity).isPresent());

    when(access.allowsThread(any(), eq(THREAD)))
        .thenThrow(new IllegalStateException("database unavailable"));
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();

    verify(release).close();
    assertFalse(browserUseRegistry.usage(identity).isPresent());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"SEND_FAILED\",\"message\":\"Authorization check failed\"}",
        recorder.sent.getLast());
    recorder.complete(2);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(eq(StatusCode.SERVER_ERROR), eq("SEND_FAILED"), any(Callback.class));
  }

  @Test
  void demotedAccountKeepsInteractionsSubscription() throws Exception {
    AutoCloseable releaseInteractions = mock(AutoCloseable.class);
    Runnable releaseEnvironments = mock(Runnable.class);
    HarnessInvalidationChanges interactionSource = mock(HarnessInvalidationChanges.class);
    when(harnessChanges.interactions()).thenReturn(interactionSource);
    when(interactionSource.subscribe(any(), any())).thenReturn(subscribed(0L, releaseInteractions));
    when(environmentChangeSource.subscribe(any(), any())).thenReturn(releaseEnvironments);
    handler.afterConnectionEstablished(springSession);
    var interactions =
        textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}");
    handler.handleTextMessage(springSession, interactions);
    recorder.complete(0);
    handler.handleTextMessage(
        springSession,
        textMessage("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"environments\"}}"));
    recorder.complete(1);

    when(accounts.authenticate("test-session"))
        .thenReturn(Optional.of(new StudioPrincipal(EVENT_NODE, "event-admin", StudioRole.USER)));
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
    handler.heartbeatTick();
    verify(releaseInteractions, never()).close();
    verify(releaseEnvironments, never()).run();
    recorder.complete(2);
    int sentBeforeDuplicateSubscribe = recorder.sent.size();
    handler.handleTextMessage(springSession, interactions);
    assertEquals(sentBeforeDuplicateSubscribe, recorder.sent.size());
  }

  @Test
  void connectionStartsWithIdentityFrame() throws Exception {
    handler.afterConnectionEstablished(springSession);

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
    assertEquals(EVENT_NODE, browserUseRegistry.userId(identity).orElseThrow());
    assertFalse(browserUseRegistry.usage(identity).isPresent());
  }

  @Test
  void ideUseAcceptsIdenticalRevisionAndAtomicallyReplacesHigherRevision() throws Exception {
    handler.afterConnectionEstablished(springSession);
    ConnectionIdentity identity = connectedIdentity();

    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    assertEquals(1, recorder.sent.size());
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", recorder.sent.get(0));
    recorder.complete(0);
    assertEquals(1L, browserUseRegistry.usage(identity).orElseThrow().revision());

    // 同 revision 同内容幂等 ack，不改变登记。
    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"1\",\"intents\":[]}", recorder.sent.get(1));
    recorder.complete(1);

    // 同 revision 不同内容拒绝，但连接保持可用。
    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "1", UUID.randomUUID(), 5L)));
    assertEquals(
        "{\"type\":\"error\",\"code\":\"IDE_USE_REJECTED\",\"message\":\"ide-use revision must"
            + " increase and keep identical content for the same revision\"}",
        recorder.sent.get(2));
    verify(springSession, never()).close(any());
    recorder.complete(2);

    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "2", IDE_CLAIM, 6L)));
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"2\",\"intents\":[]}", recorder.sent.get(3));
    recorder.complete(3);
    IdeBrowserUse accepted = browserUseRegistry.usage(identity).orElseThrow();
    assertEquals(2L, accepted.revision());
    assertEquals(6L, accepted.views().getFirst().bindingEpoch());

    // 已固定的 document 不能在同一物理连接上改变。
    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(UUID.randomUUID(), "3", IDE_CLAIM, 7L)));
    assertEquals(
        "{\"type\":\"error\",\"code\":\"IDE_USE_REJECTED\",\"message\":\"browserSessionId is fixed for"
            + " this connection\"}",
        recorder.sent.get(4));
  }

  /** ACK 区分名单 revision 与 pending 首次登记 revision；转为绑定后不再回 pending。 */
  @Test
  void usageAckCarriesStableIntentRevisionUntilThePendingBecomesBound() throws Exception {
    handler.afterConnectionEstablished(springSession);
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
      handler.handleTextMessage(springSession, textMessage(pending));
      assertEquals(expected.formatted(revision), recorder.sent.get(i));
      recorder.complete(i);
    }

    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "9", IDE_CLAIM, 5L)));
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"9\",\"intents\":[]}", recorder.sent.get(2));
  }

  @Test
  void backpressureRevokesUsageBeforeTheErrorFrameIsSent() throws Exception {
    rebuildHandler(1);
    handler.afterConnectionEstablished(springSession);
    ConnectionIdentity identity = connectedIdentity();
    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    assertTrue(browserUseRegistry.usage(identity).isPresent());

    // ack 在途占满唯一槽位：heartbeat 入队失败应立即撤销使用证明，而不是等物理 close 回调。
    handler.heartbeat();
    assertFalse(
        browserUseRegistry.usage(identity).isPresent(),
        "failed connection must stop providing usage before the physical close");

    recorder.complete(0);
    assertEquals(
        "{\"type\":\"error\",\"code\":\"BACKPRESSURE\",\"message\":\"event queue is full\"}",
        recorder.sent.get(1));
    recorder.complete(1);
  }

  @Test
  void nativePingPongTimeoutClosesAndReleasesTheConnectionGeneration() throws Exception {
    handler.afterConnectionEstablished(springSession);
    ConnectionIdentity identity = connectedIdentity();
    handler.handleTextMessage(
        springSession, textMessage(ideUseFrame(IDE_DOCUMENT, "1", IDE_CLAIM, 5L)));
    recorder.completeFirst();
    assertTrue(browserUseRegistry.usage(identity).isPresent());

    long start = nowNanos.get();
    long second = TimeUnit.SECONDS.toNanos(15);
    handler.ping(start + second);
    assertEquals(1, recorder.pings.size());
    nowNanos.set(start + second);
    handler.handlePongMessage(springSession, new PongMessage());

    handler.ping(start + 2 * second);
    assertEquals(2, recorder.pings.size());
    handler.ping(start + 3 * second);
    assertEquals(3, recorder.pings.size());
    verify(springSession, never()).close(any());

    handler.ping(start + 4 * second);
    assertFalse(browserUseRegistry.usage(identity).isPresent());
    ArgumentCaptor<Integer> reason = ArgumentCaptor.forClass(Integer.class);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(reason.capture(), any(String.class), any(Callback.class));
    assertEquals(StatusCode.TRY_AGAIN_LATER, reason.getValue());
  }

  @Test
  void pingIsQueuedBehindInFlightTextAndSharesTheBoundedQueue() throws Exception {
    rebuildHandler(2);
    handler.afterConnectionEstablished(springSession);

    handler.heartbeat(); // 在途文本
    handler.ping();
    assertEquals(1, recorder.sent.size());
    assertTrue(recorder.pings.isEmpty(), "ping must not overtake in-flight text");

    recorder.completeFirst();
    assertEquals(1, recorder.pings.size());

    rebuildHandler(1);
    handler.afterConnectionEstablished(springSession);
    handler.heartbeat(); // 占满唯一槽位
    handler.ping(); // 入队失败，进入 backpressure 关闭路径
    assertEquals(1, recorder.sent.size());
    assertTrue(recorder.pings.isEmpty());

    recorder.completeFirst();
    assertEquals(
        "{\"type\":\"error\",\"code\":\"BACKPRESSURE\",\"message\":\"event queue is full\"}",
        recorder.sent.get(1));
  }

  @Test
  void threadSubscribeAcknowledgesWithZeroCursor() throws Exception {
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

    JsonNode ack = JsonMapper.builder().build().readTree(recorder.sent.get(0));
    assertEquals("subscribed", ack.path("type").asText());
    assertEquals("0", ack.path("cursor").asText());
    assertEquals(THREAD.toString(), ack.path("resource").path("id").asText());
  }

  @Test
  void duplicateSubscribeIsIdempotent() {
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

    verify(threadSnapshotSource, times(1)).subscribe(any(), any());
    verify(realtimeSource, times(1)).subscribe(any(), any(), any());
  }

  @Test
  void unsubscribeReleasesTheSubscription() throws Exception {
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, versionHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);
    handler.afterConnectionEstablished(springSession);

    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    handler.handleTextMessage(springSession, textMessage(unsubscribeFrame(THREAD)));

    verify(versionHandle).close();
    verify(realtimeHandle).close();
  }

  @Test
  void invalidFrameSendsErrorThenClosesWithProtocolError() throws Exception {
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage("{\"op\":\"subscribe\"}"));

    assertEquals(1, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"INVALID_FRAME\",\"message\":\"invalid frame: frame.type"
            + " must be a string\"}",
        recorder.sent.get(0));
    recorder.complete(0);
    ArgumentCaptor<Integer> reasonCaptor = ArgumentCaptor.forClass(Integer.class);
    verify(springSession, never()).close(any());
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(reasonCaptor.capture(), any(String.class), any(Callback.class));
    assertEquals(StatusCode.PROTOCOL, reasonCaptor.getValue());
  }

  @Test
  void unknownResourceSendsResourceErrorAndKeepsConnectionOpen() throws Exception {
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenThrow(new IllegalArgumentException("unknown thread: " + THREAD));
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

    assertEquals(1, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not"
            + " found\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"}}",
        recorder.sent.get(0));
    recorder.complete(0);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession(), never())
        .close(any(int.class), any(String.class), any(Callback.class));

    // 连接保持：后续合法帧仍被处理。
    doReturn(subscribed(0L, () -> {})).when(threadSnapshotSource).subscribe(any(), any());
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    assertEquals(2, recorder.sent.size());
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"cursor\":\"0\"}",
        recorder.sent.get(1));
  }

  @Test
  void snapshotFailureIsReportedAsResourceErrorWithoutResync() throws Exception {
    Queue<Runnable> tasks = new ArrayDeque<>();
    HarnessInvalidationChanges executionTree = mock(HarnessInvalidationChanges.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(0L, () -> {}));
    ThreadTreeSnapshotPublisher publisher =
        new ThreadTreeSnapshotPublisher(
            tasks::add,
            ignored -> {
              throw new IllegalStateException("projection failed");
            });
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> 512,
            publisher);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    handler.afterConnectionEstablished(springSession);

    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertEquals(1, recorder.sent.size(), "ack must be sent before the initial snapshot failure");
    tasks.remove().run();
    recorder.complete(0);

    assertEquals(2, recorder.sent.size());
    assertTrue(recorder.sent.get(1).contains("\"code\":\"TREE_SNAPSHOT_FAILED\""));
    assertTrue(recorder.sent.get(1).contains("\"type\":\"error\""));
    assertFalse(recorder.sent.get(1).contains("\"type\":\"resync\""));
  }

  @Test
  void threadTreeAdmissionRejectsBeforeSubscription() throws Exception {
    HarnessInvalidationChanges executionTree = mock(HarnessInvalidationChanges.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    hub.close();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> 512,
            treePublisher(),
            null,
            null,
            ignored -> {
              throw new IllegalArgumentException("private execution tree");
            });

    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertEquals(1, recorder.sent.size());
    assertTrue(recorder.sent.getFirst().contains("RESOURCE_NOT_FOUND"));
    verify(executionTree, never()).subscribe(any(), any());
  }

  @Test
  void refreshRejectsUnsupportedAndUnsubscribedResources() throws Exception {
    handler.afterConnectionEstablished(springSession);

    handler.handleTextMessage(
        springSession,
        textMessage("{\"type\":\"refresh\",\"resource\":{\"kind\":\"environments\"}}"));
    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));

    assertEquals(1, recorder.sent.size());
    assertTrue(recorder.sent.get(0).contains("\"code\":\"INVALID_REFRESH_RESOURCE\""));
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    assertTrue(recorder.sent.get(1).contains("\"code\":\"RESOURCE_NOT_SUBSCRIBED\""));
    assertTrue(recorder.sent.get(1).contains("\"kind\":\"thread-tree\""));
    verify(springSession, never()).close(any());
  }

  @Test
  void refreshWithRevokedSessionClosesWithoutRequestingSnapshot() throws Exception {
    AutoCloseable release = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, release));
    hub = spy(hub);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    handler.afterConnectionEstablished(springSession);
    String resource = "{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}";
    handler.handleTextMessage(
        springSession, textMessage("{\"type\":\"subscribe\",\"resource\":" + resource + "}"));
    recorder.completeFirst();

    // 不推进时钟：下一次正常 refresh 自身必须发现登录已撤销。
    when(accounts.authenticate("test-session")).thenReturn(Optional.empty());
    handler.handleTextMessage(
        springSession, textMessage("{\"type\":\"refresh\",\"resource\":" + resource + "}"));

    verify(hub, never()).requestThreadSnapshot(any());
    verify(release).close();
    assertEquals(
        "{\"type\":\"error\",\"code\":\"NOT_AUTHENTICATED\",\"message\":\"Login required\"}",
        recorder.sent.getLast());
    recorder.complete(1);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(eq(4001), eq("NOT_AUTHENTICATED"), any(Callback.class));
  }

  @Test
  void refreshChecksOnlyItsTargetWithoutPostponingPeriodicRevalidation() throws Exception {
    HarnessInvalidationChanges executionTree = mock(HarnessInvalidationChanges.class);
    AutoCloseable releaseTree = mock(AutoCloseable.class);
    AutoCloseable releaseCanvas = mock(AutoCloseable.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(0L, releaseTree));
    when(canvasVersionSource.subscribe(any(), any()))
        .thenReturn(new SourceSubscribed(3L, releaseCanvas));
    hub = spy(hub);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    handler.afterConnectionEstablished(springSession);
    String tree = "{\"kind\":\"thread-tree\",\"id\":\"" + THREAD + "\"}";
    String canvas = "{\"kind\":\"canvas\",\"id\":\"" + CANVAS_KEY.id() + "\"}";
    handler.handleTextMessage(
        springSession, textMessage("{\"type\":\"subscribe\",\"resource\":" + tree + "}"));
    recorder.completeFirst();
    assertTrue(recorder.sent.getLast().contains("\"name\":\"snapshot\""));
    recorder.complete(1);
    handler.handleTextMessage(
        springSession, textMessage("{\"type\":\"subscribe\",\"resource\":" + canvas + "}"));
    recorder.complete(2);

    // 两项资源都失权，但主动动作只裁决其目标，空闲订阅仍由原周期回收。
    when(access.allowsThread(any(), eq(THREAD))).thenReturn(false);
    when(access.allows(any(), any(), eq(CANVAS_KEY.id()))).thenReturn(false);
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(58));
    handler.handleTextMessage(
        springSession, textMessage("{\"type\":\"refresh\",\"resource\":" + tree + "}"));

    verify(hub, never()).requestThreadTreeSnapshot(THREAD_TREE_KEY);
    verify(releaseTree).close();
    verify(releaseCanvas, never()).close();
    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"Resource not found\",\"resource\":"
            + tree
            + "}",
        recorder.sent.getLast());
    recorder.complete(3);
    nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(2));
    handler.heartbeatTick();
    verify(releaseCanvas).close();
    assertTrue(recorder.sent.getLast().contains("RESOURCE_NOT_FOUND"));
    assertTrue(recorder.sent.getLast().contains(canvas));
    recorder.complete(4);
    assertTrue(recorder.sent.getLast().contains("\"type\":\"heartbeat\""));
  }

  @Test
  void refreshRequiresExistingSubscriptionAndRequestsTheSharedPublisher() throws Exception {
    HarnessInvalidationChanges executionTree = mock(HarnessInvalidationChanges.class);
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any())).thenReturn(subscribed(0L, () -> {}));
    hub = spy(hub);
    doReturn(true).when(hub).requestThreadTreeSnapshot(THREAD_TREE_KEY);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    handler.afterConnectionEstablished(springSession);

    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));

    verify(hub, times(2)).requestThreadTreeSnapshot(THREAD_TREE_KEY);
    verify(executionTree).subscribe(any(), any());
    assertEquals(1, recorder.sent.size(), "refresh does not enqueue another subscribed ack");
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
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

    resync.get().run();
    assertEquals(1, recorder.sent.size(), "resync frame must wait behind the in-flight ack");
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    assertEquals(
        "{\"type\":\"resync\",\"resource\":{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}}",
        recorder.sent.get(1));
  }

  @Test
  void heartbeatUsesTheExistingAsyncQueueAndStopsAfterConnectionClose() {
    handler.afterConnectionEstablished(springSession);

    handler.heartbeat();

    assertEquals(List.of("{\"type\":\"heartbeat\"}"), recorder.sent);
    handler.afterConnectionClosed(springSession, CloseStatus.NORMAL);
    handler.heartbeat();
    assertEquals(1, recorder.sent.size());
  }

  @Test
  void heartbeatBackpressureClosesTheConnection() throws Exception {
    rebuildHandler(1);
    handler.afterConnectionEstablished(springSession);

    handler.heartbeat(); // heartbeat 在途，占满容量
    handler.heartbeat(); // 入队失败，error 排在在途 heartbeat 后

    assertEquals(List.of("{\"type\":\"heartbeat\"}"), recorder.sent);
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"BACKPRESSURE\",\"message\":\"event queue is full\"}",
        recorder.sent.get(1));
    recorder.complete(1);
    ArgumentCaptor<Integer> reasonCaptor = ArgumentCaptor.forClass(Integer.class);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(reasonCaptor.capture(), any(String.class), any(Callback.class));
    assertEquals(StatusCode.TRY_AGAIN_LATER, reasonCaptor.getValue());
  }

  @Test
  void ackEnqueueFailureClosesFreshSubscriptionWithoutKeepingIt() throws Exception {
    AutoCloseable versionHandle1 = mock(AutoCloseable.class);
    AutoCloseable versionHandle2 = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, versionHandle1));
    when(canvasVersionSource.subscribe(any(), any()))
        .thenReturn(new SourceSubscribed(3L, versionHandle2));
    // 容量 1：第一个订阅的 ack 在途后，第二个订阅的 ack 必然入队失败。
    rebuildHandler(1);
    handler.afterConnectionEstablished(springSession);

    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"canvas\",\"id\":\""
                + CANVAS_KEY.id()
                + "\"}}"));

    // 第二个订阅的 ack 入队失败：刚建订阅必须释放（不 activate、不留在订阅表），并回 BACKPRESSURE 后关闭。
    verify(versionHandle2).close();
    assertEquals(1, recorder.sent.size(), "error frame must wait behind the in-flight ack");
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"BACKPRESSURE\",\"message\":\"event queue is full\"}",
        recorder.sent.get(1));
    recorder.complete(1);
    ArgumentCaptor<Integer> reasonCaptor = ArgumentCaptor.forClass(Integer.class);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(reasonCaptor.capture(), any(String.class), any(Callback.class));
    assertEquals(StatusCode.TRY_AGAIN_LATER, reasonCaptor.getValue());

    // fail 已关闭本代际：迟到 subscribe 不得重新建立上游。
    verify(canvasVersionSource, times(1)).subscribe(any(), any());
  }

  @Test
  void subscribedThreadRefreshPublishesFullSnapshotWithoutTransportCursor() throws Exception {
    hub.close();
    snapshotScheduler = Executors.newSingleThreadScheduledExecutor();
    List<List<UUID>> cursorsSeen = new ArrayList<>();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            Runnable::run,
            (threadId, cursors) -> {
              cursorsSeen.add(cursors);
              return cursors.stream()
                  .map(
                      cursor -> {
                        HarnessThreadDTO thread = new HarnessThreadDTO();
                        thread.setThreadId(THREAD.toString());
                        thread.setHeadEntryId("00000000-0000-0000-0000-000000000007");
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
            canvasVersionSource,
            environmentChangeSource,
            () -> DEFAULT_SENDER_CAPACITY,
            treePublisher(),
            publisher);
    rebuildHandler(DEFAULT_SENDER_CAPACITY);
    handler.afterConnectionEstablished(springSession);
    String subscribe =
        "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"afterEntryId\":\"00000000-0000-0000-0000-000000000002\"}";
    handler.handleTextMessage(springSession, textMessage(subscribe));
    assertEquals(1, recorder.sent.size());
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    JsonNode incremental = JsonMapper.builder().build().readTree(recorder.sent.get(1));
    assertEquals("snapshot", incremental.path("name").asText());
    assertEquals(
        "00000000-0000-0000-0000-000000000002",
        incremental.path("data").path("baseEntryId").asText());
    assertFalse(incremental.has("cursor"));

    handler.handleTextMessage(
        springSession,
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
    AtomicReference<Consumer<HarnessInvalidationChanges.Event>> invalidation =
        captureThreadInvalidation();
    HarnessThreadSnapshotDTO oversizedSnapshot = versionedSnapshot(7L, "large-".repeat(300));
    HarnessThreadSnapshotDTO healthySnapshot = versionedSnapshot(8L, "small");
    AtomicReference<HarnessThreadSnapshotDTO> current = new AtomicReference<>(oversizedSnapshot);
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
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
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

    assertEquals(1, recorder.sent.size(), "the oversized catch-up waits behind the subscribed ACK");
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    JsonNode ref = JsonMapper.builder().build().readTree(recorder.sent.get(1));
    assertEquals("snapshot-ref", ref.path("type").asText());
    assertEquals("thread", ref.path("resource").path("kind").asText());
    assertEquals(THREAD.toString(), ref.path("resource").path("id").asText());
    // version 是顶层字段（与 resource 同级）且取真实 DTO value，不是合成 cursor。
    assertEquals("7", ref.path("version").asText());
    assertTrue(ref.path("version").isString());
    assertFalse(ref.has("name"));
    assertFalse(ref.has("data"));

    // 快照变小后同一 socket 继续收到普通快照，不需要 refresh 或重连。
    recorder.complete(1);
    current.set(healthySnapshot);
    invalidation.get().accept(new HarnessInvalidationChanges.Event.Changed(THREAD));
    assertEquals(3, recorder.sent.size());
    JsonNode healthy = JsonMapper.builder().build().readTree(recorder.sent.get(2));
    assertEquals("event", healthy.path("type").asText());
    assertEquals("snapshot", healthy.path("name").asText());
    assertEquals("8", healthy.path("data").path("version").asText());
    recorder.complete(2);

    // 正常快照交付后溢出簿记已清除：即使同一 version 再溢出也必须重新提示。
    current.set(oversizedSnapshot);
    invalidation.get().accept(new HarnessInvalidationChanges.Event.Changed(THREAD));
    assertEquals(4, recorder.sent.size(), "a normal snapshot must clear the overflow dedup state");
    JsonNode repeatedRef = JsonMapper.builder().build().readTree(recorder.sent.get(3));
    assertEquals("snapshot-ref", repeatedRef.path("type").asText());
    assertEquals("7", repeatedRef.path("version").asText());
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession(), never())
        .close(any(int.class), any(String.class), any(Callback.class));
  }

  /**
   * 测试意图：同一订阅内重复的相同溢出 version 只提示一次（不制造 HTTP 回读循环），更大 version 允许再次提示， 退订清除去重状态；正常快照也清除去重（refresh
   * 不清除，契约只含这两种）。
   */
  @Test
  void oversizedThreadSnapshotRefDeduplicatesPerVersionAndClearsOnUnsubscribe() throws Exception {
    hub.close();
    AtomicReference<Consumer<HarnessInvalidationChanges.Event>> invalidation =
        captureThreadInvalidation();
    AtomicLong version = new AtomicLong(7L);
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            Runnable::run,
            (threadId, cursors) ->
                cursors.stream()
                    .map(cursor -> versionedSnapshot(version.get(), "large-".repeat(300)))
                    .toList(),
            snapshotScheduler);
    hub = threadHub(publisher);
    rebuildHandler(DEFAULT_SENDER_CAPACITY, snapshotRefBudget(versionedSnapshot(7L, "small")));
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());

    // 相同 version 的再次溢出：不再重复提示。
    invalidation.get().accept(new HarnessInvalidationChanges.Event.Changed(THREAD));
    assertEquals(2, recorder.sent.size(), "the same overflowed version must not repeat a ref");

    // 更大 version 可以再次提示。
    version.set(9L);
    invalidation.get().accept(new HarnessInvalidationChanges.Event.Changed(THREAD));
    recorder.complete(1);
    assertEquals(3, recorder.sent.size());
    assertEquals(
        "9", JsonMapper.builder().build().readTree(recorder.sent.get(2)).path("version").asText());
    recorder.complete(2);

    // 退订后重新订阅同一 version：去重状态已清除，因此可以重新提示。
    handler.handleTextMessage(springSession, textMessage(unsubscribeFrame(THREAD)));
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    assertEquals(4, recorder.sent.size(), "resubscribe acks before the ref");
    recorder.complete(3);
    assertEquals(5, recorder.sent.size());
    assertEquals(
        "9", JsonMapper.builder().build().readTree(recorder.sent.get(4)).path("version").asText());
    recorder.complete(4);

    // 显式 refresh 不在去重契约内：同一 version 仍不重复提示。
    handler.handleTextMessage(
        springSession,
        textMessage(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}}"));
    assertEquals(5, recorder.sent.size(), "refresh must not clear the overflow dedup state");
  }

  /**
   * 测试意图：执行树单帧超限不再按发送积压关闭整个 socket，而是发不带 version 的 {@code snapshot-ref}；同一 socket 上后续变化的较小树照常作为普通
   * {@code event} 投递。
   */
  @Test
  void oversizedThreadTreeSnapshotSendsRefWithoutVersionAndKeepsConnection() throws Exception {
    HarnessInvalidationChanges executionTree = mock(HarnessInvalidationChanges.class);
    AtomicReference<Consumer<HarnessInvalidationChanges.Event>> treeChange =
        new AtomicReference<>();
    when(harnessChanges.executionTree()).thenReturn(executionTree);
    when(executionTree.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              treeChange.set(invocation.getArgument(1));
              return subscribed(0L, () -> {});
            });
    AtomicBoolean oversized = new AtomicBoolean(true);
    ThreadTreeSnapshotPublisher publisher =
        new ThreadTreeSnapshotPublisher(
            Runnable::run,
            ignored -> List.of(oversized.get() ? largeTreeNode("large") : smallTreeNode("small")));
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> DEFAULT_SENDER_CAPACITY,
            publisher);
    rebuildHandler(DEFAULT_SENDER_CAPACITY, treeSnapshotRefBudget());
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(
        springSession,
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
    treeChange.get().accept(new HarnessInvalidationChanges.Event.Changed(THREAD));
    assertEquals(3, recorder.sent.size());
    JsonNode healthy = JsonMapper.builder().build().readTree(recorder.sent.get(2));
    assertEquals("event", healthy.path("type").asText());
    assertEquals("snapshot", healthy.path("name").asText());
    assertEquals("small", healthy.path("data").path("nodes").get(0).path("name").asText());
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession(), never())
        .close(any(int.class), any(String.class), any(Callback.class));
  }

  @Test
  void realtimeBackpressureClosesTheConnection() throws Exception {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    // Realtime frames still use the existing per-connection bounded FIFO; overflow closes it.
    rebuildHandler(2);
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    recorder.complete(0);
    realtimeConsumer.get().accept(modelDelta(6L));
    recorder.complete(1);
    realtimeConsumer.get().accept(modelDelta(7L));
    realtimeConsumer.get().accept(modelDelta(8L));
    realtimeConsumer.get().accept(modelDelta(9L));

    assertEquals(3, recorder.sent.size());
    recorder.complete(2);
    assertEquals(4, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"BACKPRESSURE\",\"message\":\"event queue is full\"}",
        recorder.sent.get(3));
    recorder.complete(3);
    ArgumentCaptor<Integer> reasonCaptor = ArgumentCaptor.forClass(Integer.class);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(reasonCaptor.capture(), any(String.class), any(Callback.class));
    assertEquals(StatusCode.TRY_AGAIN_LATER, reasonCaptor.getValue());
  }

  @Test
  void disconnectReleasesAllSubscriptions() throws Exception {
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, versionHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

    handler.afterConnectionClosed(springSession, CloseStatus.NORMAL);

    verify(versionHandle).close();
    verify(realtimeHandle).close();
  }

  @Test
  void shutdownClosesLiveConnectionsWithServiceRestartAndReleasesSubscriptions() throws Exception {
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, versionHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);
    handler.afterConnectionEstablished(springSession);
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

    handler.shutdown();

    // 订阅立即释放；error 帧排在在途 ack 之后作为最后一帧，出队后以 1012 关闭会话。
    verify(versionHandle).close();
    verify(realtimeHandle).close();
    assertEquals(1, recorder.sent.size(), "error frame must wait behind the in-flight ack");
    recorder.complete(0);
    assertEquals(2, recorder.sent.size());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"SEND_FAILED\",\"message\":\"event channel is shutting"
            + " down\"}",
        recorder.sent.get(1));
    recorder.complete(1);
    ArgumentCaptor<Integer> reasonCaptor = ArgumentCaptor.forClass(Integer.class);
    verify((Session) ((NativeWebSocketSession) springSession).getNativeSession())
        .close(reasonCaptor.capture(), any(String.class), any(Callback.class));
    assertEquals(StatusCode.SERVICE_RESTART, reasonCaptor.getValue());

    // 幂等：再次 shutdown 与后续帧均安全。
    handler.shutdown();
    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
    verify(threadSnapshotSource, times(1)).subscribe(any(), any());
  }

  @Test
  void subscribeAfterConnectionCloseIsIgnored() {
    handler.afterConnectionEstablished(springSession);
    handler.afterConnectionClosed(springSession, CloseStatus.NORMAL);

    handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));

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
              return subscribed(0L, versionHandle);
            })
        .when(threadSnapshotSource)
        .subscribe(any(), any());
    handler.afterConnectionEstablished(springSession);

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> frame =
          executor.submit(
              () -> handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD))));
      assertTrue(establishing.await(5, TimeUnit.SECONDS), "subscribe must reach hub establish");
      executor
          .submit(() -> handler.afterConnectionClosed(springSession, CloseStatus.NORMAL))
          .get(5, TimeUnit.SECONDS);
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
    // 第二个帧在第一个订阅 ack 入队后、登记前到达。closeLock 串行两个帧，
    // 第二个帧只能看到已登记状态并幂等返回，不能建立或覆盖另一份订阅。
    AutoCloseable versionHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, versionHandle));
    CountDownLatch ackEnqueued = new CountDownLatch(1);
    CountDownLatch ackRelease = new CountDownLatch(1);
    CountDownLatch secondTaskStarted = new CountDownLatch(1);
    Session jettySession = (Session) ((NativeWebSocketSession) springSession).getNativeSession();
    doAnswer(
            inv -> {
              String text = inv.getArgument(0);
              Callback callback = inv.getArgument(1);
              if (text.contains("\"type\":\"connected\"")) {
                recorder.connectedFrame = text;
                callback.succeed();
                return null;
              }
              ackEnqueued.countDown();
              ackRelease.await();
              recorder.sent.add(text);
              recorder.callbacks.add(callback);
              return null;
            })
        .when(jettySession)
        .sendText(any(String.class), any(Callback.class));
    handler.afterConnectionEstablished(springSession);

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> first =
          executor.submit(
              () -> handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD))));
      assertTrue(ackEnqueued.await(5, TimeUnit.SECONDS), "first subscribe must reach ack enqueue");
      Future<?> second =
          executor.submit(
              () -> {
                secondTaskStarted.countDown();
                handler.handleTextMessage(springSession, textMessage(subscribeFrame(THREAD)));
              });
      assertTrue(secondTaskStarted.await(5, TimeUnit.SECONDS), "second frame task must start");
      ackRelease.countDown(); // 放行第一个订阅登记
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    verify(threadSnapshotSource, times(1)).subscribe(any(), any()); // 重复帧只建立一次上游
    handler.handleTextMessage(springSession, textMessage(unsubscribeFrame(THREAD)));
    verify(versionHandle).close(); // 只登记了一个订阅：unsubscribe 后上游必须释放
  }

  private static String subscribeFrame(UUID threadId) {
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
        {"type":"ide-use","browserSessionId":"%s","revision":"%s","views":[
          {"environmentId":"%s","viewId":"%s","claimId":"%s","bindingEpoch":"%d"}]}
        """
        .formatted(browserSessionId, revision, IDE_ENVIRONMENT, IDE_VIEW, claimId, bindingEpoch);
  }

  private static String unsubscribeFrame(UUID threadId) {
    return "{\"type\":\"unsubscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
        + threadId
        + "\"}}";
  }

  /** 捕获 Thread 快照失效订阅的本地回调，供用例主动驱动重新投影。 */
  private AtomicReference<Consumer<HarnessInvalidationChanges.Event>> captureThreadInvalidation() {
    snapshotScheduler = Executors.newSingleThreadScheduledExecutor();
    AtomicReference<Consumer<HarnessInvalidationChanges.Event>> invalidation =
        new AtomicReference<>();
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              invalidation.set(invocation.getArgument(1));
              return subscribed(0L, () -> {});
            });
    return invalidation;
  }

  /** 用给定 Thread 快照发布器重建 hub（快照使用 Runnable::run 同步投影，便于断言帧顺序）。 */
  private ApplicationEventHub threadHub(ThreadSnapshotPublisher publisher) {
    return new ApplicationEventHub(
        harnessChanges,
        realtimeSource,
        realtimeSubscriptions,
        canvasVersionSource,
        environmentChangeSource,
        () -> DEFAULT_SENDER_CAPACITY,
        treePublisher(),
        publisher);
  }

  private static ThreadTreeSnapshotPublisher treePublisher() {
    return new ThreadTreeSnapshotPublisher(Runnable::run, ignored -> List.of());
  }

  /** 最小可发送的 Thread 快照；名称决定单帧体积。 */
  private static HarnessThreadSnapshotDTO snapshotWithName(String name) {
    HarnessThreadDTO thread = new HarnessThreadDTO();
    thread.setThreadId(THREAD.toString());
    thread.setHeadEntryId("00000000-0000-0000-0000-000000000007");
    thread.setName(name);
    HarnessThreadSnapshotDTO snapshot = new HarnessThreadSnapshotDTO();
    snapshot.setThread(thread);
    snapshot.setEntries(List.of());
    snapshot.setToolInvocations(List.of());
    return snapshot;
  }

  /** 带真实 DTO version 的最小 Thread 快照。 */
  private static HarnessThreadSnapshotDTO versionedSnapshot(long version, String name) {
    HarnessThreadSnapshotDTO snapshot = snapshotWithName(name);
    snapshot.setVersion(version);
    return snapshot;
  }

  /** 写入帧的真实 UTF-8 字节数：测试据此选择单帧预算，不硬编码期望体积。 */
  private static int frameBytes(Signal signal, ResourceKey resource) {
    return testCodec().event(resource, signal).getBytes(StandardCharsets.UTF_8).length;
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
            new Signal.ThreadTreeSnapshot(List.of(smallTreeNode("small"))), THREAD_TREE_KEY)
        + 64L;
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

  private static RealtimeEvent modelDelta(long sequence) {
    return new RealtimeEvent.ModelDelta(
        THREAD,
        new UUID(0L, 9L),
        1,
        sequence,
        new ProviderStreamEvent.TextDelta("delta-" + sequence),
        Instant.parse("2026-08-05T00:00:00Z"));
  }

  private static TextMessage textMessage(String payload) {
    return new TextMessage(payload);
  }

  private static WebSocketSession newMockSession(
      String sessionId, StudioPrincipal principal, String token, SentRecorder sessionRecorder) {
    return newMockSession(sessionId, principal, token, sessionRecorder, ignored -> {});
  }

  private static WebSocketSession newMockSession(
      String sessionId,
      StudioPrincipal principal,
      String token,
      SentRecorder sessionRecorder,
      Consumer<String> onTextSent) {
    Session jettySession = mock(Session.class);
    doAnswer(
            inv -> {
              String text = inv.getArgument(0);
              Callback callback = inv.getArgument(1);
              if (text.contains("\"type\":\"connected\"")) {
                sessionRecorder.connectedFrame = text;
                callback.succeed();
                return null;
              }
              sessionRecorder.sent.add(text);
              sessionRecorder.callbacks.add(callback);
              onTextSent.accept(text);
              return null;
            })
        .when(jettySession)
        .sendText(any(String.class), any(Callback.class));
    doAnswer(
            inv -> {
              sessionRecorder.pings.add(inv.getArgument(0));
              Callback callback = inv.getArgument(1);
              if (callback != null) {
                callback.succeed();
              }
              return null;
            })
        .when(jettySession)
        .sendPing(any(ByteBuffer.class), any(Callback.class));
    WebSocketSession mockSession =
        mock(WebSocketSession.class, withSettings().extraInterfaces(NativeWebSocketSession.class));
    when(mockSession.getId()).thenReturn(sessionId);
    when(mockSession.getAttributes())
        .thenReturn(
            Map.of(
                StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                principal,
                StudioAccountHandshakeInterceptor.TOKEN_ATTRIBUTE,
                token));
    when(((NativeWebSocketSession) mockSession).getNativeSession()).thenReturn(jettySession);
    return mockSession;
  }

  private static final class SentRecorder {
    private final List<String> sent = new ArrayList<>();
    private final List<Callback> callbacks = new ArrayList<>();
    private final List<ByteBuffer> pings = new ArrayList<>();
    private final List<Callback> pingCallbacks = new ArrayList<>();
    private String connectedFrame;

    private void complete(int index) {
      callbacks.get(index).succeed();
    }

    private void completeFirst() {
      callbacks.getFirst().succeed();
    }

    private void completePing(int index) {
      pingCallbacks.get(index).succeed();
    }
  }
}
