package fun.fengwk.kkstudio.platform.environment.registry;

import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;

import java.util.UUID;

/** Fences a disabled owner's existing daemon routes in an independent short transaction. */
@Component
public class EnvironmentOwnerRevocation {
  public static final String OWNER_DISABLED_TOPIC = "environment_owner_disabled";

  private final JdbcClient jdbc;
  private final NotificationBus notifications;

  public EnvironmentOwnerRevocation(JdbcClient jdbc, NotificationBus notifications) {
    this.jdbc = jdbc;
    this.notifications = notifications;
  }

  @Order(10)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void onUserDisabled(PlatformAccessRevokedEvent.UserDisabled event) {
    disable(event.userId());
  }

  /** Fences all active daemon routes owned by a disabled account inside an active transaction. */
  public void disable(UUID ownerId) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Environment owner revocation requires an active transaction");
    }
    jdbc.sql(
            """
            with locked_connections as materialized (
                select connection.environment_id
                from environment_connection connection
                join environment environment on environment.id = connection.environment_id
                where environment.owner_user_id = :ownerId
                order by connection.environment_id
                for update of connection
            )
            update environment_connection connection
            set status = 'CONNECTING',
                enabled_capabilities = null,
                capability_configuration_problems = '[]'::jsonb,
                lease_token = gen_random_uuid(),
                last_seen_at = date_trunc('milliseconds', statement_timestamp()) - interval '2 milliseconds',
                lease_until = date_trunc('milliseconds', statement_timestamp()) - interval '1 millisecond'
            from locked_connections locked
            where locked.environment_id = connection.environment_id
            """)
        .param("ownerId", ownerId)
        .update();
    notifications.publish(OWNER_DISABLED_TOPIC, ownerId.toString());
  }
}
