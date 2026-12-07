package fun.fengwk.kkstudio.ide.view;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.NotificationIdeConnectionEndedPublisher;

import java.util.concurrent.Executor;

/** Routes observed browser connection ends to the owner of the affected environment. */
@Slf4j
@Component
final class IdeConnectionEndedSubscriber {

  IdeConnectionEndedSubscriber(
      NotificationBus bus, IdeViewService views, @Qualifier("ideLeaseExecutor") Executor executor) {
    // A LISTEN gap is not evidence that any specific connection ended. Leases handle gaps.
    bus.subscribe(
        NotificationIdeConnectionEndedPublisher.TOPIC,
        payload -> {
          try {
            String[] fields = payload.split(":", -1);
            if (fields.length != 3) {
              throw new IllegalArgumentException(
                  "Expected environment, event node and connection IDs");
            }
            EnvironmentId environment =
                EnvironmentId.of(Uuids.parseCanonical(fields[0], "environmentId"));
            ConnectionIdentity identity =
                new ConnectionIdentity(
                    Uuids.parseCanonical(fields[1], "eventNodeId"),
                    Uuids.parseCanonical(fields[2], "connectionId"));
            executor.execute(() -> release(views, environment, identity));
          } catch (RuntimeException error) {
            log.warn("Could not dispatch IDE connection end", error);
          }
        },
        () -> {});
  }

  private void release(
      IdeViewService views, EnvironmentId environment, ConnectionIdentity identity) {
    try {
      views.releaseConnection(environment, identity);
    } catch (RuntimeException error) {
      log.warn(
          "Could not release IDE connection {} for environment {}",
          identity.connectionId(),
          environment,
          error);
    }
  }
}
