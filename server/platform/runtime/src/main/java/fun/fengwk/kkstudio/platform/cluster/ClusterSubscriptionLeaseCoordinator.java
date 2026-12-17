package fun.fengwk.kkstudio.platform.cluster;

/**
 * L1 cluster lease hook for node-local realtime subscriptions.
 *
 * <p>Higher layers implement this port so {@link ClusterNodeLifecycle} can renew, reap, and release
 * node-scoped subscription leases on the cluster heartbeat without depending upward on Harness.
 */
public interface ClusterSubscriptionLeaseCoordinator {

  /** Renews all active subscriptions owned by this node. Returns false if renewal degraded. */
  boolean renewLocalSubscriptions();

  /** Reaps expired subscription leases across the cluster inside the lifecycle reap transaction. */
  int reapExpiredSubscriptions();

  /** Releases all subscriptions owned by this node during graceful shutdown. */
  void releaseLocalSubscriptions();
}
