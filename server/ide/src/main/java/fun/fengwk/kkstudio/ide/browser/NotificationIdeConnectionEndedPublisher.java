package fun.fengwk.kkstudio.ide.browser;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Emits best-effort cross-node connection-ended hints for the IDE owner. */
@Slf4j
@Component
public final class NotificationIdeConnectionEndedPublisher implements IdeConnectionEndedPublisher {

  public static final String TOPIC = "ide_connection_ended";

  private final NotificationBus notifications;

  private final Executor executor;

  public NotificationIdeConnectionEndedPublisher(
      NotificationBus notifications, @Qualifier("ideLeaseExecutor") Executor executor) {
    this.notifications = Objects.requireNonNull(notifications, "notifications");
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  @Override
  public void publish(EnvironmentId environmentId, ConnectionIdentity identity) {
    String payload =
        environmentId.value() + ":" + identity.eventNodeId() + ":" + identity.connectionId();
    try {
      executor.execute(() -> publish(environmentId, payload));
    } catch (RejectedExecutionException error) {
      log.warn("Unable to schedule IDE connection-ended notification for {}", environmentId, error);
    }
  }

  private void publish(EnvironmentId environmentId, String payload) {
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
