package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class ThreadEnvironmentIndexTest {

  private static HarnessThreadSnapshotDTO snapshot(UUID env, UUID session) {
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
    UUID old = UUID.randomUUID(), session = UUID.randomUUID(), env = UUID.randomUUID();
    AtomicReference<Set<UUID>> placement = new AtomicReference<>(Set.of(old));
    var index = new ThreadEnvironmentIndex(source, (id, s) -> placement.get());
    List<Integer> fired = new ArrayList<>();
    var w1 = index.watch(() -> fired.add(1));
    w1.begin();
    w1.update(UUID.randomUUID(), List.of(snapshot(env, session)));
    placement.set(Set.of());
    w1.begin();
    w1.update(UUID.randomUUID(), List.of(snapshot(env, session)));
    UUID shared = UUID.randomUUID();
    var w2 = index.watch(() -> fired.add(2));
    w2.begin();
    w2.update(UUID.randomUUID(), List.of(snapshot(shared, session)));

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
  void concurrentCloseDuringHintFanoutDoesNotInvokeClosedWatch() throws Exception {
    NotificationInvalidationHub source = new NotificationInvalidationHub();
    UUID env = UUID.randomUUID();
    var index = new ThreadEnvironmentIndex(source, (id, s) -> Set.of(env));
    List<Thread> threads = new ArrayList<>();
    List<ThreadEnvironmentIndex.Watch> watches = new ArrayList<>();
    for (int i = 0; i < 32; i++) {
      watches.add(index.watch(() -> {}));
    }
    for (var w : watches) {
      w.begin();
      w.update(UUID.randomUUID(), List.of(snapshot(env, UUID.randomUUID())));
    }
    CountDownLatch start = new CountDownLatch(1);
    for (var w : watches) {
      Thread t =
          new Thread(
              () -> {
                try {
                  start.await();
                } catch (Exception e) {
                }
                w.close();
              });
      t.start();
      threads.add(t);
    }
    start.countDown();
    source.onNotification(env.toString());
    for (Thread t : threads) {
      t.join(5000);
      assertFalse(t.isAlive());
    }

    AtomicReference<ThreadEnvironmentIndex.Watch> self = new AtomicReference<>();
    self.set(index.watch(() -> self.get().close()));
    self.get().begin();
    self.get().update(UUID.randomUUID(), List.of(snapshot(env, UUID.randomUUID())));
    source.onNotification(env.toString());
    assertTrue(true);
  }

  @Test
  void reconcileRunsOutsideMonitorSoSlowProjectionCannotBlockSourcePublish() throws Exception {
    var executor = Executors.newSingleThreadExecutor();
    try {
      NotificationInvalidationHub source = new NotificationInvalidationHub();
      UUID env = UUID.randomUUID();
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
                w.update(UUID.randomUUID(), List.of(snapshot(env, UUID.randomUUID())));
              });
      assertTrue(inPlacement.await(1, TimeUnit.SECONDS));
      // Computing placement outside monitor keeps index responsive to publish/close.
      source.onNotification(UUID.randomUUID().toString());
      unblock.countDown();
      future.get(2, TimeUnit.SECONDS);
      w.close();
    } finally {
      executor.shutdownNow();
    }
  }
}
