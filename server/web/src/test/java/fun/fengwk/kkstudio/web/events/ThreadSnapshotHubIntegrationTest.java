package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.harness.dto.HarnessJobDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

class ThreadSnapshotHubIntegrationTest {

  private static final UUID THREAD = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID BASE = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID HEAD = UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final ResourceKey THREAD_KEY = new ResourceKey(ResourceKind.THREAD, THREAD);

  private HarnessChangeNotifications changes;
  private NotificationInvalidationSource threadSnapshots;
  private RealtimeEventSource realtimeSource;
  private RealtimeSubscriptionService realtimeSubscriptions;
  private NotificationInvalidationSource environments;
  private ScheduledExecutorService scheduler;
  private AtomicReference<Consumer<NotificationInvalidationSource.Event>> threadInvalidation;
  private AtomicReference<Consumer<NotificationInvalidationSource.Event>> environmentInvalidation;
  private final AtomicReference<AtomicReference<Consumer<NotificationInvalidationSource.Event>>>
      environmentsPublisherRef = new AtomicReference<>(new AtomicReference<>());
  private ApplicationEventHub hub;

  @BeforeEach
  void setUp() {
    changes = mock(HarnessChangeNotifications.class);
    threadSnapshots = mock(NotificationInvalidationSource.class);
    realtimeSource = mock(RealtimeEventSource.class);
    realtimeSubscriptions = mock(RealtimeSubscriptionService.class);
    environments = mock(NotificationInvalidationSource.class);
    scheduler = Executors.newSingleThreadScheduledExecutor();
    threadInvalidation = new AtomicReference<>();
    environmentInvalidation = new AtomicReference<>();
    when(changes.threadSnapshots()).thenReturn(threadSnapshots);
    when(threadSnapshots.subscribe(eq(THREAD), any()))
        .thenAnswer(
            invocation -> {
              threadInvalidation.set(invocation.getArgument(1));
              return subscribed(() -> {});
            });
    when(realtimeSource.subscribe(eq(THREAD), any(), any())).thenReturn(() -> {});
    AtomicReference<Consumer<NotificationInvalidationSource.Event>> publisherEnv =
        new AtomicReference<>();

    when(environments.subscribe(any(), any()))
        .thenAnswer(
            invocation -> {
              if (invocation.getArgument(0) != null) {
                environmentInvalidation.set(invocation.getArgument(1));
              } else {
                environmentsPublisherRef.get().set(invocation.getArgument(1));
              }
              return (Runnable) () -> {};
            });
  }

  @AfterEach
  void tearDown() {
    if (hub != null) {
      hub.close();
    }
    scheduler.shutdownNow();
  }

