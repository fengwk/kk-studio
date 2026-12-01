package fun.fengwk.kkstudio.platform.harness.realtime;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;

import java.time.Duration;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Drive the real service's lease timer deterministically in cross-package integration tests. */
public final class RealtimeSubscriptionTestSupport {
  private RealtimeSubscriptionTestSupport() {}

  public static RealtimeSubscriptionService withClock(
      JdbcClient jdbc, UUID nodeId, ClusterProperties properties, LongSupplier nanoClock) {
    return new RealtimeSubscriptionService(
        jdbc, nodeId, properties, Duration.ofSeconds(1), nanoClock);
  }
}
