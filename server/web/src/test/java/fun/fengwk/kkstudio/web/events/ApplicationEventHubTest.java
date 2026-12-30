package fun.fengwk.kkstudio.web.events;

import static fun.fengwk.kkstudio.web.events.EventTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_MOCKS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Sink;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** ApplicationEventHub：资源上游 refcount 生命周期、激活前缓冲与 fan-out 过滤。 */
class ApplicationEventHubTest {

  private static final Long THREAD = 1L;
  private static final Long CHAT_SPACE = 2L;
  private static final ResourceKey THREAD_KEY = new ResourceKey(ResourceKind.THREAD, THREAD);
  private static final ResourceKey CHAT_SPACE_KEY =
      new ResourceKey(ResourceKind.CHAT_SPACE, CHAT_SPACE);
  private static final ResourceKey THREAD_TREE_KEY =
      new ResourceKey(ResourceKind.THREAD_TREE, THREAD);

  /** Hub 构造注入的缓冲上限：足够小以便测试溢出折叠路径，同时 > 1 覆盖多信号缓冲。 */
  private static final int BUFFER_CAPACITY = 8;

  private NotificationInvalidationSource threadSnapshotSource;
  private RealtimeEventSource realtimeSource;
  private RealtimeSubscriptionService realtimeSubscriptions;
  private final ChatSpaceNotifications spaces = new ChatSpaceNotifications();
  private NotificationInvalidationSource executionTreeChangeSource;
  private NotificationInvalidationSource interactionChangeSource;
  private NotificationInvalidationSource environmentChangeSource;
  private HarnessChangeNotifications harnessChanges;
  private ApplicationEventHub hub;

  @BeforeEach
  void setUp() {
    threadSnapshotSource = mock(NotificationInvalidationSource.class);
    realtimeSource = mock(RealtimeEventSource.class);
    realtimeSubscriptions = mock(RealtimeSubscriptionService.class);
    executionTreeChangeSource = mock(NotificationInvalidationSource.class);
    interactionChangeSource = mock(NotificationInvalidationSource.class);
    environmentChangeSource = mock(NotificationInvalidationSource.class);
    harnessChanges = mock(HarnessChangeNotifications.class);
    when(harnessChanges.threadSnapshots()).thenReturn(threadSnapshotSource);
    when(harnessChanges.executionTree()).thenReturn(executionTreeChangeSource);
    when(harnessChanges.interactions()).thenReturn(interactionChangeSource);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(() -> {});
    when(executionTreeChangeSource.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    when(interactionChangeSource.subscribe(any(), any())).thenReturn(subscribed(() -> {}));
    when(environmentChangeSource.subscribe(any(), any())).thenReturn(() -> {});
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            spaces,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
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

  @Test
  void threadTreeHubRelaysChangedAndResyncHintsWithoutProjectingSnapshots() {
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> consumer =
        new AtomicReference<>();
    when(executionTreeChangeSource.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              consumer.set(invocation.getArgument(1));
              return subscribed(() -> {});
            });
    List<Signal> received = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_TREE_KEY, received::add, null);
    subscription.activate();

    consumer.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    consumer.get().accept(new NotificationInvalidationSource.Event.Resync());
    List<Signal> otherPane = new ArrayList<>();
    Subscription other = hub.subscribe(THREAD_TREE_KEY, otherPane::add, null);
    other.activate();
    assertTrue(hub.requestThreadTreeSnapshot(subscription));
    assertTrue(otherPane.isEmpty());
    other.close();

    assertEquals(
        List.of(
            new Signal.ThreadTreeChanged(),
            new Signal.Resync(),
            new Signal.ThreadTreeRefreshRequested()),
        received);
    subscription.close();
  }

  @Test
  void firstThreadSubscribeEstablishesSnapshotAndRealtimeUpstreams() {
    Subscription subscription = hub.subscribe(THREAD_KEY, sink(), null);

    assertEquals(THREAD_KEY, subscription.resource());
    verify(threadSnapshotSource).subscribe(any(Long.class), any());
    verify(realtimeSource).subscribe(any(Long.class), any(), any());
  }

