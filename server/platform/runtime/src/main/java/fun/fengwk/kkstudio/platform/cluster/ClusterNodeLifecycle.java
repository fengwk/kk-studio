package fun.fengwk.kkstudio.platform.cluster;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 本节点 {@code cluster_node} 注册行与 realtime 订阅租约的生命周期：启动时按配置注册内部 origin，之后按心跳间隔续约。
 *
 * <p>只有同时配置内部 origin 与共享秘密时才会注册并参与跨节点路由；任一缺失即明确不可用（记录一次警告并跳过注册），绝不从请求 Host 推断内部
 * 地址。续约发现注册行缺失时立即补偿注册。成功续约节点和本地订阅后，心跳限频回收过期控制记录。正常停止时封住续约入口，再释放本地订阅和注册行。
 */
@Slf4j
public final class ClusterNodeLifecycle implements SmartLifecycle {

  private static final long REAP_INTERVAL_NANOS = Duration.ofSeconds(60).toNanos();

  private final JdbcClusterNodeRegistry registry;
  private final ClusterProperties properties;
  private final ClusterSubscriptionLeaseCoordinator realtimeSubscriptions;
  private final LongSupplier nanoClock;
  private final ReentrantLock lock = new ReentrantLock();
  private TransactionTemplate reapTransaction;
  private volatile boolean running;
  private boolean stopped;
  private ScheduledExecutorService executor;
  private long lastReapNanos;

  public ClusterNodeLifecycle(
      JdbcClusterNodeRegistry registry,
      ClusterProperties properties,
      ClusterSubscriptionLeaseCoordinator realtimeSubscriptions) {
    this(registry, properties, realtimeSubscriptions, System::nanoTime);
  }

  ClusterNodeLifecycle(
      JdbcClusterNodeRegistry registry,
      ClusterProperties properties,
      ClusterSubscriptionLeaseCoordinator realtimeSubscriptions,
      LongSupplier nanoClock) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.realtimeSubscriptions =
        Objects.requireNonNull(realtimeSubscriptions, "realtimeSubscriptions");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
  }

  @Autowired
  void configureReapTransaction(PlatformTransactionManager transactionManager) {
    reapTransaction = new TransactionTemplate(transactionManager);
    reapTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    reapTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  @Override
  public void start() {
    lock.lock();
    try {
      if (running || stopped) {
        return;
      }
      Optional<URI> origin = properties.internalOrigin();
      if (origin.isEmpty() || !properties.secretConfigured()) {
        if (origin.isPresent()) {
          log.warn(
              "kk-studio.cluster.secret is not configured; cross-node cluster routing stays"
                  + " unavailable and this node will not register");
        }
        running = true;
        return;
      }
      Duration lease = properties.getNodeLease();
      long intervalMillis = properties.getHeartbeatInterval().toMillis();
      if (intervalMillis < 1 || intervalMillis >= lease.toMillis()) {
        throw new IllegalStateException(
            "Set kk-studio.cluster.heartbeat-interval to at least 1ms and below"
                + " kk-studio.cluster.node-lease");
      }
      try {
        registry.registerLocalNode(origin.get(), lease);
      } catch (RuntimeException error) {
        log.warn("cluster node registration failed; retrying on heartbeat", error);
      }
      lastReapNanos = nanoClock.getAsLong() - REAP_INTERVAL_NANOS;
      executor =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name("cluster-node-heartbeat").factory());
      executor.scheduleAtFixedRate(
          this::heartbeat, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
      running = true;
    } finally {
      lock.unlock();
    }
  }

  /** 单次心跳：依序续约节点和订阅，两者均成功后才允许执行回收。 */
  void heartbeat() {
    if (renewNode() && realtimeSubscriptions.renewLocalSubscriptions()) {
      reapIfDue();
    }
  }

  private boolean renewNode() {
    lock.lock();
    try {
      if (executor == null) {
        return false;
      }
      try {
        Duration lease = properties.getNodeLease();
        if (!registry.heartbeatLocalNode(lease)) {
          registry.registerLocalNode(properties.internalOrigin().orElseThrow(), lease);
        }
        return true;
      } catch (RuntimeException error) {
        log.warn("cluster node heartbeat failed", error);
        return false;
      }
    } finally {
      lock.unlock();
    }
  }

  private void reapIfDue() {
    lock.lock();
    try {
      long now = nanoClock.getAsLong();
      if (executor == null || now - lastReapNanos < REAP_INTERVAL_NANOS) {
        return;
      }
      lastReapNanos = now;
      try {
        ReapCounts counts =
            reapTransaction.execute(
                status -> {
                  registry.setReapStatementTimeout();
                  int subscriptions = realtimeSubscriptions.reapExpiredSubscriptions();
                  int nodes = registry.reapExpiredNodes(properties.getNodeLease());
                  return new ReapCounts(subscriptions, nodes);
                });
        log.debug(
            "cluster lease reap subscriptions={} nodes={}", counts.subscriptions(), counts.nodes());
      } catch (RuntimeException error) {
        log.warn("cluster lease reap deferred errorType={}", error.getClass().getSimpleName());
      }
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void stop() {
    lock.lock();
    try {
      if (!running) {
        return;
      }
      running = false;
      stopped = true;
      if (executor == null) {
        return;
      }
      executor.shutdown();
      executor = null;
      // Node renewal shares this lock; subscription renewal has its own terminal release gate.
      // A late resync callback need not finish before the two leases can be safely removed.
      realtimeSubscriptions.releaseLocalSubscriptions();
      try {
        registry.unregisterLocalNode();
      } catch (RuntimeException error) {
        log.warn(
            "cluster node unregister failed; relying on lease expiry errorType={}",
            error.getClass().getSimpleName());
      }
    } finally {
      lock.unlock();
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  /** 相位低于 HarnessRuntimeLifecycle：启动时先注册节点再开始分派，关闭时先完成排空再反注册节点。 */
  @Override
  public int getPhase() {
    return Integer.MAX_VALUE - 1;
  }

  private record ReapCounts(int subscriptions, int nodes) {}
}
