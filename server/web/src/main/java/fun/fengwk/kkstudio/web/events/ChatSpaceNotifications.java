package fun.fengwk.kkstudio.web.events;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.studio.workbench.WorkbenchTabs;

import java.util.function.Consumer;

/** Routes committed ChatSpace ID hints to space subscribers and ID-free list subscribers. */
@Component
final class ChatSpaceNotifications implements SmartInitializingSingleton {
  static final String CHANNEL = "space_changed";

  private final NotificationInvalidationHub spaces = new NotificationInvalidationHub();
  private final NotificationInvalidationHub lists = new NotificationInvalidationHub();
  private final NotificationInvalidationHub assets = new NotificationInvalidationHub();
  private final NotificationInvalidationHub schedules = new NotificationInvalidationHub();
  private final NotificationInvalidationHub tabs = new NotificationInvalidationHub();
  private NotificationBus notificationBus;

  @Autowired
  void setNotificationBus(NotificationBus notificationBus) {
    this.notificationBus = notificationBus;
  }

  @Override
  public void afterSingletonsInstantiated() {
    notificationBus.subscribe("assets", assets::onNotification, assets::broadcastResync);
    notificationBus.subscribe("schedules", schedules::onNotification, schedules::broadcastResync);
    notificationBus.subscribe(WorkbenchTabs.CHANNEL, tabs::onNotification, tabs::broadcastResync);
    notificationBus.subscribe(CHANNEL, this::onNotification, this::onResync);
  }

  NotificationInvalidationHub personal(ApplicationEventHub.ResourceKind kind) {
    return switch (kind) {
      case WORKBENCH_TABS -> tabs;
      case ASSETS -> assets;
      case SCHEDULES -> schedules;
      default -> throw new IllegalArgumentException("Not a personal hint: " + kind);
    };
  }

  Runnable subscribeSpace(Long spaceId, Consumer<NotificationInvalidationSource.Event> consumer) {
    return spaces.subscribe(spaceId, consumer);
  }

  Runnable subscribeLists(Consumer<NotificationInvalidationSource.Event> consumer) {
    return lists.subscribe(null, consumer);
  }

  void onNotification(String payload) {
    spaces.onNotification(payload);
    lists.onNotification(payload);
  }

  void onResync() {
    spaces.broadcastResync();
    lists.broadcastResync();
  }
}
