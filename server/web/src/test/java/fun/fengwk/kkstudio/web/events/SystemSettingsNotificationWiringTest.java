package fun.fengwk.kkstudio.web.events;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.junit.jupiter.MockitoExtension;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeHandler;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeNotifier;

import java.util.function.Consumer;

@ExtendWith(MockitoExtension.class)
class SystemSettingsNotificationWiringTest {

  @Captor private ArgumentCaptor<Consumer<String>> onMessage;
  @Captor private ArgumentCaptor<Runnable> onResync;

  @Test
  void notificationAndReconnectInvokeSystemSettingsHandler() {
    NotificationBus bus = mock(NotificationBus.class);
    SystemSettingsChangeHandler handler = mock(SystemSettingsChangeHandler.class);

    new ApplicationEventConfiguration()
        .systemSettingsNotificationSubscription(bus, handler)
        .afterSingletonsInstantiated();
    verify(bus)
        .subscribe(eq(SystemSettingsChangeNotifier.TOPIC), onMessage.capture(), onResync.capture());

    // Both notification and reconnect callbacks remain wired to the settings handler.
    onMessage.getValue().accept("42");
    verify(handler).onNotification("42");
    onResync.getValue().run();
    verify(handler).onResync();
  }
}
