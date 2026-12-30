package fun.fengwk.kkstudio.web.events;

import static fun.fengwk.kkstudio.web.events.EventTestIds.nextId;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource.Event;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

class ThreadEnvironmentIndexTest {

  private static HarnessThreadSnapshotDTO snapshot(Long env, Long session) {
    HarnessThreadDTO thread = new HarnessThreadDTO();
    thread.setSessionId(session.toString());
    ToolInvocationDTO tool = new ToolInvocationDTO();
    tool.setRequiredEnvironmentId(env == null ? null : env.toString());
    HarnessThreadSnapshotDTO dto = new HarnessThreadSnapshotDTO();
    dto.setThread(thread);
    dto.setToolInvocations(env == null ? List.of() : List.of(tool));
    return dto;
  }

  @Test
  void tracksPlacementSessionAndToolDependenciesAndReleasesUpstreamOnLastClose() {
    NotificationInvalidationHub source = new NotificationInvalidationHub();
    Long old = nextId(), session = nextId(), env = nextId();
    AtomicReference<Set<Long>> placement = new AtomicReference<>(Set.of(old));
    var index = new ThreadEnvironmentIndex(source, (id, s) -> placement.get());
    List<Integer> fired = new ArrayList<>();
    var w1 = index.watch(() -> fired.add(1));
    w1.begin();
    w1.update(nextId(), List.of(snapshot(env, session)));
    placement.set(Set.of());
    w1.begin();
    w1.update(nextId(), List.of(snapshot(env, session)));
    Long shared = nextId();
    var w2 = index.watch(() -> fired.add(2));
    w2.begin();
    w2.update(nextId(), List.of(snapshot(shared, session)));

    source.onNotification(old.toString()); // removed after switch; unknown id does not fire
    assertTrue(fired.isEmpty());
    source.onNotification(env.toString()); // tool / session dependency
    assertEquals(List.of(1), fired);
    fired.clear();

    w1.close();
    w1.close();
    source.onNotification(env.toString());
    assertTrue(fired.isEmpty());
    source.broadcastResync();
    assertEquals(List.of(2), fired);
    w2.close();
  }

  @Test
  void failedProjectionKeepsEnvironmentRecoveryUntilNextSuccessfulIndex() {
    NotificationInvalidationHub source = new NotificationInvalidationHub();
    Long first = nextId(), missed = nextId(), next = nextId();
    var index = new ThreadEnvironmentIndex(source, (id, s) -> Set.of());
    List<Long> requests = new ArrayList<>();
    var watch = index.watch(() -> requests.add(nextId()));

    // No successful index exists yet: an environment hint must still reach the failed watch.
    watch.begin();
    watch.abort();
    source.onNotification(first.toString());
    assertEquals(1, requests.size());

    // Once indexed to first, a hint for an unindexed environment during a failed read must retry.
    watch.begin();
    watch.update(nextId(), List.of(snapshot(first, nextId())));
    source.onNotification(next.toString());
    assertEquals(1, requests.size());
    watch.begin();
    source.onNotification(missed.toString());
    assertEquals(1, requests.size(), "old dependency does not own missed yet");
    watch.abort();
    assertEquals(2, requests.size(), "hint collected by the failed read triggers reconciliation");
    // Replaying that abort a second time without new hints must not create a failure loop.
    watch.begin();
    watch.abort();
    assertEquals(2, requests.size());

    // Recovery still fails without any hint, so unrelated environment noise after an abort
    // can retrigger only while dependencies are unknown; a successful update removes that wildcard.
    source.onNotification(missed.toString());
    assertEquals(3, requests.size());
    watch.begin();
    watch.update(nextId(), List.of(snapshot(next, nextId())));
    source.onNotification(first.toString());
    assertEquals(3, requests.size());
    source.onNotification(next.toString());
    assertEquals(4, requests.size());
    watch.close();
  }

