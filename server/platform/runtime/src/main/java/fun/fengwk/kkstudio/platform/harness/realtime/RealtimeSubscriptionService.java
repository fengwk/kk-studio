package fun.fengwk.kkstudio.platform.harness.realtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.cluster.ClusterNodeLifecycle;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.cluster.ClusterSubscriptionLeaseCoordinator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 按 Thread 维护本节点 realtime 订阅租约，并判定其它节点是否存在有效订阅。
 *
 * <p>本节点只在首个浏览器订阅建立时登记一份 {@code (threadId, nodeInstanceId)} 租约，随后由 {@link ClusterNodeLifecycle}
 * 的现有心跳统一续租；末个订阅释放时删除租约，节点退出时清理本节点全部租约。租约时长与 {@code cluster_node} 相同（默认 45 秒，心跳 15
 * 秒），所有时间判断都下推到数据库现在时。节点 ID 不设外键：远端订阅只有同时满足订阅租约未过期且对应 {@code cluster_node} 租约未过期时才有效。
 *
 * <p>发布路径按 Thread 查询远端订阅，并复用一秒有界缓存，避免每个增量事件都执行 SQL。查询失败直接向上抛出，绝不退化为“没有远端订阅”。注册、续租、
 * 注销共用同一把服务锁，保证最后释放后不会被迟到的续租复活；续租失败或恢复时在锁外调用 resync 回调，避免与 Hub 资源锁形成锁序反转。
 */
@Slf4j
public class RealtimeSubscriptionService implements ClusterSubscriptionLeaseCoordinator {

  static final String UPSERT_SQL =
      """
      insert into realtime_subscription (thread_id, cluster_node_id, lease_until)
      values (:threadId, :nodeInstanceId,
          statement_timestamp() + (:leaseMillis * interval '1 millisecond'))
      on conflict (thread_id, cluster_node_id) do update
      set updated_at = current_timestamp, lease_until = excluded.lease_until
      """;

  static final String DELETE_SQL =
      """
      delete from realtime_subscription
      where thread_id = :threadId
        and cluster_node_id = :nodeInstanceId
      """;

  /** 跳过正被会话删除锁住的行，避免两边按相反顺序锁多行；跳过的行随会话删除或租约到期消失。 */
  static final String DELETE_ALL_SQL =
      """
      with candidates as (
          select thread_id
          from realtime_subscription
          where cluster_node_id = :nodeInstanceId
          for update skip locked
      )
      delete from realtime_subscription s
      using candidates c
      where s.thread_id = c.thread_id and s.cluster_node_id = :nodeInstanceId
      """;

  static final String HAS_REMOTE_SUBSCRIPTION_SQL =
      """
      select exists(
          select 1
          from realtime_subscription s
          join cluster_node n on n.id = s.cluster_node_id
          where s.thread_id = :threadId
            and s.cluster_node_id <> :localNodeId
            and s.lease_until > statement_timestamp()
            and n.lease_until > statement_timestamp())
      """;

  private static final String REAP_SQL =
      """
      with candidates as (
          select thread_id, cluster_node_id
          from realtime_subscription
          where lease_until < statement_timestamp() - (:graceMillis * interval '1 millisecond')
          order by lease_until, thread_id, cluster_node_id
          limit 128
          for update skip locked
      )
      delete from realtime_subscription s
      using candidates c
      where s.thread_id = c.thread_id and s.cluster_node_id = c.cluster_node_id
        and s.lease_until < statement_timestamp() - (:graceMillis * interval '1 millisecond')
      """;

  static final int MAX_CACHE_ENTRIES = 4096;

  private static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(1);

  private final JdbcClient jdbcClient;
  private final UUID localNodeId;
  private final Duration lease;
  private final boolean enabled;
  private final long cacheTtlNanos;
  private final long leaseNanos;
  private final LongSupplier nanoClock;
  private final ReentrantLock lock = new ReentrantLock();

  /** 本节点当前活跃的 Thread 订阅；value 记录同 Thread 的 Hub 状态引用计数与 resync 回调。 */
  private final Map<UUID, LocalThread> localThreads = new HashMap<>();