  @Test
  void threadSnapshotAndRealtimeUpstreamsAreReleasedWhenLastSubscriberCloses() throws Exception {
    AutoCloseable snapshotHandle = mock(AutoCloseable.class);
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(threadSnapshotSource.subscribe(any(), any())).thenReturn(subscribed(snapshotHandle));
    when(realtimeSource.subscribe(any(), any(), any())).thenReturn(realtimeHandle);

    Subscription first = hub.subscribe(THREAD_KEY, sink(), null);
    Subscription second = hub.subscribe(THREAD_KEY, sink(), null);
    verify(threadSnapshotSource, times(1)).subscribe(any(), any());
    verify(realtimeSource, times(1)).subscribe(any(), any(), any());
    verify(realtimeSubscriptions, times(1)).register(any(), any());

    first.close();
    verify(snapshotHandle, never()).close();
    verify(realtimeHandle, never()).close();
    verify(realtimeSubscriptions, never()).unregister(any(), any());

    second.close();
    verify(snapshotHandle).close();
    verify(realtimeHandle).close();
    verify(realtimeSubscriptions).unregister(eq(THREAD), any());
  }

  /** Hub close 必须释放所有仍存活的 Thread 订阅登记，而不只是关闭本地上游。 */
  @Test
  void closingHubUnregistersEveryLiveThreadSubscription() {
    Long otherThread = 9L;
    hub.subscribe(THREAD_KEY, sink(), null);
    hub.subscribe(new ResourceKey(ResourceKind.THREAD, otherThread), sink(), null);

    hub.close();

    verify(realtimeSubscriptions).unregister(eq(THREAD), any());
    verify(realtimeSubscriptions).unregister(eq(otherThread), any());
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

    Subscription subscription =
        assertDoesNotThrow(() -> hub.subscribe(THREAD_KEY, signals::add, null));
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
    Subscription subscription = hub.subscribe(THREAD_KEY, signals::add, null);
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
        .unregister(any(), any());
    Subscription subscription = hub.subscribe(THREAD_KEY, sink(), null);

    assertDoesNotThrow(subscription::close);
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
    Subscription subscription = hub.subscribe(THREAD_KEY, signals::add, null);

    RealtimeEvent event = modelDelta("before activate");
    realtimeConsumer.get().accept(event);
    assertTrue(signals.isEmpty(), "events must be buffered before activate");

    subscription.activate();
    assertEquals(List.of(new Signal.Realtime(event)), signals);
  }

