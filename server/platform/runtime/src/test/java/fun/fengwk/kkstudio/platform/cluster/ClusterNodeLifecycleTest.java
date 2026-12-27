package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

class ClusterNodeLifecycleTest {

  private static final URI ORIGIN = URI.create("https://node-a.internal:8443");
  private static final Duration LEASE = Duration.ofSeconds(45);

  private final JdbcClusterNodeRegistry registry = mock(JdbcClusterNodeRegistry.class);
  private final ClusterSubscriptionLeaseCoordinator subscriptions =
      mock(ClusterSubscriptionLeaseCoordinator.class);
  private final AtomicLong clock = new AtomicLong();
  private ClusterNodeLifecycle lifecycle;

  @AfterEach
  void stopLifecycle() {
    if (lifecycle != null) {
      lifecycle.stop();
    }
  }

  @Test
  void blockedSubscriptionRenewalDoesNotQueueWorkOrDelayNode() throws Exception {
    start(properties());
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    when(registry.heartbeatLocalNode(LEASE)).thenReturn(true);
    when(subscriptions.renewLocalSubscriptions())
        .thenAnswer(
            call -> {
              entered.countDown();
              assertTrue(resume.await(5, TimeUnit.SECONDS));
              return true;
            });
    var first = lifecycle.heartbeat();
    try {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      assertSame(first, lifecycle.heartbeat());
      verify(registry, times(2)).heartbeatLocalNode(LEASE);
    } finally {
      resume.countDown();
    }
    first.get(5, TimeUnit.SECONDS);
    verify(subscriptions).renewLocalSubscriptions();
  }

  /** 先续租再按顺序回收，两次维护之间的心跳仍要续租。 */
  @Test
  void heartbeatRenewsThenReapsAtMostOncePerMinute() {
    start(properties());
    when(registry.heartbeatLocalNode(LEASE)).thenReturn(true);
    when(subscriptions.renewLocalSubscriptions()).thenReturn(true);

    lifecycle.heartbeat().join();
    clock.set(Duration.ofSeconds(59).toNanos());
    lifecycle.heartbeat().join();
    clock.set(Duration.ofSeconds(60).toNanos());
    lifecycle.heartbeat().join();

    InOrder order = inOrder(registry, subscriptions);
    order.verify(registry).heartbeatLocalNode(LEASE);
    order.verify(subscriptions).renewLocalSubscriptions();
    order.verify(registry).setReapStatementTimeout();
    order.verify(subscriptions).reapExpiredSubscriptions();
    order.verify(registry).reapExpiredNodes(LEASE);
    order.verify(registry).heartbeatLocalNode(LEASE);
    order.verify(subscriptions).renewLocalSubscriptions();
    order.verify(registry).heartbeatLocalNode(LEASE);
    order.verify(subscriptions).renewLocalSubscriptions();
    order.verify(registry).setReapStatementTimeout();
    order.verify(subscriptions).reapExpiredSubscriptions();
    order.verify(registry).reapExpiredNodes(LEASE);
    order.verifyNoMoreInteractions();
    verify(registry, never()).registerLocalNode(any(), any());
  }

  /** cluster_node 行缺失时，在同一心跳内补偿注册，再续租订阅。 */
  @Test
  void heartbeatReRegistersMissingNodeThenRenewsSubscriptions() {
    start(properties());
    when(registry.heartbeatLocalNode(LEASE)).thenReturn(false);

    lifecycle.heartbeat().join();

    InOrder order = inOrder(registry, subscriptions);
    order.verify(registry).registerLocalNode(ORIGIN, LEASE);
    order.verify(subscriptions).renewLocalSubscriptions();
  }

  @Test
  void failedNodeHeartbeatSkipsSubscriptionRenewalAndReap() {
    start(properties());
    when(registry.heartbeatLocalNode(LEASE))
        .thenThrow(new IllegalStateException("database unavailable"));

    lifecycle.heartbeat().join();

    verifyNoInteractions(subscriptions);
    verify(registry, never()).setReapStatementTimeout();
  }

