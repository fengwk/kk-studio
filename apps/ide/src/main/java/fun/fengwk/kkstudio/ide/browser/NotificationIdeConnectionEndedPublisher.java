package fun.fengwk.kkstudio.ide.browser;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.Objects;

/** Emits best-effort cross-node connection-ended hints for the IDE owner. */
@Slf4j
@Component
public final class NotificationIdeConnectionEndedPublisher implements IdeConnectionEndedPublisher {

  public static final String TOPIC = "ide_connection_ended";

  private final NotificationBus notifications;

  public NotificationIdeConnectionEndedPublisher(NotificationBus notifications) {
    this.notifications = Objects.requireNonNull(notifications, "notifications");
  }

  @Override
  public void publish(EnvironmentId environmentId, ConnectionIdentity identity) {
    String payload =
        environmentId.value() + ":" + identity.eventNodeId() + ":" + identity.connectionId();
    try {
      notifications.publish(TOPIC, payload);
    } catch (RuntimeException error) {
      log.warn(
          "Unable to publish IDE connection-ended notification for environment {}",
          environmentId,
          error);
    }
  }
}
