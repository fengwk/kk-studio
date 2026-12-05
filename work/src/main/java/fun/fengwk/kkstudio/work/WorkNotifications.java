package fun.fengwk.kkstudio.work;

import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.util.Collection;
import java.util.Objects;
import java.util.Set;

/** Routes durable-work hints to the dispatcher for the registered target types. */
public final class WorkNotifications {

  private WorkNotifications() {}

  /** Subscribes once to the shared work topic and treats resync as a single wake for all types. */
  public static void subscribe(
      NotificationBus notificationBus, Collection<String> targetTypes, Runnable wake) {
    Set<String> knownTypes = Set.copyOf(targetTypes);
    Runnable wakeAction = Objects.requireNonNull(wake, "wake");
    Objects.requireNonNull(notificationBus, "notificationBus")
        .subscribe(
            DurableWorkStore.CHANNEL,
            type -> {
              if (knownTypes.contains(type)) {
                wakeAction.run();
              }
            },
            wakeAction);
  }
}