  @Test
  void failedSubscriptionRenewalSkipsReap() {
    start(properties());
    when(registry.heartbeatLocalNode(LEASE)).thenReturn(true);
    when(subscriptions.renewLocalSubscriptions()).thenReturn(false);

    lifecycle.heartbeat().join();

    verify(registry, never()).setReapStatementTimeout();
  }

  /** 维护失败不在下一次心跳重试，且不打断续租。 */
  @Test
  void failedReapConsumesTheInterval() {
    start(properties());
    when(registry.heartbeatLocalNode(LEASE)).thenReturn(true);
    when(subscriptions.renewLocalSubscriptions()).thenReturn(true);
    when(subscriptions.reapExpiredSubscriptions()).thenThrow(new IllegalStateException());

    lifecycle.heartbeat().join();
    lifecycle.heartbeat().join();

    verify(subscriptions, times(2)).renewLocalSubscriptions();
    verify(subscriptions).reapExpiredSubscriptions();
    verify(registry, never()).reapExpiredNodes(LEASE);
  }

  @Test
  void stopReleasesSubscriptionsBeforeUnregisterAndFencesLateHeartbeat() {
    start(properties());

    lifecycle.stop();
    lifecycle.heartbeat().join();

    InOrder order = inOrder(subscriptions, registry);
    order.verify(subscriptions).releaseLocalSubscriptions();
    order.verify(registry).unregisterLocalNode();
    order.verifyNoMoreInteractions();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void disabledLifecycleDoesNotTouchClusterOrSubscriptions(boolean withOrigin) {
    ClusterProperties properties = new ClusterProperties();
    if (withOrigin) {
      properties.setInternalUrl(ORIGIN.toString());
    }
    start(properties);
    assertTrue(lifecycle.isRunning());
    lifecycle.heartbeat().join();
    lifecycle.stop();

    verifyNoInteractions(registry, subscriptions);
  }

  @Test
  void failedInitialRegistrationStillRenewsOnHeartbeat() {
    doThrow(new IllegalStateException("database unavailable"))
        .doNothing()
        .when(registry)
        .registerLocalNode(ORIGIN, LEASE);
    start(properties());
    assertTrue(lifecycle.isRunning());
    when(registry.heartbeatLocalNode(LEASE)).thenReturn(false);

    lifecycle.heartbeat().join();

    verify(registry).registerLocalNode(ORIGIN, LEASE);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 45_000, 46_000})
  void rejectsInvalidHeartbeatIntervalBeforeRegistration(long intervalMillis) {
    ClusterProperties properties = properties();
    properties.setHeartbeatInterval(Duration.ofMillis(intervalMillis));
    lifecycle = new ClusterNodeLifecycle(registry, properties, subscriptions, clock::get);

    assertThrows(IllegalStateException.class, lifecycle::start);

    assertFalse(lifecycle.isRunning());
    verifyNoInteractions(registry, subscriptions);
  }

  @Test
  void phasePrecedesHarnessRuntimePhase() {
    assertEquals(
        Integer.MAX_VALUE - 2,
        new ClusterNodeLifecycle(registry, properties(), subscriptions).getPhase());
  }

  private void start(ClusterProperties properties) {
    PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    lifecycle = new ClusterNodeLifecycle(registry, properties, subscriptions, clock::get);
    lifecycle.configureReapTransaction(manager);
    lifecycle.start();
    if (properties.remoteRoutingConfigured()) {
      verify(registry).registerLocalNode(ORIGIN, LEASE);
      clearInvocations(registry);
    }
  }

  private static ClusterProperties properties() {
    ClusterProperties properties = new ClusterProperties();
    properties.setInternalUrl(ORIGIN.toString());
    properties.setSecret("test-cluster-secret-0123456789abcdef");
    properties.setNodeLease(LEASE);
    properties.setHeartbeatInterval(LEASE.minusSeconds(1));
    return properties;
  }
}
