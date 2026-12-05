package fun.fengwk.kkstudio.platform.environment;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.util.UUID;

/** Transactional invalidation hints; the NotificationBus delivers only after commit. */
@Component
public class EnvironmentChangeNotifier {
  public static final String ARCHIVED_TOPIC = "environment_archived";

  private final NotificationBus bus;

  public EnvironmentChangeNotifier(NotificationBus bus) {
    this.bus = bus;
  }

  public void environmentChanged(UUID environmentId) {
    requireTransaction();
    bus.publish(EnvironmentChangeNotifications.CHANNEL, environmentId.toString());
  }

  public void environmentArchived(UUID environmentId) {
    environmentChanged(environmentId);
    bus.publish(ARCHIVED_TOPIC, environmentId.toString());
  }

  static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Environment changes require an active transaction");
    }
  }
}