  @Test
  void lastCloseAndImmediateResubscribeOwnExactlyOneUpstream() {
    NotificationInvalidationHub delegate = new NotificationInvalidationHub();
    AtomicInteger subscribed = new AtomicInteger(), released = new AtomicInteger();
    NotificationInvalidationSource source =
        new NotificationInvalidationSource() {
          @Override
          public Runnable subscribe(Long key, Consumer<Event> consumer) {
            subscribed.incrementAndGet();
            Runnable upstream = delegate.subscribe(key, consumer);
            return () -> {
              released.incrementAndGet();
              upstream.run();
            };
          }
        };
    var index = new ThreadEnvironmentIndex(source, (id, s) -> Set.of());
    List<Integer> fired = new ArrayList<>();
    var first = index.watch(() -> fired.add(1));
    first.close();
    assertEquals(1, released.get());

    var second = index.watch(() -> fired.add(2));
    second.begin();
    second.update(nextId(), List.of(snapshot(null, nextId())));
    assertEquals(2, subscribed.get());
    assertEquals(1, released.get(), "resubscribing must not release the new upstream");
    delegate.broadcastResync();
    assertEquals(List.of(2), fired);
    second.close();
    assertEquals(2, released.get());
  }

  @Test
  void concurrentCloseDuringHintFanoutDoesNotInvokeClosedWatch() throws Exception {
    NotificationInvalidationHub source = new NotificationInvalidationHub();
    Long env = nextId();
    var index = new ThreadEnvironmentIndex(source, (id, s) -> Set.of(env));
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var calls = new AtomicInteger();
    List<ThreadEnvironmentIndex.Watch> watches = new ArrayList<>();
    for (int i = 0; i < 32; i++) {
      watches.add(
          index.watch(
              () -> {
                calls.incrementAndGet();
                entered.countDown();
                try {
                  assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(interrupted);
                }
              }));
    }
    for (var w : watches) {
      w.begin();
      w.update(nextId(), List.of(snapshot(env, nextId())));
    }
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var fanout = executor.submit(() -> source.onNotification(env.toString()));
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var closing = watches.stream().map(w -> executor.submit(w::close)).toList();
        for (var task : closing) {
          task.get(5, TimeUnit.SECONDS);
        }
      } finally {
        release.countDown();
      }
      fanout.get(5, TimeUnit.SECONDS);
      assertEquals(1, calls.get());
    }

    AtomicReference<ThreadEnvironmentIndex.Watch> self = new AtomicReference<>();
    self.set(
        index.watch(
            () -> {
              calls.incrementAndGet();
              self.get().close();
            }));
    self.get().begin();
    self.get().update(nextId(), List.of(snapshot(env, nextId())));
    source.onNotification(env.toString());
    source.onNotification(env.toString());
    assertEquals(2, calls.get());
  }

  @Test
  void reconcileRunsOutsideMonitorSoSlowProjectionCannotBlockSourcePublish() throws Exception {
    var executor = Executors.newSingleThreadExecutor();
    try {
      NotificationInvalidationHub source = new NotificationInvalidationHub();
      Long env = nextId();
      CountDownLatch inPlacement = new CountDownLatch(1);
      CountDownLatch unblock = new CountDownLatch(1);
      var index =
          new ThreadEnvironmentIndex(
              source,
              (id, s) -> {
                inPlacement.countDown();
                try {
                  unblock.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                return Set.of(env);
              });
      var w = index.watch(() -> {});
      var future =
          executor.submit(
              () -> {
                w.begin();
                w.update(nextId(), List.of(snapshot(env, nextId())));
              });
      assertTrue(inPlacement.await(1, TimeUnit.SECONDS));
      // Computing placement outside monitor keeps index responsive to publish/close.
      source.onNotification(nextId().toString());
      unblock.countDown();
      future.get(2, TimeUnit.SECONDS);
      w.close();
    } finally {
      executor.shutdownNow();
    }
  }
}
