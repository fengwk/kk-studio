package fun.fengwk.kkstudio.platform.environment.registry;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.util.UUID;

/** Transactional invalidation hints; the NotificationBus delivers only after commit. */
@Component
public class EnvironmentChangeNotifier {
  public static final String DELETED_TOPIC = "environment_deleted";

  private final NotificationBus bus;

  public EnvironmentChangeNotifier(NotificationBus bus) {
    this.bus = bus;
  }

  public void environmentChanged(UUID environmentId) {
    requireTransaction();
    bus.publish(EnvironmentChangeNotifications.CHANNEL, environmentId.toString());
  }

  public void environmentDeleted(UUID environmentId) {
    environmentChanged(environmentId);
    bus.publish(DELETED_TOPIC, environmentId.toString());
  }

  public static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Environment changes require an active transaction");
    }
  }
}
