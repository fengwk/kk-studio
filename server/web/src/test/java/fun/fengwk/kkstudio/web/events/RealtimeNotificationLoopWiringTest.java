package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeBus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Verifies Web registers realtime and stream catchup callbacks on the shared notification bus. */
class RealtimeNotificationLoopWiringTest {

  @Test
  void subscribesRealtimeAndCatchupIndependentlyOnNotificationBus() {
    RecordingNotificationBus notificationBus = new RecordingNotificationBus();
    RealtimeBus realtimeBus = mock(RealtimeBus.class);
    HarnessStreamCatchupService catchupService = mock(HarnessStreamCatchupService.class);

    ApplicationEventConfiguration.subscribeRealtime(notificationBus, realtimeBus, catchupService);

    assertEquals(
        Set.of(PostgresqlRealtimeEventSource.CHANNEL, HarnessStreamCatchupService.CHANNEL),
        notificationBus.registrations.keySet());
    notificationBus.listeners.get(PostgresqlRealtimeEventSource.CHANNEL).accept("realtime-payload");
    notificationBus.listeners.get(HarnessStreamCatchupService.CHANNEL).accept("catchup-payload");
    notificationBus.resyncs.get(PostgresqlRealtimeEventSource.CHANNEL).run();

    verify(realtimeBus).onNotification("realtime-payload");
    verify(realtimeBus).onResync();
    verify(catchupService).onNotification("catchup-payload");
  }

  private static final class RecordingNotificationBus implements NotificationBus {

    private final Map<String, Boolean> registrations = new HashMap<>();
    private final Map<String, Consumer<String>> listeners = new HashMap<>();
    private final Map<String, Runnable> resyncs = new HashMap<>();

    @Override
    public void publish(String topic, String payload) {}

    @Override
    public void publishAll(String topic, List<String> payloads) {}

    @Override
    public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {
      registrations.put(topic, true);
      listeners.put(topic, onMessage);
      resyncs.put(topic, onResync);
    }
  }
}