  /** 按 Thread 的远端订阅快照，访问顺序 LRU 且容量有界；只在 {@link #lock} 内读写。 */
  private final LinkedHashMap<UUID, RemotePresence> remoteCache =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, RemotePresence> eldest) {
          return size() > MAX_CACHE_ENTRIES;
        }
      };

  /** 一旦释放本节点全部租约，注册与续租永久关闭，迟到的生命周期回调不得复活订阅。 */
  private boolean released;

  public RealtimeSubscriptionService(
      JdbcClient jdbcClient, UUID localNodeId, ClusterProperties properties) {
    this(jdbcClient, localNodeId, properties, DEFAULT_CACHE_TTL, System::nanoTime);
  }

  RealtimeSubscriptionService(
      JdbcClient jdbcClient,
      UUID localNodeId,
      ClusterProperties properties,
      Duration cacheTtl,
      LongSupplier nanoClock) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    this.localNodeId = Objects.requireNonNull(localNodeId, "localNodeId");
    ClusterProperties clusterProperties = Objects.requireNonNull(properties, "properties");
    this.lease = clusterProperties.getNodeLease();
    this.leaseNanos = lease.toNanos();
    this.enabled = clusterProperties.remoteRoutingConfigured();
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    Objects.requireNonNull(cacheTtl, "cacheTtl");
    long ttlNanos = cacheTtl.toNanos();
    if (ttlNanos <= 0) {
      throw new IllegalArgumentException("cacheTtl must be positive");
    }
    this.cacheTtlNanos = ttlNanos;
  }

  /**
   * 登记本节点对 Thread 的订阅；重复调用只增加本地引用计数，不重复占租约行。
   *
   * <p>登记失败仍保留本地跟踪，使后续心跳可以重新 upsert；异常交给 Hub 记录并触发该 Thread 的 resync，本机投递不受影响。
   */
  public void register(UUID threadId, Runnable onResync) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(onResync, "onResync");
    if (!enabled) {
      return;
    }
    lock.lock();
    try {
      if (released) {
        return;
      }
      long now = nanoClock.getAsLong();
      LocalThread local = localThreads.get(threadId);
      if (local == null) {
        local = new LocalThread(now);
        localThreads.put(threadId, local);
      }
      local.subscribers++;
      local.onResync = onResync;
      try {
        upsert(threadId);
        local.lastRenewedAtNanos = now;
        local.interrupted = false;
      } catch (RuntimeException error) {
        local.interrupted = true;
        throw error;
      }
    } finally {
      lock.unlock();
    }
  }

  /** 释放一份本节点订阅；引用计数归零时删除租约行。 */
  public void unregister(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    lock.lock();
    try {
      if (releaseReference(threadId)) {
        delete(threadId);
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Stop renewal immediately; remote cleanup can run off the notification and heartbeat threads.
   */
  public void unregister(UUID threadId, Executor leaseCleanup) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(leaseCleanup, "leaseCleanup");
    boolean removed;
    lock.lock();
    try {
      removed = releaseReference(threadId);
    } finally {
      lock.unlock();
    }
    if (!removed) {
      return;
    }
    try {
      leaseCleanup.execute(() -> deleteReleasedLease(threadId));
    } catch (RejectedExecutionException error) {
      // A lease no longer renewed can safely expire if the bounded cleanup pool is full.
      log.warn("realtime lease cleanup rejected; relying on lease expiry threadId={}", threadId);
    }
  }

  private boolean releaseReference(UUID threadId) {
    if (!enabled || released) {
      return false;
    }
    LocalThread local = localThreads.get(threadId);
    if (local == null || --local.subscribers > 0) {
      return false;
    }
    localThreads.remove(threadId);
    return true;
  }

  private void deleteReleasedLease(UUID threadId) {
    lock.lock();
    try {
      // An asynchronously scheduled deletion must not remove a new registration's lease.
      if (released || localThreads.containsKey(threadId)) {
        return;
      }
      try {
        delete(threadId);
      } catch (RuntimeException error) {
        log.warn(
            "cannot delete realtime lease; relying on lease expiry threadId={} errorType={}",
            threadId,
            error.getClass().getSimpleName());
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * 由节点心跳续租全部活跃订阅。
   *
   * <p>每个 Thread 独立续租与记录健康状态：某个 Thread 因外键等原因失败不会阻止后续 Thread 续租。首次失败与恢复各触发一次该 Thread 的
   * resync；任一相邻两次成功续租的单调时钟间隔达到租约时长，也视为可能发生通知空窗并在恢复续租后触发 resync，覆盖心跳提前返回或长停顿但不抛 SQL
   * 异常的路径。回调统一在服务锁外执行，失败不向心跳抛出且不做额外重试。
   */
  @Override
  public boolean renewLocalSubscriptions() {
    if (!enabled) {
      return false;
    }
    List<Runnable> resyncs = new ArrayList<>();
    boolean renewed = true;
    lock.lock();
    try {
      if (released) {
        return false;
      }
      long now = nanoClock.getAsLong();
      for (Map.Entry<UUID, LocalThread> entry : localThreads.entrySet()) {
        UUID threadId = entry.getKey();
        LocalThread local = entry.getValue();
        try {
          upsert(threadId);
          long previousRenewalNanos = local.lastRenewedAtNanos;
          local.lastRenewedAtNanos = now;
          if (local.interrupted || now - previousRenewalNanos >= leaseNanos) {
            local.interrupted = false;
            resyncs.add(local.onResync);
          }
        } catch (RuntimeException error) {
          renewed = false;
          if (!local.interrupted) {
            local.interrupted = true;
            resyncs.add(local.onResync);
          }
          log.warn(
              "realtime subscription renewal failed; local delivery continues threadId={}"
                  + " activeThreads={} errorType={}",
              threadId,
              localThreads.size(),
              error.getClass().getSimpleName());
        }
      }
    } finally {
      lock.unlock();
    }
    runResyncs(resyncs);
    return renewed;
  }

  /** 按订阅自身租约回收；节点注册缺失不影响保留未过 grace 的订阅。 */
  @Override
  public int reapExpiredSubscriptions() {
    return jdbcClient.sql(REAP_SQL).param("graceMillis", lease.toMillis()).update();
  }

  /** 节点正常退出时清理本节点全部订阅；失败只记录安全错误，残留行由租约到期兜底。 */
  @Override
  public void releaseLocalSubscriptions() {
    if (!enabled) {
      return;
    }
    lock.lock();
    try {
      if (released) {
        return;
      }
      // 先闭合生命周期边界，再清空本地状态：之后迟到的 register/renew 只能 no-op。
      released = true;
      localThreads.clear();
      remoteCache.clear();
      try {
        jdbcClient.sql(DELETE_ALL_SQL).param("nodeInstanceId", localNodeId).update();
      } catch (RuntimeException error) {
        log.warn(
            "cannot release realtime subscriptions on shutdown; relying on lease expiry"
                + " errorType={}",
            error.getClass().getSimpleName());
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * 判断指定 Thread 是否在其它节点存在有效订阅。
   *
   * <p>结果按 Thread 缓存一秒且容量有界；缓存只保存“当前是否应跨节点发布”的布尔快照，不改变租约事实。数据库查询失败直接向上抛出，且不缓存失败结果。
   */
  public boolean hasRemoteSubscription(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    if (!enabled) {
      return false;
    }
    lock.lock();
    try {
      long now = nanoClock.getAsLong();
      RemotePresence cached = remoteCache.get(threadId);
      if (cached != null && now - cached.checkedAtNanos() < cacheTtlNanos) {
        return cached.present();
      }
      remoteCache.remove(threadId);
      Boolean present =
          jdbcClient
              .sql(HAS_REMOTE_SUBSCRIPTION_SQL)
              .param("threadId", threadId)
              .param("localNodeId", localNodeId)
              .query(Boolean.class)
              .single();
      boolean value = Boolean.TRUE.equals(present);
      remoteCache.put(threadId, new RemotePresence(value, now));
      return value;
    } finally {
      lock.unlock();
    }
  }

  private void upsert(UUID threadId) {
    jdbcClient
        .sql(UPSERT_SQL)
        .param("threadId", threadId)
        .param("nodeInstanceId", localNodeId)
        .param("leaseMillis", lease.toMillis())
        .update();
  }

  private void delete(UUID threadId) {
    jdbcClient
        .sql(DELETE_SQL)
        .param("threadId", threadId)
        .param("nodeInstanceId", localNodeId)
        .update();
  }

  private static void runResyncs(List<Runnable> resyncs) {
    for (Runnable resync : resyncs) {
      try {
        resync.run();
      } catch (RuntimeException error) {
        log.warn(
            "realtime subscription resync callback failed errorType={}",
            error.getClass().getSimpleName());
      }
    }
  }

  private static final class LocalThread {
    private int subscribers;
    private Runnable onResync;
    private boolean interrupted;
    private long lastRenewedAtNanos;

    private LocalThread(long lastRenewedAtNanos) {
      this.lastRenewedAtNanos = lastRenewedAtNanos;
    }
  }

  private record RemotePresence(boolean present, long checkedAtNanos) {}
}