  @Test
  void sameThreadAndCursorBatchReadsOnceAndNotificationDuringReadGetsTrailingSnapshot() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    List<List<UUID>> reads = new ArrayList<>();
    List<Signal> firstSignals = new ArrayList<>();
    List<Signal> secondSignals = new ArrayList<>();
    AtomicBoolean notifyDuringRead = new AtomicBoolean(true);
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            tasks::add,
            (threadId, cursors) -> {
              reads.add(cursors);
              if (notifyDuringRead.getAndSet(false)) {
                threadInvalidation
                    .get()
                    .accept(new NotificationInvalidationSource.Event.Changed(THREAD));
              }
              return cursors.stream().map(ignored -> snapshot(HEAD)).toList();
            },
            scheduler);
    hub = createHub(publisher, () -> 16);

    Subscription first = hub.subscribe(THREAD_KEY, firstSignals::add, BASE);
    Subscription second = hub.subscribe(THREAD_KEY, secondSignals::add, BASE);
    first.activate();
    first.requestInitialSnapshot();
    second.activate();
    second.requestInitialSnapshot();
    assertEquals(1, tasks.size(), "the pending catch-up batch shares the per-thread worker");
    tasks.remove().run();

    assertEquals(List.of(List.of(BASE), List.of(HEAD)), reads);
    assertEquals(2, firstSignals.size());
    assertEquals(2, secondSignals.size());
    assertTrue(firstSignals.stream().allMatch(Signal.ThreadSnapshot.class::isInstance));
    assertTrue(secondSignals.stream().allMatch(Signal.ThreadSnapshot.class::isInstance));
    first.close();
    second.close();
  }

  @Test
  void closingLastSubscriberReleasesSnapshotAndRealtimeUpstreams() throws Exception {
    AutoCloseable realtimeHandle = mock(AutoCloseable.class);
    when(realtimeSource.subscribe(eq(THREAD), any(), any())).thenReturn(realtimeHandle);
    AtomicReference<AutoCloseable> snapshotHandle = new AtomicReference<>();
    when(threadSnapshots.subscribe(eq(THREAD), any()))
        .thenAnswer(
            invocation -> {
              threadInvalidation.set(invocation.getArgument(1));
              AutoCloseable handle = mock(AutoCloseable.class);
              snapshotHandle.set(handle);
              return subscribed(handle);
            });
    hub =
        createHub(
            new ThreadSnapshotPublisher(
                index(), Runnable::run, (id, cursors) -> List.of(), scheduler),
            () -> 8);

    Subscription subscription = hub.subscribe(THREAD_KEY, ignored -> {}, null);
    subscription.close();

    verify(snapshotHandle.get()).close();
    verify(realtimeHandle).close();
    verify(realtimeSubscriptions).unregister(eq(THREAD), any());
  }

  @Test
  void threadSnapshotsPreserveDtoHeadRatherThanDerivingItFromVisibleEntries() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    List<UUID> requested = new ArrayList<>();
    List<Signal> received = new ArrayList<>();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            tasks::add,
            (threadId, cursors) -> {
              requested.addAll(cursors);
              HarnessThreadSnapshotDTO snapshot = snapshot(HEAD);
              snapshot.setEntries(List.of());
              return cursors.stream().map(ignored -> snapshot).toList();
            },
            scheduler);
    hub = createHub(publisher, () -> 8);

    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, BASE);
    Subscription sibling = hub.subscribe(THREAD_KEY, ignored -> {}, BASE);
    subscription.activate();
    subscription.requestInitialSnapshot();
    sibling.activate();
    sibling.requestInitialSnapshot();
    tasks.remove().run();
    assertTrue(hub.requestThreadSnapshot(subscription));
    tasks.remove().run();

    assertEquals(Arrays.asList(BASE, null, HEAD), requested);
    assertEquals(2, received.size());
    subscription.close();
    sibling.close();
  }

  @Test
  void childActionHintPushesJobsAgainAtTheSameParentVersionAndHead() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    AtomicInteger projection = new AtomicInteger();
    List<Signal> received = new ArrayList<>();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            tasks::add,
            (id, cursors) -> {
              var snapshot = snapshot(HEAD);
              var job = new HarnessJobDTO();
              job.setJobId("child-job");
              job.setActivity("read: file-" + projection.incrementAndGet());
              snapshot.setJobs(List.of(job));
              return cursors.stream().map(ignored -> snapshot).toList();
            },
            scheduler);
    hub = createHub(publisher, () -> 8);
    Subscription subscription = hub.subscribe(THREAD_KEY, received::add, BASE);
    subscription.activate();
    subscription.requestInitialSnapshot();
    tasks.remove().run();
    threadInvalidation.get().accept(new NotificationInvalidationSource.Event.Changed(THREAD));
    tasks.remove().run();
    assertEquals(2, received.size());
    assertEquals(2, projection.get());
    subscription.close();
  }

  @Test
  void environmentChangeRefreshesOnlyDependentThreads() {
    UUID envA = UUID.fromString("00000000-0000-0000-0000-000000000020");
    UUID envB = UUID.fromString("00000000-0000-0000-0000-000000000021");
    UUID otherThread = UUID.fromString("00000000-0000-0000-0000-000000000010");
    NotificationInvalidationHub realEnvSource = new NotificationInvalidationHub();
    Map<UUID, Integer> counts = new HashMap<>();
    Queue<Runnable> tasks = new ArrayDeque<>();
    List<Signal> receivedA = new ArrayList<>();
    List<Signal> receivedB = new ArrayList<>();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            new ThreadEnvironmentIndex(
                realEnvSource, (id, s) -> id.equals(THREAD) ? Set.of(envA) : Set.of(envB)),
            tasks::add,
            (threadId, cursors) -> {
              counts.merge(threadId, 1, Integer::sum);
              return cursors.stream().map(ignored -> snapshot(HEAD)).toList();
            },
            scheduler);
    when(realtimeSource.subscribe(eq(otherThread), any(), any())).thenReturn(() -> {});
    when(threadSnapshots.subscribe(eq(otherThread), any())).thenReturn(() -> {});
    hub = createHub(publisher, () -> 8);
    // publisher index subscribes directly to realEnvSource (not hub.environments mock)
    Subscription subA = hub.subscribe(THREAD_KEY, receivedA::add, BASE);
    Subscription subB =
        hub.subscribe(new ResourceKey(ResourceKind.THREAD, otherThread), receivedB::add, null);
    subA.activate();
    subA.requestInitialSnapshot();
    if (!tasks.isEmpty()) {
      tasks.remove().run();
    }
    while (!tasks.isEmpty()) {
      tasks.remove().run();
    }
    subB.activate();
    subB.requestInitialSnapshot();
    while (!tasks.isEmpty()) {
      tasks.remove().run();
    }
    int initialA = receivedA.size(), initialB = receivedB.size();
    assertEquals(1, initialA);
    assertEquals(1, initialB);

    realEnvSource.onNotification(envB.toString());
    while (!tasks.isEmpty()) {
      tasks.remove().run();
    }
    assertEquals(1, counts.get(THREAD), "unrelated environment must not re-project A");
    realEnvSource.onNotification(envA.toString());
    while (!tasks.isEmpty()) {
      tasks.remove().run();
    }
    assertEquals(2, counts.get(THREAD));
    assertEquals(2, counts.get(otherThread));

    realEnvSource.broadcastResync();
    while (!tasks.isEmpty()) {
      tasks.remove().run();
    }
    assertEquals(3, counts.get(THREAD));
    assertEquals(3, counts.get(otherThread));
    subA.close();
    subB.close();
  }

  @Test
  void invalidationBeforeActivationIsRecoveredByCatchupAfterAck() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    List<UUID> requested = new ArrayList<>();
    ThreadSnapshotPublisher publisher =
        new ThreadSnapshotPublisher(
            index(),
            tasks::add,
            (threadId, cursors) -> {
              requested.addAll(cursors);
              return cursors.stream().map(ignored -> snapshot(HEAD)).toList();
            },
            scheduler);
    hub = createHub(publisher, () -> 8);
    Subscription subscription = hub.subscribe(THREAD_KEY, ignored -> {}, BASE);

    threadInvalidation.get().accept(new NotificationInvalidationSource.Event.Resync());
    assertTrue(tasks.isEmpty(), "unactivated subscribers are attached only after ACK");
    subscription.activate();
    subscription.requestInitialSnapshot();
    tasks.remove().run();

    assertEquals(List.of(BASE), requested);
    subscription.close();
  }

  private ApplicationEventHub createHub(ThreadSnapshotPublisher publisher, IntSupplier capacity) {
    return new ApplicationEventHub(
        changes,
        realtimeSource,
        realtimeSubscriptions,
        environments,
        new EnvironmentInteractionResolver(Runnable::run, ignored -> List.of()),
        capacity,
        publisher,
        ignored -> {},
        new ChatSpaceNotifications(),
        threadId -> realtimeSubscriptions.unregister(threadId, Runnable::run));
  }

  private static Runnable subscribed(AutoCloseable closeable) {
    return () -> {
      try {
        closeable.close();
      } catch (Exception error) {
        throw new IllegalStateException(error);
      }
    };
  }

  private static HarnessThreadSnapshotDTO snapshot(UUID headEntryId) {
    HarnessThreadDTO thread = new HarnessThreadDTO();
    thread.setThreadId(THREAD.toString());
    thread.setHeadEntryId(headEntryId == null ? null : headEntryId.toString());
    HarnessThreadSnapshotDTO snapshot = new HarnessThreadSnapshotDTO();
    snapshot.setThread(thread);
    snapshot.setEntries(List.of());
    snapshot.setToolInvocations(List.of());
    return snapshot;
  }

  static ThreadEnvironmentIndex index() {
    return new ThreadEnvironmentIndex(new NotificationInvalidationHub(), (id, s) -> Set.of());
  }
}
