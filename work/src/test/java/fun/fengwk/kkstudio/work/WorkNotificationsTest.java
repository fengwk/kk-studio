package fun.fengwk.kkstudio.work;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

class WorkNotificationsTest {

  /** Only registered target types wake the dispatcher; resync produces one authoritative reread. */
  @Test
  void filtersMessagesAndWakesOnceOnResync() {
    AtomicReference<Consumer<String>> message = new AtomicReference<>();
    AtomicReference<Runnable> resync = new AtomicReference<>();
    AtomicReference<String> topic = new AtomicReference<>();
    NotificationBus bus =
        new NotificationBus() {
          @Override
          public void publish(String target, String payload) {}

          @Override
          public void publishAll(String target, List<String> payloads) {}

          @Override
          public void subscribe(String target, Consumer<String> onMessage, Runnable onResync) {
            topic.set(target);
            message.set(onMessage);
            resync.set(onResync);
          }
        };
    Set<String> types = new HashSet<>(Set.of("SCHEDULE"));
    int[] wakeCount = {0};

    WorkNotifications.subscribe(bus, types, () -> wakeCount[0]++);
    types.add("CANVAS_RUN");

    assertEquals(DurableWorkStore.CHANNEL, topic.get());
    assertNotNull(message.get());
    assertNotNull(resync.get());
    message.get().accept("UNKNOWN");
    message.get().accept("CANVAS_RUN");
    assertEquals(0, wakeCount[0]);
    message.get().accept("SCHEDULE");
    assertEquals(1, wakeCount[0]);
    resync.get().run();
    assertEquals(2, wakeCount[0]);
  }
}
