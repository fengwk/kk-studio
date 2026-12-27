package fun.fengwk.kkstudio.platform.harness.realtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.cluster.ClusterNodeLifecycle;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.cluster.ClusterSubscriptionLeaseCoordinator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;

/**
 * 按 Thread 维护本节点 realtime 订阅租约，并判定其它节点是否存在有效订阅。
 *
 * <p>本节点只在首个浏览器订阅建立时登记一份 {@code (threadId, nodeInstanceId)} 租约，随后由 {@link ClusterNodeLifecycle}
 * 在心跳成功后异步分批续租；末个订阅释放时删除租约，节点退出时清理本节点全部租约。租约时长与 {@code cluster_node} 相同（默认 45 秒，心跳 15
 * 秒），所有时间判断都下推到数据库现在时。节点 ID 不设外键：远端订阅只有同时满足订阅租约未过期且对应 {@code cluster_node} 租约未过期时才有效。
 *
 * <p>发布路径按 Thread 查询远端订阅，并复用一秒有界缓存，避免每个增量事件都执行 SQL。查询失败直接向上抛出，绝不退化为“没有远端订阅”。注册、续租、 注销按 Thread
 * 分段串行，批次用 LocalThread 对象身份校验代次；续租失败或恢复时在锁外调用 resync 回调，避免与 Hub 资源锁形成锁序反转。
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

  /** 只续租能立即锁住的现有行：会话删除会级联锁住多行，持锁等待会互相死锁。 */
  static final String RENEW_SQL =
      """
      with held as (
          select thread_id
          from realtime_subscription
          where cluster_node_id = :nodeInstanceId and thread_id in (:threadIds)
          for update skip locked
      )
      update realtime_subscription s
      set updated_at = current_timestamp,
          lease_until = statement_timestamp() + (:leaseMillis * interval '1 millisecond')
      from held h
      where s.thread_id = h.thread_id and s.cluster_node_id = :nodeInstanceId
      returning s.thread_id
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

  private static final int BATCH_SIZE = 128;
  static final int MAX_CACHE_ENTRIES = 4096;

  private static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(1);

  private final JdbcClient jdbcClient;
  private final UUID localNodeId;
  private final Duration lease;
  private final boolean enabled;
  private final long cacheTtlNanos;
  private final long leaseNanos;
  private final LongSupplier nanoClock;
  private final ReentrantLock cacheLock = new ReentrantLock();
  private final ReentrantLock[] stripes =
      IntStream.range(0, 4096).mapToObj(i -> new ReentrantLock()).toArray(ReentrantLock[]::new);

  /** 本节点当前活跃的 Thread 订阅；value 记录同 Thread 的 Hub 状态引用计数与 resync 回调。 */
  private final Map<UUID, LocalThread> localThreads = new ConcurrentHashMap<>();

  /** 按 Thread 的远端订阅快照，访问顺序 LRU 且容量有界；只在 {@link #cacheLock} 内读写。 */
  private final LinkedHashMap<UUID, RemotePresence> remoteCache =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, RemotePresence> eldest) {
          return size() > MAX_CACHE_ENTRIES;
        }
      };

  /** 一旦释放本节点全部租约，注册与续租永久关闭，迟到的生命周期回调不得复活订阅。 */
  private volatile boolean released;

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
    ReentrantLock lock = stripes[stripe(threadId)];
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

  /**
   * Stop renewal immediately; remote cleanup can run off the notification and heartbeat threads.
   */
  public void unregister(UUID threadId, Executor leaseCleanup) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(leaseCleanup, "leaseCleanup");
    boolean removed;
    ReentrantLock lock = stripes[stripe(threadId)];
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
    ReentrantLock lock = stripes[stripe(threadId)];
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
   * 异常的路径。回调统一在分段锁外执行，失败不向心跳抛出且不做额外重试。
   */
  @Override
  public boolean renewLocalSubscriptions() {
    if (!enabled) {
      return false;
    }
    List<Runnable> resyncs = new ArrayList<>();
    List<Map.Entry<UUID, LocalThread>> deferred = new ArrayList<>();
    boolean complete = true;
    var snapshot = new ArrayList<>(localThreads.entrySet());
    // 先跑完全部批次的免等待批量续租，避免单行补登等待行锁时拖住后续批次导致无关租约过期。
    for (int i = 0; i < snapshot.size() && !released; i += BATCH_SIZE) {
      var batch = snapshot.subList(i, Math.min(i + BATCH_SIZE, snapshot.size()));
      int[] indices =
          batch.stream().mapToInt(e -> stripe(e.getKey())).distinct().sorted().toArray();
      for (int index : indices) {
        stripes[index].lock();
      }
      try {
        if (!released) {
          var active =
              batch.stream().filter(e -> localThreads.get(e.getKey()) == e.getValue()).toList();
          if (!active.isEmpty()) {
            complete &= renewBatch(active, deferred, resyncs);
          }
        }
      } finally {
        for (int index : indices) {
          stripes[index].unlock();
        }
      }
    }
    // 逐行补登只持有该 Thread 自己的分段锁并复核代次；某一行被删除事务锁住时只阻塞这一行与这一把分段锁。
    for (var entry : deferred) {
      if (released) {
        break;
      }
      ReentrantLock lock = stripes[stripe(entry.getKey())];
      lock.lock();
      try {
        if (!released && localThreads.get(entry.getKey()) == entry.getValue()) {
          complete &= renewMissingRow(entry, resyncs);
        }
      } finally {
        lock.unlock();
      }
    }
    runResyncs(resyncs);
    return complete && !released;
  }

  private boolean renewBatch(
      List<Map.Entry<UUID, LocalThread>> batch,
      List<Map.Entry<UUID, LocalThread>> deferred,
      List<Runnable> resyncs) {
    long start = nanoClock.getAsLong();
    Set<UUID> renewed;
    try {
      renewed = renewExisting(batch.stream().map(Map.Entry::getKey).toList());
    } catch (RuntimeException error) {
      batch.forEach(entry -> markInterrupted(entry, resyncs, error));
      return false;
    }
    for (var entry : batch) {
      if (!renewed.contains(entry.getKey())) {
        deferred.add(entry);
        continue;
      }
      LocalThread local = entry.getValue();
      if (local.interrupted || nanoClock.getAsLong() - local.lastRenewedAtNanos >= leaseNanos) {
        local.interrupted = false;
        resyncs.add(local.onResync);
      }
      local.lastRenewedAtNanos = start;
    }
    return true;
  }

  private boolean renewMissingRow(Map.Entry<UUID, LocalThread> entry, List<Runnable> resyncs) {
    long start = nanoClock.getAsLong();
    try {
      upsert(entry.getKey());
    } catch (RuntimeException error) {
      markInterrupted(entry, resyncs, error);
      return false;
    }
    LocalThread local = entry.getValue();
    if (local.interrupted || nanoClock.getAsLong() - local.lastRenewedAtNanos >= leaseNanos) {
      local.interrupted = false;
      resyncs.add(local.onResync);
    }
    local.lastRenewedAtNanos = start;
    return true;
  }

  private static void markInterrupted(
      Map.Entry<UUID, LocalThread> entry, List<Runnable> resyncs, RuntimeException error) {
    LocalThread local = entry.getValue();
    if (!local.interrupted) {
      local.interrupted = true;
      resyncs.add(local.onResync);
      log.warn(
          "realtime subscription renewal failed; local delivery continues threadId={} errorType={}",
          entry.getKey(),
          error.getClass().getSimpleName());
    }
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
    // 与批次按同一顺序取得写入围栏，排空所有在途 SQL 后再删除。
    for (ReentrantLock stripe : stripes) {
      stripe.lock();
    }
    try {
      if (released) {
        return;
      }
      released = true;
      localThreads.clear();
      cacheLock.lock();
      try {
        remoteCache.clear();
      } finally {
        cacheLock.unlock();
      }
      try {
        jdbcClient.sql(DELETE_ALL_SQL).param("nodeInstanceId", localNodeId).update();
      } catch (RuntimeException error) {
        log.warn(
            "cannot release realtime subscriptions on shutdown; relying on lease expiry"
                + " errorType={}",
            error.getClass().getSimpleName());
      }
    } finally {
      for (ReentrantLock stripe : stripes) {
        stripe.unlock();
      }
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
    long now = nanoClock.getAsLong();
    cacheLock.lock();
    try {
      RemotePresence cached = remoteCache.get(threadId);
      if (cached != null && now - cached.checkedAtNanos() < cacheTtlNanos) {
        return cached.present();
      }
      remoteCache.remove(threadId);
    } finally {
      cacheLock.unlock();
    }
    Boolean present =
        jdbcClient
            .sql(HAS_REMOTE_SUBSCRIPTION_SQL)
            .param("threadId", threadId)
            .param("localNodeId", localNodeId)
            .query(Boolean.class)
            .single();
    boolean value = Boolean.TRUE.equals(present);
    cacheLock.lock();
    try {
      RemotePresence latest = remoteCache.get(threadId);
      if (!released && (latest == null || now - latest.checkedAtNanos() > 0)) {
        remoteCache.put(threadId, new RemotePresence(value, now));
      }
      return value;
    } finally {
      cacheLock.unlock();
    }
  }

  private int stripe(UUID id) {
    return Math.floorMod(id.hashCode(), stripes.length);
  }

  private Set<UUID> renewExisting(List<UUID> threadIds) {
    return new HashSet<>(
        jdbcClient
            .sql(RENEW_SQL)
            .param("threadIds", threadIds)
            .param("nodeInstanceId", localNodeId)
            .param("leaseMillis", lease.toMillis())
            .query(UUID.class)
            .list());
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
