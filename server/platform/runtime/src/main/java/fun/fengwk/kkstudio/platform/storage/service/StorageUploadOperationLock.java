package fun.fengwk.kkstudio.platform.storage.service;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单个 upload 的「对象写入 + 绑定」与「后台清理」之间的互斥边界。
 *
 * <p>complete/stage 在写临时/候选对象并绑定上传事实的整个窗口内独占持锁；后台清理（{@link StorageUploadService#expireOnce()}）在
 * claim 之前非阻塞尝试同一把锁，拿不到就跳过本轮 —— 绝不在无锁状态下删除任何清理证据（临时对象、 候选对象或上传行）。锁只串行化同一个 upload
 * 的操作，<b>不参与数据库事务</b>：持锁连接独立于业务连接池，持锁期间禁止在数据库事务或行锁内执行 S3 I/O 的约定不变。
 *
 * <p>调用顺序约定：必须在任何业务事务/行锁之前取锁，否则并发路径可能形成「持行锁等锁、持锁等行锁」的死锁环。
 *
 * <p>实现基于 PostgreSQL 会话级 advisory lock。准入、登录和 SQL 共享取锁期限；后台尝试不等许可或锁，I/O 最多等一秒。
 * 解锁与关闭另共享一秒。调用方停止等待不代表 JDBC 已退出，许可始终跟随物理会话。
 *
 * @author fengwk
 */
@Slf4j
public class StorageUploadOperationLock {

  public static final int DEFAULT_MAX_CONCURRENT_CONNECTIONS = 16;
  private static final long IO_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(1);

  /** 固定 namespace：与 harness runtime 的树锁/准入锁 namespace 都不同，避免跨子域在同一把 advisory 锁上串行。 */
  static final int NAMESPACE = 0x53544C4B;

  private static final String ACQUIRE_SQL = "select true from pg_advisory_lock(?::int, ?::int)";
  private static final String TRY_ACQUIRE_SQL = "select pg_try_advisory_lock(?::int, ?::int)";
  private static final String RELEASE_SQL = "select pg_advisory_unlock(?::int, ?::int)";
  private static final String SET_TIMEOUT_SQL =
      "select set_config('statement_timeout', ?, false), set_config('lock_timeout', ?, false)";

  private final StorageLockConnections connections;
  private final long acquireTimeoutNanos;
  private final Semaphore connectionPermits;

  public StorageUploadOperationLock(
      StorageLockConnections connections, Duration acquireTimeout, int maxConcurrentConnections) {
    this.connections = Objects.requireNonNull(connections, "connections must not be null");
    Objects.requireNonNull(acquireTimeout, "acquireTimeout must not be null");
    if (acquireTimeout.isZero() || acquireTimeout.isNegative()) {
      throw new IllegalArgumentException("acquireTimeout must be positive");
    }
    if (maxConcurrentConnections <= 0) {
      throw new IllegalArgumentException("maxConcurrentConnections must be positive");
    }
    this.acquireTimeoutNanos = acquireTimeout.toNanos();
    this.connectionPermits = new Semaphore(maxConcurrentConnections, true);
  }

  /** 准入或锁竞争返回冲突；登录、网络及语句故障不冒充锁竞争。 */
  public Handle acquire(UUID uploadId) {
    Objects.requireNonNull(uploadId, "uploadId must not be null");
    long deadline = System.nanoTime() + acquireTimeoutNanos;
    try {
      if (!connectionPermits.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
        throw uploadBusy(uploadId);
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw uploadBusy(uploadId);
    }
    return acquireSession(uploadId, false, deadline);
  }

  /** 仅在准入已满或锁被占用时返回 null。 */
  public Handle tryAcquire(UUID uploadId) {
    Objects.requireNonNull(uploadId, "uploadId must not be null");
    long deadline = System.nanoTime() + Math.min(acquireTimeoutNanos, IO_LIMIT_NANOS);
    if (!connectionPermits.tryAcquire()) {
      return null;
    }
    return acquireSession(uploadId, true, deadline);
  }

  /** 不同 UUID 的折叠碰撞只导致额外串行。 */
  static int advisoryKey(UUID uploadId) {
    return (int) (uploadId.getMostSignificantBits() ^ uploadId.getLeastSignificantBits());
  }

  private Handle acquireSession(UUID uploadId, boolean nonBlocking, long deadline) {
    CompletableFuture<Handle> result;
    try {
      result =
          CompletableFuture.supplyAsync(
              () -> openSession(uploadId, nonBlocking, deadline), Thread::startVirtualThread);
    } catch (RuntimeException | Error failure) {
      connectionPermits.release();
      throw failure;
    }
    try {
      return await(result, deadline);
    } catch (InterruptedException | TimeoutException failure) {
      // 不取消任务（尚未启动时也必须执行 finally）。处理完成与停止等待同时发生的交接竞态。
      result.thenAcceptAsync(
          handle -> {
            if (handle != null) {
              handle.close();
            }
          },
          Thread::startVirtualThread);
      if (failure instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("storage upload lock I/O did not finish", failure);
    }
  }

  private Handle openSession(UUID uploadId, boolean nonBlocking, long deadline) {
    int key = advisoryKey(uploadId);
    Connection connection = null;
    boolean handedOff = false;
    try {
      connection = connections.open(remainingMillis(deadline));
      connection.setNetworkTimeout(Runnable::run, remainingMillis(deadline));
      connection.setAutoCommit(true);
      try (PreparedStatement statement = connection.prepareStatement(SET_TIMEOUT_SQL)) {
        int millis = remainingMillis(deadline);
        statement.setString(1, Integer.toString(millis));
        // 预留返回锁超时错误的时间，只有 55P03 表明锁竞争，不能把所有语句取消都当作忙。
        statement.setString(2, Integer.toString(millis - Math.min(50, millis / 10)));
        statement.execute();
      }
      try {
        if (!callBoolean(connection, nonBlocking ? TRY_ACQUIRE_SQL : ACQUIRE_SQL, key, deadline)) {
          return null;
        }
      } catch (SQLException error) {
        if (!nonBlocking && "55P03".equals(error.getSQLState())) {
          throw uploadBusy(uploadId);
        }
        throw error;
      }
      remainingMillis(deadline);
      SessionHandle handle = new SessionHandle(connection, key);
      handedOff = true;
      return handle;
    } catch (SQLException error) {
      throw new IllegalStateException("failed to acquire storage upload lock", error);
    } finally {
      if (!handedOff) {
        closeSession(connection);
      }
    }
  }

  private static int remainingMillis(long deadline) {
    long nanos = deadline - System.nanoTime();
    if (nanos <= 0) {
      throw new IllegalStateException("storage upload lock I/O deadline exceeded");
    }
    return Math.toIntExact(Math.ceilDiv(nanos, 1_000_000L));
  }

  private static <T> T await(CompletableFuture<T> result, long deadline)
      throws InterruptedException, TimeoutException {
    try {
      return result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof Error error) {
        throw error;
      }
      throw (RuntimeException) failure.getCause();
    }
  }

  private static DomainException uploadBusy(UUID uploadId) {
    return DomainException.conflict(
        "STORAGE_CONFLICT", "upload " + uploadId + " is busy; retry later");
  }

  private static boolean callBoolean(Connection connection, String sql, int key, long deadline)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, NAMESPACE);
      statement.setInt(2, key);
      connection.setNetworkTimeout(Runnable::run, remainingMillis(deadline));
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new SQLException("missing storage lock result");
        }
        return result.getBoolean(1);
      }
    }
  }

  private void closeSession(Connection connection) {
    if (connection != null) {
      try {
        connection.close();
      } catch (SQLException | RuntimeException failure) {
        log.warn("failed to close storage upload lock session; aborting");
        try {
          connection.abort(Runnable::run);
          if (!connection.isClosed()) {
            throw new SQLException("storage lock session still open after abort");
          }
        } catch (SQLException | RuntimeException abortFailure) {
          log.error("cannot confirm storage lock session closure; retaining permit");
          abortFailure.addSuppressed(failure);
          throw new IllegalStateException(
              "cannot abort storage lock session; retaining permit", abortFailure);
        }
        if (failure instanceof RuntimeException runtime) {
          connectionPermits.release();
          throw runtime;
        }
      }
    }
    connectionPermits.release();
  }

  private final class SessionHandle implements Handle {
    private final Connection connection;
    private final int key;
    private final AtomicBoolean closed = new AtomicBoolean();

    private SessionHandle(Connection connection, int key) {
      this.connection = connection;
      this.key = key;
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      long deadline = System.nanoTime() + IO_LIMIT_NANOS;
      CompletableFuture<Void> released =
          CompletableFuture.runAsync(
              () -> {
                try {
                  if (!callBoolean(connection, RELEASE_SQL, key, deadline)) {
                    log.warn("storage upload lock no longer held");
                  }
                } catch (SQLException error) {
                  log.warn(
                      "failed to release storage upload lock; closing the lock session releases it");
                } finally {
                  closeSession(connection);
                }
              },
              Thread::startVirtualThread);
      try {
        await(released, deadline);
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        log.warn("interrupted waiting for storage lock session cleanup");
      } catch (TimeoutException error) {
        log.warn("storage lock session cleanup continues after deadline");
      }
    }
  }

  /** 独占锁句柄：{@link #close()} 幂等，释放锁、关闭持锁会话并恰好归还一次准入许可。 */
  public interface Handle extends AutoCloseable {
    @Override
    void close();
  }
}