  @Test
  void threadSubscribePreservesRealtimeWithoutVersionFrames() {
    AtomicReference<Consumer<RealtimeEvent>> realtimeConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              realtimeConsumer.set(invocation.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    List<Signal> signals = new ArrayList<>();
    Subscription subscription = hub.subscribe(THREAD_KEY, signals::add, null);
    subscription.activate();

    assertEquals(THREAD_KEY, subscription.resource());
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
    Subscription firstSub = hub.subscribe(THREAD_KEY, first::add, null);
    Subscription secondSub = hub.subscribe(THREAD_KEY, second::add, null);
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
  void multiplexesThreadAndChatSpaceSubscriptionsIndependently() {
    AtomicReference<Consumer<RealtimeEvent>> threadConsumer = new AtomicReference<>();
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenAnswer(
            inv -> {
              threadConsumer.set(inv.getArgument(1));
              return (AutoCloseable) () -> {};
            });
    List<Signal> threadSignals = new ArrayList<>();
    List<Signal> spaceSignals = new ArrayList<>();
    Subscription threadSub = hub.subscribe(THREAD_KEY, threadSignals::add, null);
    Subscription spaceSub = hub.subscribe(CHAT_SPACE_KEY, spaceSignals::add, null);
    threadSub.activate();
    spaceSub.activate();

    RealtimeEvent event = modelDelta("thread event");
    threadConsumer.get().accept(event);
    spaces.onNotification(CHAT_SPACE.toString());
    assertEquals(List.of(new Signal.Realtime(event)), threadSignals);
    assertEquals(List.of(new Signal.ChatSpaceChanged()), spaceSignals);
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
            },
            null);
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
        IllegalArgumentException.class, () -> new ResourceKey(ResourceKind.ENVIRONMENTS, nextId()));
    assertThrows(
        IllegalArgumentException.class, () -> new ResourceKey(ResourceKind.INTERACTIONS, nextId()));
  }

  @Test
  void threadTreeChangesAreRootScopedAndSynchronousHintsWaitForActivation() {
    AtomicReference<Long> subscribedKey = new AtomicReference<>();
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> consumer =
        new AtomicReference<>();
    when(executionTreeChangeSource.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              subscribedKey.set(invocation.getArgument(0));
              consumer.set(invocation.getArgument(1));
              consumer.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
              return subscribed(() -> {});
            });
    ApplicationEventHub treeHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            new ChatSpaceNotifications(),
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    List<Signal> signals = new ArrayList<>();

    Subscription subscription = treeHub.subscribe(THREAD_TREE_KEY, signals::add, null);
    assertEquals(THREAD, subscribedKey.get());
    assertTrue(signals.isEmpty(), "the hint must wait until the subscription ACK is activated");
    subscription.activate();
    assertEquals(List.of(new Signal.ThreadTreeChanged()), signals);

    consumer.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    consumer.get().accept(new NotificationInvalidationSource.Event.Resync());
    assertEquals(
        List.of(
            new Signal.ThreadTreeChanged(), new Signal.ThreadTreeChanged(), new Signal.Resync()),
        signals);
    subscription.close();
    treeHub.close();
  }

  @Test
  void interactionsAndEnvironmentsFanOutAsGlobalHintResources() {
    List<Signal> interactionSignals = new ArrayList<>();
    List<Signal> environmentSignals = new ArrayList<>();
    Long related = nextId();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, id -> List.of(related)),
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            spaces,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> interactionsConsumer =
        new AtomicReference<>();
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> environmentsConsumer =
        new AtomicReference<>();
    when(interactionChangeSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              interactionsConsumer.set(inv.getArgument(1));
              return (Runnable) () -> {};
            });
    when(environmentChangeSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              environmentsConsumer.set(inv.getArgument(1));
              return (Runnable) () -> {};
            });
    NotificationInvalidationHub realInteractions = new NotificationInvalidationHub();
    NotificationInvalidationHub realEnvironments = new NotificationInvalidationHub();
    when(harnessChanges.interactions()).thenReturn(realInteractions);
    hub.close();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            realEnvironments,
            new EnvironmentInteractionResolver(Runnable::run, id -> List.of(related)),
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            spaces,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    Subscription interactionsSub =
        hub.subscribe(
            new ResourceKey(ResourceKind.INTERACTIONS, null), interactionSignals::add, null);
    Subscription environmentsSub =
        hub.subscribe(
            new ResourceKey(ResourceKind.ENVIRONMENTS, null), environmentSignals::add, null);
    interactionsSub.activate();
    environmentsSub.activate();

    Long rootThreadId = nextId();
    Long env = nextId();
    realInteractions.onNotification(rootThreadId.toString());
    realEnvironments.onNotification(env.toString());
    realEnvironments.broadcastResync();

    assertEquals(
        List.of(
            new Signal.InteractionsChanged(rootThreadId),
            new Signal.InteractionsChanged(related),
            new Signal.Resync()),
        interactionSignals);
    assertEquals(List.of(new Signal.EnvironmentChanged(), new Signal.Resync()), environmentSignals);
  }

  @Test
  void environmentRootBurstCollapsesToOneInteractionResync() {
    List<Long> roots = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      roots.add(nextId());
    }
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> environmentConsumer =
        new AtomicReference<>();
    when(environmentChangeSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              environmentConsumer.set(inv.getArgument(1));
              return (Runnable) () -> {};
            });
    hub.close();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, id -> roots),
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            spaces,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    List<Signal> signals = new ArrayList<>();
    Subscription subscription =
        hub.subscribe(new ResourceKey(ResourceKind.INTERACTIONS, null), signals::add, null);
    subscription.activate();

    environmentConsumer.get().accept(new NotificationInvalidationSource.Event.Changed(nextId()));

    assertEquals(List.of(new Signal.Resync()), signals);
    subscription.close();
  }

  @Test
  void environmentRootLookupRejectionEmitsResyncAndLateTaskAfterCloseIsDropped() {
    List<Runnable> tasks = new ArrayList<>();
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> environmentConsumer =
        new AtomicReference<>();
    when(environmentChangeSource.subscribe(any(), any()))
        .thenAnswer(
            inv -> {
              environmentConsumer.set(inv.getArgument(1));
              return (Runnable) () -> {};
            });
    Long root = nextId();
    var delayedResolver = new EnvironmentInteractionResolver(tasks::add, id -> List.of(root));
    var rejectingResolver =
        new EnvironmentInteractionResolver(
            command -> {
              throw new RejectedExecutionException("full");
            },
            id -> List.of(root));

    List<Signal> signals = new ArrayList<>();
    hub.close();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            delayedResolver,
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            spaces,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    Subscription delayed =
        hub.subscribe(new ResourceKey(ResourceKind.INTERACTIONS, null), signals::add, null);
    delayed.activate();
    environmentConsumer.get().accept(new NotificationInvalidationSource.Event.Changed(root));
    assertEquals(1, tasks.size());
    delayed.close();
    tasks.removeFirst().run();
    assertTrue(signals.isEmpty(), "queued lookup after subscription close must not fan out");

    // Rejection is synchronous and produces one recoverable Resync on the active subscription.
    hub.close();
    var environment = new NotificationInvalidationHub();
    hub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environment,
            rejectingResolver,
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            spaces,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    Subscription rejected =
        hub.subscribe(new ResourceKey(ResourceKind.INTERACTIONS, null), signals::add, null);
    rejected.activate();
    environment.onNotification(root.toString());
    assertEquals(List.of(new Signal.Resync()), signals);
    rejected.close();
  }

  @Test
  void personalHintsAreUserScopedAndInvalidateAgainAfterResubscribe() {
    for (var kind :
        List.of(ResourceKind.WORKBENCH_TABS, ResourceKind.ASSETS, ResourceKind.SCHEDULES)) {
      var key = new ResourceKey(kind, nextId());
      var source = spaces.personal(kind);
      List<Signal> signals = new ArrayList<>();
      var first = hub.subscribe(key, signals::add, null);
      first.activate();
      source.onNotification(nextId().toString());
      source.onNotification(key.id().toString());
      first.close();
      source.onNotification(key.id().toString());
      var second = hub.subscribe(key, signals::add, null);
      source.broadcastResync();
      second.activate();
      source.onNotification(key.id().toString());
      second.close();
      var changed = new Signal.PersonalChanged(kind);
      assertEquals(List.of(changed, changed, changed), signals);
    }
  }

  @Test
  void chatSpaceNotificationsInvalidateSpaceAndListsWithoutExposingListIds() {
    Long spaceId = nextId();
    ChatSpaceNotifications notifications = new ChatSpaceNotifications();
    ApplicationEventHub chatSpaceHub =
        new ApplicationEventHub(
            harnessChanges,
            realtimeSource,
            realtimeSubscriptions,
            environmentChangeSource,
            new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
            () -> BUFFER_CAPACITY,
            mock(ThreadSnapshotPublisher.class, RETURNS_MOCKS),
            ignored -> {},
            notifications,
            threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
    List<Signal> spaceSignals = new ArrayList<>();
    List<Signal> listSignals = new ArrayList<>();
    List<Signal> treeSignals = new ArrayList<>();
    Subscription space =
        chatSpaceHub.subscribe(
            new ResourceKey(ResourceKind.CHAT_SPACE, spaceId), spaceSignals::add, null);
    Subscription list =
        chatSpaceHub.subscribe(
            new ResourceKey(ResourceKind.CHAT_SPACES, nextId()), listSignals::add, null);
    Subscription tree =
        chatSpaceHub.subscribe(
            new ResourceKey(ResourceKind.CHAT_SPACE_TREE, spaceId), treeSignals::add, null);
    space.activate();
    list.activate();
    tree.activate();

    notifications.onNotification(spaceId.toString());
    assertEquals(List.of(new Signal.ChatSpaceChanged()), spaceSignals);
    assertEquals(List.of(new Signal.ChatSpacesChanged()), listSignals);
    assertEquals(List.of(new Signal.ChatSpaceTreeChanged()), treeSignals);
    notifications.onResync();
    assertEquals(List.of(new Signal.ChatSpaceChanged(), new Signal.Resync()), spaceSignals);
    assertEquals(List.of(new Signal.ChatSpacesChanged(), new Signal.Resync()), listSignals);
    assertEquals(List.of(new Signal.ChatSpaceTreeChanged(), new Signal.Resync()), treeSignals);

    tree.close();
    space.close();
    list.close();
    chatSpaceHub.close();
  }

  @Test
  void hintResourcesReleaseUpstreamsWhenLastSubscriberCloses() throws Exception {
    AutoCloseable handle = mock(AutoCloseable.class);
    when(interactionChangeSource.subscribe(any(), any())).thenReturn(subscribed(handle));

    ResourceKey key = new ResourceKey(ResourceKind.INTERACTIONS, null);
    Subscription first = hub.subscribe(key, sink(), null);
    Subscription second = hub.subscribe(key, sink(), null);
    verify(interactionChangeSource, times(1)).subscribe(any(), any());

    first.close();
    verify(handle, never()).close();
    second.close();
    verify(handle).close();
  }

  @Test
  void upstreamCloseFailuresLogWarningsWithoutDetailAndReleaseOthers() {
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenReturn(
            () -> {
              throw new IllegalArgumentException("sensitive-runnable-detail");
            });
    when(realtimeSource.subscribe(any(), any(), any()))
        .thenReturn(
            (AutoCloseable)
                () -> {
                  throw new IllegalStateException("sensitive-close-detail");
                });
    AtomicInteger environmentRelease = new AtomicInteger();
    when(environmentChangeSource.subscribe(any(), any()))
        .thenReturn(environmentRelease::incrementAndGet);
    hub.subscribe(THREAD_KEY, sink(), null);
    hub.subscribe(new ResourceKey(ResourceKind.ENVIRONMENTS, null), sink(), null);

    Logger logger = (Logger) LoggerFactory.getLogger(ApplicationEventHub.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try {
      assertDoesNotThrow(hub::close);
    } finally {
      logger.detachAppender(logs);
    }

    assertEquals(1, environmentRelease.get());
    List<ILoggingEvent> warnings =
        logs.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
    assertEquals(2, warnings.size());
    String allMessages =
        logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList().toString();
    assertTrue(allMessages.contains(THREAD.toString()), allMessages);
    assertTrue(allMessages.contains("IllegalArgumentException"), allMessages);
    assertTrue(allMessages.contains("IllegalStateException"), allMessages);
    assertTrue(!allMessages.contains("sensitive"), allMessages);
  }

  @Test
  void unknownResourceFailsWithoutLeakingState() {
    when(threadSnapshotSource.subscribe(any(), any()))
        .thenThrow(new IllegalArgumentException("unknown thread: " + THREAD));
    assertThrows(IllegalArgumentException.class, () -> hub.subscribe(THREAD_KEY, sink(), null));

    // 失败后状态干净：修复 source 后同资源可正常订阅。
    doReturn(subscribed(() -> {})).when(threadSnapshotSource).subscribe(any(), any());
    Subscription subscription = hub.subscribe(THREAD_KEY, sink(), null);
    assertEquals(THREAD_KEY, subscription.resource());
    subscription.close();
  }

  @Test
  void hubCloseReleasesEveryResourceUpstream() {
    Subscription first = hub.subscribe(THREAD_KEY, sink(), null);
    hub.subscribe(CHAT_SPACE_KEY, sink(), null);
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
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, null);
    assertEquals(THREAD_KEY, subscription.resource());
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
    Subscription keep = hub.subscribe(THREAD_KEY, live::add, null);
    keep.activate();

    int fanouts = 500;
    int churners = 4;
    ExecutorService executor = Executors.newFixedThreadPool(churners);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Void>> tasks = new ArrayList<>();
    try (keep) {
      for (int t = 0; t < churners; t++) {
        tasks.add(
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < 250; i++) {
                    hub.subscribe(THREAD_KEY, sink(), null).close();
                  }
                  return null;
                }));
      }
      start.countDown();
      for (int i = 1; i <= fanouts; i++) {
        realtimeConsumer.get().accept(modelDelta(Integer.toString(i)));
      }
      for (var task : tasks) {
        task.get(10, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
    }

    // fanout 与 release 都在资源锁内互斥：存活的订阅者在每次 fanout 时必然在集合中，一个信号都不丢。
    assertEquals(fanouts, live.size(), "live subscriber must receive every fanout signal");
    for (int i = 0; i < fanouts; i++) {
      assertEquals(new Signal.Realtime(modelDelta(Integer.toString(i + 1))), live.get(i));
    }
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
                return subscribed(handle);
              }
              secondVersionHandle.set(handle);
              return subscribed(handle);
            })
        .when(threadSnapshotSource)
        .subscribe(any(), any());

    Subscription first = hub.subscribe(THREAD_KEY, sink(), null);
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
                return hub.subscribe(THREAD_KEY, sink(), null);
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
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, null);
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
        () -> hub.subscribe(THREAD_KEY, sink(), null),
        "establish failure must fail the subscribe");

    // 建立失败后旧 consumer 的迟到回调必须被丢弃（state 已 retired），不得泄漏到后续订阅。
    List<Signal> received = new ArrayList<>();
    staleConsumer.get().accept(modelDelta("stale"));
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, null);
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
              return subscribed(closedUpstreams::incrementAndGet);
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
        ResourceKey key = new ResourceKey(ResourceKind.THREAD, 100L + i);
        tasks.add(
            executor.submit(
                () -> {
                  start.await();
                  try {
                    accepted.add(hub.subscribe(key, sink(), null));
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
      assertThrows(IllegalStateException.class, () -> hub.subscribe(THREAD_KEY, sink(), null));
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
                () -> {
                  handleCloseStarted.countDown();
                  try {
                    allowHandleClose.await();
                  } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                  }
                }));

    hub.subscribe(THREAD_KEY, sink(), null);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> closing = executor.submit(hub::close);
      assertTrue(handleCloseStarted.await(5, TimeUnit.SECONDS), "close must reach upstream close");

      Future<?> subscribe =
          executor.submit(
              () -> {
                hub.subscribe(CHAT_SPACE_KEY, sink(), null);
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
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, null);

    realtimeConsumer.get().accept(modelDelta("before close")); // 激活前缓冲
    hub.close();

    // 关闭后：本地订阅被标记关闭，旧回调与迟到 activate 都不能再向 sink 投递。
    realtimeConsumer.get().accept(modelDelta("after close"));
    subscription.activate();
    assertTrue(received.isEmpty(), "no delivery after hub close");
    subscription.close(); // 幂等
    hub.close(); // 幂等

    assertThrows(IllegalStateException.class, () -> hub.subscribe(THREAD_KEY, sink(), null));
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
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, null);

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
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, null);
    subscription.activate();

    assertEquals(List.of(new Signal.Resync()), received, "early overflow must fold to one resync");
    subscription.close();
  }

  private static RealtimeEvent modelDelta(String text) {
    return new RealtimeEvent.ModelDelta(
        THREAD,
        9L,
        1,
        1L,
        new ProviderStreamEvent.TextDelta(text),
        Instant.parse("2026-08-05T00:00:00Z"));
  }

  private static Sink sink() {
    return signal -> {};
  }
}
