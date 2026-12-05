package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import fun.fengwk.kkstudio.canvas.notification.CanvasVersionEventSource;
import fun.fengwk.kkstudio.harness.api.HarnessChangeSubscription;
import fun.fengwk.kkstudio.harness.api.HarnessChangeSubscriptions;
import fun.fengwk.kkstudio.harness.api.HarnessInvalidationChanges;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.platform.events.SourceSubscribed;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Sink;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** ApplicationEventHub：资源上游 refcount 生命周期、ack cursor、激活前缓冲与 fan-out 过滤。 */
class ApplicationEventHubTest {

  private static final UUID THREAD = new UUID(0L, 1L);
  private static final UUID CANVAS = new UUID(0L, 2L);
  private static final ResourceKey THREAD_KEY = new ResourceKey(ResourceKind.THREAD, THREAD);
  private static final ResourceKey CANVAS_KEY = new ResourceKey(ResourceKind.CANVAS, CANVAS);
  private static final ResourceKey THREAD_TREE_KEY =
      new ResourceKey(ResourceKind.THREAD_TREE, THREAD);

  /** Hub 构造注入的缓冲上限：足够小以便测试溢出折叠路径，同时 > 1 覆盖多信号缓冲。 */
  private static final int BUFFER_CAPACITY = 8;

  private HarnessInvalidationChanges threadSnapshotSource;
  private RealtimeEventSource realtimeSource;
  private RealtimeSubscriptionService realtimeSubscriptions;
  private CanvasVersionEventSource canvasVersionSource;
  private HarnessInvalidationChanges executionTreeChangeSource;
  private HarnessInvalidationChanges interactionChangeSource;
  private NotificationInvalidationSource environmentChangeSource;
  private HarnessChangeSubscriptions harnessChanges;
  private ApplicationEventHub hub;

