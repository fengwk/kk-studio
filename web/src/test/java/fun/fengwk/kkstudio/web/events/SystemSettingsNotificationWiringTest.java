package fun.fengwk.kkstudio.web.events;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeHandler;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeNotifier;

import java.util.function.Consumer;

@ExtendWith(MockitoExtension.class)
class SystemSettingsNotificationWiringTest {

  @Captor private ArgumentCaptor<Consumer<String>> onMessage;
  @Captor private ArgumentCaptor<Runnable> onResync;

  @Test
  void notificationAndReconnectRefreshSnapshotBeforeDaemonSettings() {
    NotificationBus bus = mock(NotificationBus.class);
    SystemSettingsChangeHandler handler = mock(SystemSettingsChangeHandler.class);
    EnvironmentDaemonServer daemon = mock(EnvironmentDaemonServer.class);
    StaticListableBeanFactory beans = new StaticListableBeanFactory();
    beans.addBean("daemonServer", daemon);

    new ApplicationEventConfiguration()
        .systemSettingsNotificationSubscription(
            bus, handler, beans.getBeanProvider(EnvironmentDaemonServer.class))
        .afterSingletonsInstantiated();
    verify(bus)
        .subscribe(eq(SystemSettingsChangeNotifier.TOPIC), onMessage.capture(), onResync.capture());

    // The daemon must observe the refreshed authoritative snapshot on both paths.
    var callbacks = inOrder(handler, daemon);
    onMessage.getValue().accept("42");
    callbacks.verify(handler).onNotification("42");
    callbacks.verify(daemon).resyncSettings();
    onResync.getValue().run();
    callbacks.verify(handler).onResync();
    callbacks.verify(daemon).resyncSettings();
  }
}