  @BeforeEach
  void setUp() {
    threadSnapshotSource = mock(HarnessInvalidationChanges.class);
    realtimeSource = mock(RealtimeEventSource.class);
    realtimeSubscriptions = mock(RealtimeSubscriptionService.class);
    canvasVersionSource = mock(CanvasVersionEventSource.class);
    executionTreeChangeSource = mock(HarnessInvalidationChanges.class);
    interactionChangeSource = mock(HarnessInvalidationChanges.class);
    environmentChangeSource = mock(NotificationInvalidationSource.class);
    harnessChanges = mock(HarnessChangeSubscriptions.class);
    when(harnessChanges.threadSnapshots()).thenReturn(threadSnapshotSource);
    when(harnessChanges.executionTree()).thenReturn(executionTreeChangeSource);
    when(harnessChanges.interactions()).thenReturn(interactionChangeSource);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, () -> {}));
    when(canvasVersionSource.subscribe(any(), any()))
        .thenReturn(new SourceSubscribed(3L, () -> {}));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(() -> {});
    when(executionTreeChangeSource.subscribe(any(), any())).thenReturn(subscribed(0L, () -> {}));
    when(interactionChangeSource.subscribe(any(), any())).thenReturn(subscribed(0L, () -> {}));
    when(environmentChangeSource.subscribe(any(), any())).thenReturn(() -> {});
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> BUFFER_CAPACITY,
            treePublisher());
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

  @Test
  void eachLocalTreeSubscriberGetsAForcedSnapshotAndRefreshesShareThePublisher() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    HarnessThreadTreeNodeDTO node = new HarnessThreadTreeNodeDTO();
    node.setThreadId(THREAD.toString());
    node.setName("root");
    List<HarnessThreadTreeNodeDTO> nodes = List.of(node);
    ThreadTreeSnapshotPublisher publisher =
        new ThreadTreeSnapshotPublisher(tasks::add, ignored -> nodes);
    ApplicationEventHub snapshotHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> BUFFER_CAPACITY,
            publisher);
    List<Signal> firstReceived = new ArrayList<>();
    Subscription first = snapshotHub.subscribe(THREAD_TREE_KEY, firstReceived::add);
    tasks.remove().run();
    first.activate();
    assertEquals(List.of(new Signal.ThreadTreeSnapshot(nodes)), firstReceived);

    List<Signal> secondReceived = new ArrayList<>();
    Subscription second = snapshotHub.subscribe(THREAD_TREE_KEY, secondReceived::add);
    assertEquals(1, tasks.size(), "a local subscriber forces a snapshot on the shared publisher");
    tasks.remove().run();
    second.activate();
    assertEquals(List.of(new Signal.ThreadTreeSnapshot(nodes)), secondReceived);

    assertTrue(snapshotHub.requestThreadTreeSnapshot(THREAD_TREE_KEY));
    assertTrue(snapshotHub.requestThreadTreeSnapshot(THREAD_TREE_KEY));
    assertEquals(1, tasks.size(), "concurrent refreshes share the in-flight publisher task");
    tasks.remove().run();
    assertEquals(
        3, firstReceived.size(), "the queued refreshes coalesce into one current snapshot");
    assertEquals(2, secondReceived.size());

    first.close();
    second.close();
    snapshotHub.close();
  }

  @Test
  void treeProjectionFailureIsReportedWithoutResync() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    ThreadTreeSnapshotPublisher publisher =
        new ThreadTreeSnapshotPublisher(
            tasks::add,
            ignored -> {
              throw new IllegalStateException("projection failed");
            });
    ApplicationEventHub snapshotHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> BUFFER_CAPACITY,
            publisher);
    List<Signal> received = new ArrayList<>();
    Subscription subscription = snapshotHub.subscribe(THREAD_TREE_KEY, received::add);

    tasks.remove().run();
    subscription.activate();

    assertEquals(List.of(new Signal.ThreadTreeSnapshotFailed()), received);
    assertTrue(tasks.isEmpty(), "failure must not schedule an automatic retry");
    subscription.close();
    snapshotHub.close();
  }

  @Test
  void firstThreadSubscribeEstablishesSnapshotAndRealtimeUpstreamsWithZeroAckCursor() {
    Subscription subscription = hub.subscribe(THREAD_KEY, sink());

    assertEquals(0L, subscription.cursor());
    verify(threadSnapshotSource).subscribe(any(UUID.class), any());
    verify(realtimeSource).subscribe(any(UUID.class), any(), any());
  }

  @Test
  void threadSnapshotAndRealtimeUpstreamsAreReleasedWhenLastSubscriberCloses() throws Exception {
    AutoCloseable snapshotHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(0L, snapshotHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);

    Subscription first = hub.subscribe(THREAD_KEY, sink());
    Subscription second = hub.subscribe(THREAD_KEY, sink());
    verify(threadSnapshotSource, times(1)).subscribe(any(), any());
    verify(realtimeSource, times(1)).subscribe(any(), any(), any());
    verify(realtimeSubscriptions, times(1)).register(any(), any());

    first.close();
    verify(snapshotHandle, never()).close();
    verify(realtimeHandle, never()).close();
    verify(realtimeSubscriptions, never()).unregister(any());

    second.close();
    verify(snapshotHandle).close();
    verify(realtimeHandle).close();
    verify(realtimeSubscriptions).unregister(THREAD);
  }

  /** Hub close 必须释放所有仍存活的 Thread 订阅登记，而不只是关闭本地上游。 */
  @Test
  void closingHubUnregistersEveryLiveThreadSubscription() {
    UUID otherThread = new UUID(0L, 9L);
    hub.subscribe(THREAD_KEY, sink());
    hub.subscribe(new ResourceKey(ResourceKind.THREAD, otherThread), sink());

    hub.close();

    verify(realtimeSubscriptions).unregister(THREAD);
    verify(realtimeSubscriptions).unregister(otherThread);
  }

  /** 首次登记失败只影响跨节点投递：本地 realtime 上游照常建立，并向该订阅缓冲一次 resync。 */
  @Test
  void registrationFailureKeepsLocalRealtimeAndBuffersResync() {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    doThrow(new IllegalStateException("database unavailable"))
        .when(realtimeSubscriptions)
        .register(any(), any());
    List<Signal> signals = new ArrayList<>();

    Subscription subscription = assertDoesNotThrow(() -> hub.subscribe(THREAD_KEY, signals::add));
    RealtimeEvent event = modelDelta("local");
    realtimeConsumer.get().accept(event);
    subscription.activate();

    assertEquals(List.of(new Signal.Resync(), new Signal.Realtime(event)), signals);
    verify(realtimeSubscriptions).register(any(), any());
  }

  /** 服务续租恢复时的锁外回调必须只向对应 Thread 的当前订阅投递 resync。 */
  @Test
  void renewalResyncCallbackFansOutToThreadSubscribers() {
    List<Signal> signals = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, signals::add);
    subscription.activate();
    ArgumentCaptor<Runnable> resync = ArgumentCaptor.forClass(Runnable.class);
    verify(realtimeSubscriptions).register(any(), resync.capture());

    resync.getValue().run();

    assertEquals(List.of(new Signal.Resync()), signals);
  }

  /** 注销失败只依赖租约过期兜底，不能让末个本地订阅释放失败。 */
  @Test
  void unregisterFailureDoesNotBreakLastRelease() {
    doThrow(new IllegalStateException("database unavailable"))
        .when(realtimeSubscriptions)
        .unregister(any());
    Subscription subscription = hub.subscribe(THREAD_KEY, sink());

    assertDoesNotThrow(subscription::close);
  }

  @Test
  void canvasSubscribeEstablishesVersionUpstreamAndRefcounts() {
    AtomicReference<AutoCloseable> versionHandle = new AtomicReference<>();
    when(canvasVersionSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              SourceSubscribed subscribed = new SourceSubscribed(3L, () -> {});
              versionHandle.set(subscribed.handle());
              return subscribed;
            });

    Subscription first = hub.subscribe(CANVAS_KEY, sink());
    Subscription second = hub.subscribe(CANVAS_KEY, sink());
    assertEquals(3L, first.cursor());
    verify(canvasVersionSource, times(1)).subscribe(any(), any());

    first.close();
    second.close();
  }

  @Test
  void realtimeEventsAreBufferedUntilActivateAndFlushedInOrder() {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    List<Signal> signals = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, signals::add);

    RealtimeEvent event = modelDelta("before activate");
    realtimeConsumer.get().accept(event);
    assertTrue(signals.isEmpty(), "events must be buffered before activate");

    subscription.activate();
    assertEquals(List.of(new Signal.Realtime(event)), signals);
  }

  @Test
  void threadSubscribeUsesZeroAckAndPreservesRealtimeWithoutVersionFrames() {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    List<Signal> signals = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, signals::add);
    subscription.activate();

    assertEquals(0L, subscription.cursor());
    RealtimeEvent event = modelDelta("retained realtime");
    realtimeConsumer.get().accept(event);
    assertEquals(List.of(new Signal.Realtime(event)), signals);
  }

  @Test
  void realtimeResyncAndEventsFanOutToEverySubscriber() {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    AtomicReference<Runnable> realtimeResync = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            inv -> {
              realtimeConsumer.set(inv.getArgument(1));
              realtimeResync.set(inv.getArgument(2));
              return (AutoCloseable) () -> {};
            });

    List<Signal> first = new ArrayList<>();
    List<Signal> second = new ArrayList<>();
    Subscription firstSub = hub.subscribe(THREAD_KEY, first::add);
    Subscription secondSub = hub.subscribe(THREAD_KEY, second::add);
    firstSub.activate();
    secondSub.activate();

    realtimeResync.get().run();
    assertEquals(List.of(new Signal.Resync()), first);
    assertEquals(List.of(new Signal.Resync()), second);

    RealtimeEvent event = modelDelta("hi");
    realtimeConsumer.get().accept(event);
    assertEquals(2, first.size(), "resync then realtime");
    assertEquals(new Signal.Realtime(event), first.get(1));
    assertEquals(2, second.size());
    assertEquals(new Signal.Realtime(event), second.get(1));

    realtimeResync.get().run();
    assertEquals(3, first.size());
    assertEquals(new Signal.Resync(), first.get(2));
  }

  @Test
  void multiplexesThreadAndCanvasSubscriptionsIndependently() {
    AtomicReference<Consumer<RealtimeEvent>> threadConsumer = new AtomicReference<>();
    AtomicReference<Consumer<CanvasVersionEventSource.Event>> canvasConsumer =
        new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            inv -> {
              threadConsumer.set(inv.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    when(canvasVersionSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              canvasConsumer.set(inv.getArgument(1));
              return new SourceSubscribed(3L, () -> {});
            });

    List<Signal> threadSignals = new ArrayList<>();
    List<Signal> canvasSignals = new ArrayList<>();
    Subscription threadSub = hub.subscribe(THREAD_KEY, threadSignals::add);
    Subscription canvasSub = hub.subscribe(CANVAS_KEY, canvasSignals::add);
    threadSub.activate();
    canvasSub.activate();

    RealtimeEvent event = modelDelta("thread event");
    threadConsumer.get().accept(event);
    canvasConsumer.get().accept(new CanvasVersionEventSource.Event(4L, false));
    assertEquals(List.of(new Signal.Realtime(event)), threadSignals);
    assertEquals(List.of(new Signal.Version("4")), canvasSignals);
  }

  /** Transport sinks and unsubscribe may contend on the connection lock, not on the Hub lock. */
  @Test
  void canReleaseWhileFanoutSinkIsWaiting() throws Exception {
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> environmentConsumer =
        new AtomicReference<>();
    when(environmentChangeSource.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              environmentConsumer.set(invocation.getArgument(1));
              return (Runnable) () -> {};
            });
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch unblock = new CountDownLatch(1);
    Subscription subscription =
        hub.subscribe(
            new ResourceKey(ResourceKind.ENVIRONMENTS, null),
            ignored -> {
              entered.countDown();
              try {
                assertTrue(unblock.await(5, TimeUnit.SECONDS));
              } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
              }
            });
    subscription.activate();
    try (ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> delivery =
          worker.submit(
              () ->
                  environmentConsumer
                      .get()
                      .accept(new NotificationInvalidationSource.Event.Resync()));
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        worker.submit(subscription::close).get(2, TimeUnit.SECONDS);
      } finally {
        unblock.countDown();
      }
      delivery.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void resourceKeysEnforceVersionedAndGlobalShapes() {
    assertThrows(NullPointerException.class, () -> new ResourceKey(ResourceKind.THREAD, null));
    assertThrows(NullPointerException.class, () -> new ResourceKey(ResourceKind.THREAD_TREE, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ResourceKey(ResourceKind.ENVIRONMENTS, UUID.randomUUID()));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ResourceKey(ResourceKind.INTERACTIONS, UUID.randomUUID()));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ResourceKey(ResourceKind.ENVIRONMENTS, UUID.randomUUID()));
  }

  @Test
  void treeChangesPublishCurrentSnapshotsForTheSubscribedRoot() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    AtomicReference<UUID> subscribedKey = new AtomicReference<>();
    AtomicReference<Consumer<HarnessInvalidationChanges.Event>> consumer = new AtomicReference<>();
    HarnessThreadTreeNodeDTO initialNode = new HarnessThreadTreeNodeDTO();
    initialNode.setThreadId(THREAD.toString());
    initialNode.setName("initial");
    HarnessThreadTreeNodeDTO updatedNode = new HarnessThreadTreeNodeDTO();
    updatedNode.setThreadId(THREAD.toString());
    updatedNode.setName("updated");
    AtomicReference<List<HarnessThreadTreeNodeDTO>> projection =
        new AtomicReference<>(List.of(initialNode));
    ThreadTreeSnapshotPublisher publisher =
        new ThreadTreeSnapshotPublisher(tasks::add, ignored -> projection.get());
    when(executionTreeChangeSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              subscribedKey.set(inv.getArgument(0));
              consumer.set(inv.getArgument(1));
              return subscribed(0L, () -> {});
            });
    ApplicationEventHub snapshotHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> BUFFER_CAPACITY,
            publisher);

    List<Signal> signals = new ArrayList<>();
    Subscription subscription = snapshotHub.subscribe(THREAD_TREE_KEY, signals::add);
    assertEquals(THREAD, subscribedKey.get(), "树上游必须按真实根订阅");
    assertEquals(0L, subscription.cursor());
    subscription.activate();
    tasks.remove().run();
    assertEquals(List.of(new Signal.ThreadTreeSnapshot(List.of(initialNode))), signals);

    projection.set(List.of(updatedNode));
    consumer.get().accept(new HarnessInvalidationChanges.Event.Changed(THREAD));
    tasks.remove().run();
    assertEquals(
        List.of(
            new Signal.ThreadTreeSnapshot(List.of(initialNode)),
            new Signal.ThreadTreeSnapshot(List.of(updatedNode))),
        signals);

    // Resync 强制发布当前权威快照，不再发送历史 changed/resync 提示。
    consumer.get().accept(new HarnessInvalidationChanges.Event.Resync());
    tasks.remove().run();
    assertEquals(new Signal.ThreadTreeSnapshot(List.of(updatedNode)), signals.getLast());
    assertEquals(3, signals.size());
    subscription.close();
    snapshotHub.close();
  }

  @Test
  void synchronousTreeInvalidationDuringSubscribeUsesTheRegisteredPublisherHandle() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    HarnessThreadTreeNodeDTO node = new HarnessThreadTreeNodeDTO();
    node.setThreadId(THREAD.toString());
    node.setName("synchronous");
    ThreadTreeSnapshotPublisher publisher =
        new ThreadTreeSnapshotPublisher(tasks::add, ignored -> List.of(node));
    when(executionTreeChangeSource.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              Consumer<HarnessInvalidationChanges.Event> callback = invocation.getArgument(1);
              callback.accept(new HarnessInvalidationChanges.Event.Changed(THREAD));
              assertEquals(1, tasks.size(), "the source can request a snapshot during subscribe");
              return subscribed(0L, () -> {});
            });
    ApplicationEventHub snapshotHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> BUFFER_CAPACITY,
            publisher);
    List<Signal> signals = new ArrayList<>();

    Subscription subscription = snapshotHub.subscribe(THREAD_TREE_KEY, signals::add);
    subscription.activate();
    assertEquals(1, tasks.size(), "synchronous invalidation coalesces with the initial snapshot");
    tasks.remove().run();

    assertEquals(List.of(new Signal.ThreadTreeSnapshot(List.of(node))), signals);
    subscription.close();
    snapshotHub.close();
  }

  @Test
  void interactionsAndEnvironmentsFanOutAsGlobalHintResources() {
    // 测试意图：交互与 Environment 是全局资源，单个上游事件向全部本地订阅者投递一次最小失效信号。
    AtomicReference<Consumer<HarnessInvalidationChanges.Event>> interactionsConsumer =
        new AtomicReference<>();
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> environmentsConsumer =
        new AtomicReference<>();
    when(interactionChangeSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              interactionsConsumer.set(inv.getArgument(1));
              return subscribed(0L, () -> {});
            });
    when(environmentChangeSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              environmentsConsumer.set(inv.getArgument(1));
              return (Runnable) () -> {};
            });

    List<Signal> interactionSignals = new ArrayList<>();
    List<Signal> environmentSignals = new ArrayList<>();
    Subscription interactionsSub =
        hub.subscribe(new ResourceKey(ResourceKind.INTERACTIONS, null), interactionSignals::add);
    Subscription environmentsSub =
        hub.subscribe(new ResourceKey(ResourceKind.ENVIRONMENTS, null), environmentSignals::add);
    interactionsSub.activate();
    environmentsSub.activate();

    UUID rootThreadId = UUID.randomUUID();
    interactionsConsumer.get().accept(new HarnessInvalidationChanges.Event.Changed(rootThreadId));
    environmentsConsumer
        .get()
        .accept(new NotificationInvalidationSource.Event.Changed(UUID.randomUUID()));
    environmentsConsumer.get().accept(new NotificationInvalidationSource.Event.Resync());

    assertEquals(List.of(new Signal.InteractionsChanged(rootThreadId)), interactionSignals);
    assertEquals(List.of(new Signal.EnvironmentChanged(), new Signal.Resync()), environmentSignals);
  }

  @Test
  void workspaceRemovalIsDeliveredSynchronouslyBeforeListInvalidation() {
    UUID userId = UUID.randomUUID();
    UUID workspaceId = UUID.randomUUID();
    WorkspaceNotifications notifications = new WorkspaceNotifications();
    ApplicationEventHub workspaceHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> BUFFER_CAPACITY,
            treePublisher(),
            null,
            null,
            null,
            notifications);
    List<String> order = new ArrayList<>();
    Runnable removal =
        workspaceHub.subscribeWorkspaceRemovals(
            userId, removedWorkspace -> order.add("remove:" + removedWorkspace));
    Subscription lists =
        workspaceHub.subscribe(
            new ResourceKey(ResourceKind.WORKSPACES, userId),
            signal -> {
              if (signal instanceof Signal.WorkspacesChanged) {
                order.add("list");
              } else if (signal instanceof Signal.Resync) {
                order.add("resync");
              }
            });
    lists.activate();

    notifications.onWorkspacesNotification(userId + ":" + workspaceId + ":removed");
    assertEquals(List.of("remove:" + workspaceId, "list"), order);

    order.clear();
    notifications.onWorkspacesNotification(userId + ":" + workspaceId + ":added");
    assertEquals(List.of("list"), order);
    order.clear();
    notifications.onWorkspacesNotification(userId.toString());
    assertEquals(List.of("list"), order);
    order.clear();
    notifications.onWorkspacesNotification(userId + ":not-a-uuid:removed");
    assertEquals(List.of("resync"), order);

    removal.run();
    lists.close();
    workspaceHub.close();
  }

  @Test
  void chatSpaceNotificationsInvalidateSpaceAndListsWithoutExposingListIds() {
    UUID spaceId = UUID.randomUUID();
    ChatSpaceNotifications notifications = new ChatSpaceNotifications();
    ApplicationEventHub chatSpaceHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            canvasVersionSource,
            environmentChangeSource,
            () -> BUFFER_CAPACITY,
            treePublisher(),
            null,
            null,
            null,
            new WorkspaceNotifications(),
            notifications);
    List<Signal> spaceSignals = new ArrayList<>();
    List<Signal> listSignals = new ArrayList<>();
    Subscription space =
        chatSpaceHub.subscribe(
            new ResourceKey(ResourceKind.CHAT_SPACE, spaceId), spaceSignals::add);
    Subscription list =
        chatSpaceHub.subscribe(
            new ResourceKey(ResourceKind.CHAT_SPACES, UUID.randomUUID()), listSignals::add);
    space.activate();
    list.activate();

    notifications.onNotification(spaceId.toString());
    assertEquals(List.of(new Signal.ChatSpaceChanged()), spaceSignals);
    assertEquals(List.of(new Signal.ChatSpacesChanged()), listSignals);
    notifications.onResync();
    assertEquals(List.of(new Signal.ChatSpaceChanged(), new Signal.Resync()), spaceSignals);
    assertEquals(List.of(new Signal.ChatSpacesChanged(), new Signal.Resync()), listSignals);

    space.close();
    list.close();
    chatSpaceHub.close();
  }

  @Test
  void hintResourcesReleaseUpstreamsWhenLastSubscriberCloses() throws Exception {
    AutoCloseable handle = mock(AutoCloseable.class);
    when(interactionChangeSource.subscribe(any(), any())).thenReturn(subscribed(0L, handle));

    ResourceKey key = new ResourceKey(ResourceKind.INTERACTIONS, null);
    Subscription first = hub.subscribe(key, sink());
    Subscription second = hub.subscribe(key, sink());
    verify(interactionChangeSource, times(1)).subscribe(any(), any());

    first.close();
    verify(handle, never()).close();
    second.close();
    verify(handle).close();
  }

  @Test
  void unknownResourceFailsWithoutLeakingState() {
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenThrow(new IllegalArgumentException("unknown thread: " + THREAD));
    assertThrows(IllegalArgumentException.class, () -> hub.subscribe(THREAD_KEY, sink()));

    // 失败后状态干净：修复 source 后同资源可正常订阅。
    doReturn(subscribed(0L, () -> {})).when(threadSnapshotSource).subscribe(any(), any());
    Subscription subscription = hub.subscribe(THREAD_KEY, sink());
    assertEquals(0L, subscription.cursor());
    subscription.close();
  }

  @Test
  void hubCloseReleasesEveryResourceUpstream() {
    Subscription first = hub.subscribe(THREAD_KEY, sink());
    hub.subscribe(CANVAS_KEY, sink());
    hub.close();
    first.close(); // 关闭后释放是幂等的
  }

  @Test
  void realtimeSignalsArrivingDuringEstablishAreBufferedUntilActivation() {
    // establish 期间首个订阅者尚未加入时的 realtime 与 resync 都应进入 early buffer。
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Consumer<RealtimeEvent> consumer = invocation.getArgument(1);
              consumer.accept(modelDelta("early"));
              Runnable resync = invocation.getArgument(2);
              resync.run();
              return (AutoCloseable) () -> {};
            });

    List<Signal> received = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add);
    assertEquals(0L, subscription.cursor());
    assertTrue(received.isEmpty());
    subscription.activate();

    assertEquals(List.of(new Signal.Realtime(modelDelta("early")), new Signal.Resync()), received);
    subscription.close();
  }

  @Test
  void concurrentSubscribeReleaseAndFanoutNeverLoseSignalsForLiveSubscribers() throws Exception {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });

    List<Signal> live = Collections.synchronizedList(new ArrayList<>());
    Subscription keep = hub.subscribe(THREAD_KEY, live::add);
    keep.activate();

    int fanouts = 500;
    int churners = 4;
    ExecutorService executor = Executors.newFixedThreadPool(churners);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(churners);
    try {
      for (int t = 0; t < churners; t++) {
        executor.submit(
            () -> {
              try {
                start.await();
                for (int i = 0; i < 250; i++) {
                  Subscription subscription = hub.subscribe(THREAD_KEY, sink());
                  subscription.close();
                }
              } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
              } finally {
                done.countDown();
              }
            });
      }
      start.countDown();
      for (int i = 1; i <= fanouts; i++) {
        realtimeConsumer.get().accept(modelDelta(Integer.toString(i)));
      }
      done.await(10, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    // fanout 与 release 都在资源锁内互斥：存活的订阅者在每次 fanout 时必然在集合中，一个信号都不丢。
    assertEquals(fanouts, live.size(), "live subscriber must receive every fanout signal");
    for (int i = 0; i < fanouts; i++) {
      assertTrue(
          live.get(i) instanceof Signal.Realtime,
          "signals must arrive in fanout order, got: " + live.get(i));
    }
    keep.close();
  }

  @Test
  void subscribeConcurrentWithLastReleaseNeverRebuildsUpstreamOnDetachedState() throws Exception {
    // 最后一个 release 在状态锁内先 retire 并按 identity 移除 map entry，再关闭上游。
    // 并发 subscribe 只能取得全新 state，不能在 detached state 上重建无法回收的上游。
    CountDownLatch releaseClosingStarted = new CountDownLatch(1);
    CountDownLatch releaseClosingDone = new CountDownLatch(1);
    CountDownLatch subscribeTaskStarted = new CountDownLatch(1);
    AtomicReference<AutoCloseable> firstVersionHandle = new AtomicReference<>();
    AtomicReference<AutoCloseable> secondVersionHandle = new AtomicReference<>();
    doAnswer(
            inv -> {
              AutoCloseable handle = mock(AutoCloseable.class);
              if (firstVersionHandle.compareAndSet(null, handle)) {
                doAnswer(
                        blocked -> {
                          releaseClosingStarted.countDown();
                          releaseClosingDone.await();
                          return null;
                        })
                    .when(handle)
                    .close();
                return subscribed(0L, handle);
              }
              secondVersionHandle.set(handle);
              return subscribed(0L, handle);
            })
        .when(threadSnapshotSource)
        .subscribe(any(), any());

    Subscription first = hub.subscribe(THREAD_KEY, sink());
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> release =
          executor.submit(
              () -> {
                first.close(); // 最后释放：retire + 移除 map entry，随后卡在关闭旧上游句柄
                return null;
              });
      assertTrue(
          releaseClosingStarted.await(5, TimeUnit.SECONDS), "release must reach handle close");

      Future<Subscription> subscribe =
          executor.submit(
              () -> {
                subscribeTaskStarted.countDown();
                return hub.subscribe(THREAD_KEY, sink());
              });
      // 等 subscribe 任务已开始执行（其状态查找必然先于 release 放行后的 map 删除）。
      assertTrue(subscribeTaskStarted.await(5, TimeUnit.SECONDS), "subscribe task must start");
      releaseClosingDone.countDown(); // 放行旧上游关闭
      release.get(5, TimeUnit.SECONDS);
      Subscription second = subscribe.get(5, TimeUnit.SECONDS);

      verify(threadSnapshotSource, times(2)).subscribe(any(), any()); // 同一资源只建立两组上游
      verify(firstVersionHandle.get()).close(); // 最后释放关闭了第一组上游
      second.close();
      verify(secondVersionHandle.get()).close(); // 第二组上游随其订阅关闭。
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void lateRealtimeCallbackAfterLastReleaseIsDropped() {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    List<Signal> received = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add);
    subscription.activate();
    subscription.close(); // 最后释放：上游关闭、state 淘汰并移出 map

    realtimeConsumer.get().accept(modelDelta("late"));
    assertTrue(received.isEmpty(), "late callback after last release must be dropped");
  }

  @Test
  void failedEstablishRetiresStateAndDropsLateCallbacks() {
    AtomicReference<Consumer<RealtimeEvent>> staleConsumer = new AtomicReference<>();
    AtomicReference<Consumer<RealtimeEvent>> liveConsumer = new AtomicReference<>();
    doAnswer(
            invocation -> {
              staleConsumer.set(invocation.getArgument(1));
              throw new IllegalArgumentException("realtime unavailable");
            })
        .doAnswer(
            invocation -> {
              liveConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            })
        .when(realtimeSource)
        .subscribe(any(), any(), any());

    assertThrows(
        IllegalArgumentException.class,
        () -> hub.subscribe(THREAD_KEY, sink()),
        "establish failure must fail the subscribe");

    // 建立失败后旧 consumer 的迟到回调必须被丢弃（state 已 retired），不得泄漏到后续订阅。
    List<Signal> received = new ArrayList<>();
    staleConsumer.get().accept(modelDelta("stale"));
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add);
    subscription.activate();
    assertTrue(
        received.isEmpty(),
        "late callback from failed establish must not leak into the new subscription");

    liveConsumer.get().accept(modelDelta("live"));
    assertEquals(List.of(new Signal.Realtime(modelDelta("live"))), received);
    subscription.close();
  }

  @Test
  void concurrentSubscribeAndCloseLeavesNoLiveSubscriptionOrUpstream() throws Exception {
    // 复现 close 与 publish 竞态：closed 检查若只在 compute 内、close 只观察 isEmpty，subscribe 可在
    // close 排空后插入存活状态并建立上游。围栏把「设立 closed」与「发布状态」串在同一把锁上后，
    // 并发 subscribe 要么在 close 前完成（随后被 close 淘汰），要么看到 closed 被拒绝。
    AtomicInteger established = new AtomicInteger();
    AtomicInteger closedUpstreams = new AtomicInteger();
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              established.incrementAndGet();
              return subscribed(0L, closedUpstreams::incrementAndGet);
            });
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            inv -> {
              established.incrementAndGet();
              return (AutoCloseable) closedUpstreams::incrementAndGet;
            });

    int workers = 8;
    ExecutorService executor = Executors.newFixedThreadPool(workers + 1);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> tasks = new ArrayList<>();
    List<Subscription> accepted = Collections.synchronizedList(new ArrayList<>());
    try {
      for (int i = 0; i < workers; i++) {
        ResourceKey key = new ResourceKey(ResourceKind.THREAD, new UUID(0L, 100L + i));
        tasks.add(
            executor.submit(
                () -> {
                  start.await();
                  try {
                    accepted.add(hub.subscribe(key, sink()));
                  } catch (IllegalStateException ignored) {
                    // close 已设立边界：拒绝是正确结果。
                  }
                  return null;
                }));
      }
      tasks.add(
          executor.submit(
              () -> {
                start.await();
                hub.close();
                return null;
              }));
      start.countDown();
      for (Future<?> task : tasks) {
        task.get(10, TimeUnit.SECONDS);
      }

      // close() 返回后上游必须已经全部释放：若再先 close 本地订阅，会把泄漏的存活上游误清掉。
      assertEquals(
          established.get(),
          closedUpstreams.get(),
          "every established upstream must be closed; none may survive hub close");
      assertThrows(IllegalStateException.class, () -> hub.subscribe(THREAD_KEY, sink()));
      assertEquals(
          established.get(),
          closedUpstreams.get(),
          "post-close subscribe must not establish another upstream");
      for (Subscription subscription : accepted) {
        subscription.activate();
        subscription.close();
      }
      assertEquals(
          established.get(),
          closedUpstreams.get(),
          "accepted subscriptions must already be retired; release is a no-op");
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void closeDoesNotHoldLifecycleFenceWhileClosingUpstreams() throws Exception {
    // 围栏只设立 closed：排空时外部 close 若回等待，不得再持有围栏，否则并发 subscribe 会死锁。
    CountDownLatch handleCloseStarted = new CountDownLatch(1);
    CountDownLatch allowHandleClose = new CountDownLatch(1);
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenReturn(
            subscribed(
                0L,
                () -> {
                  handleCloseStarted.countDown();
                  try {
                    allowHandleClose.await();
                  } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                  }
                }));

    hub.subscribe(THREAD_KEY, sink());
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> closing = executor.submit(hub::close);
      assertTrue(handleCloseStarted.await(5, TimeUnit.SECONDS), "close must reach upstream close");

      Future<?> subscribe =
          executor.submit(
              () -> {
                hub.subscribe(CANVAS_KEY, sink());
                return null;
              });
      ExecutionException error =
          assertThrows(
              ExecutionException.class,
              () -> subscribe.get(5, TimeUnit.SECONDS),
              "subscribe during drain must not wait on the lifecycle fence");
      assertTrue(
          error.getCause() instanceof IllegalStateException,
          "post-boundary subscribe must be rejected while drain is still in external close");

      allowHandleClose.countDown();
      closing.get(5, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void hubCloseMarksSubscriptionsClosedAndRejectsFurtherSubscribe() {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    List<Signal> received = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add);

    realtimeConsumer.get().accept(modelDelta("before close")); // 激活前缓冲
    hub.close();

    // 关闭后：本地订阅被标记关闭，旧回调与迟到 activate 都不能再向 sink 投递。
    realtimeConsumer.get().accept(modelDelta("after close"));
    subscription.activate();
    assertTrue(received.isEmpty(), "no delivery after hub close");
    subscription.close(); // 幂等
    hub.close(); // 幂等

    assertThrows(IllegalStateException.class, () -> hub.subscribe(THREAD_KEY, sink()));
  }

  @Test
  void pendingOverflowCollapsesToSingleResyncAndStopsAccumulating() {
    // 激活前缓冲超过容量上限：清空并折叠为单个 Resync，后续信号不再累积（内存有界）；激活后恢复直接投递。
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    List<Signal> received = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add);

    for (int i = 1; i <= BUFFER_CAPACITY + 2; i++) {
      realtimeConsumer.get().accept(modelDelta(Integer.toString(i)));
    }

    subscription.activate();
    assertEquals(List.of(new Signal.Resync()), received, "overflow must collapse to one resync");

    // 激活后直接投递，不再折叠。
    RealtimeEvent next = modelDelta("after activation");
    realtimeConsumer.get().accept(next);
    assertEquals(List.of(new Signal.Resync(), new Signal.Realtime(next)), received);
    subscription.close();
  }

  @Test
  void earlyOverflowCollapsesToSingleResyncBeforeFirstSubscriber() {
    // establish 期间（首个订阅者加入前）信号超过容量上限：early 折叠为单个 Resync 且不再累积。
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Consumer<RealtimeEvent> consumer = invocation.getArgument(1);
              for (int i = 1; i <= BUFFER_CAPACITY + 2; i++) {
                consumer.accept(modelDelta(Integer.toString(i)));
              }
              return (AutoCloseable) () -> {};
            });

    List<Signal> received = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add);
    subscription.activate();

    assertEquals(List.of(new Signal.Resync()), received, "early overflow must fold to one resync");
    subscription.close();
  }

  private static RealtimeEvent modelDelta(String text) {
    return new RealtimeEvent.ModelDelta(
        THREAD,
        new UUID(0L, 9L),
        1,
        1L,
        new ProviderStreamEvent.TextDelta(text),
        Instant.parse("2026-08-05T00:00:00Z"));
  }

  private static ThreadTreeSnapshotPublisher treePublisher() {
    return new ThreadTreeSnapshotPublisher(Runnable::run, ignored -> List.of());
  }

  private static Sink sink() {
    return signal -> {};
  }
}
