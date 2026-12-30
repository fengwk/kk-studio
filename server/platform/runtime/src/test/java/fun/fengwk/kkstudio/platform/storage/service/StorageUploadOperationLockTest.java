package fun.fengwk.kkstudio.platform.storage.service;

import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.POSTGRES;
import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.storage.configuration.S3StorageConfiguration;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

/**
 * {@link StorageUploadOperationLock} 的真实 PostgreSQL 会话锁语义与有界并发准入测试。
 *
 * <p>不需要 Spring 上下文：直接连接共享测试容器，验证锁的独占性、释放与泄漏语义、专用物理连接有界并发准入、 总超时预算扣减、非阻塞跳过、异常归还、会话断开崩溃恢复以及 Long ->
 * key 映射稳定性。锁的作用域是会话，因此这里每次 acquire 都是一条独立物理连接，与生产实现完全一致。
 */
class StorageUploadOperationLockTest {

  private static final Duration ACQUIRE_TIMEOUT = Duration.ofSeconds(5);

  /** 记录开出的全部会话：任何失败路径都不允许遗留 DriverManager 连接。 */
  private final List<Connection> opened = new CopyOnWriteArrayList<>();

  private final StorageUploadOperationLock lock =
      new StorageUploadOperationLock(
          millis -> openConnection(),
          ACQUIRE_TIMEOUT,
          StorageUploadOperationLock.DEFAULT_MAX_CONCURRENT_CONNECTIONS);

  /** 测试意图：同一 upload 的锁是独占的；close 后必须能重新获取，其它 upload（不同 key）不受影响，且不遗留会话。 */
  @Test
  void lockIsExclusivePerUploadAndReleasedOnClose() {
    Long uploadId = nextId();
    StorageUploadOperationLock.Handle held = lock.tryAcquire(uploadId);
    assertNotNull(held, "a free upload key must be acquired");
    try {
      assertNull(lock.tryAcquire(uploadId), "the same upload must be mutually exclusive");
      try (StorageUploadOperationLock.Handle other = lock.tryAcquire(differentKey(uploadId))) {
        assertNotNull(other, "a different upload key must not be blocked");
      }
    } finally {
      held.close();
    }
    try (StorageUploadOperationLock.Handle again = lock.tryAcquire(uploadId)) {
      assertNotNull(again, "close must release the session lock");
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：close 幂等（含重复与并发调用）；锁释放与准入许可归还恰好执行一次，重复 close 绝不放大并发上限。 */
  @Test
  void closeIsIdempotentAndReleasesPermitExactlyOnce() throws Exception {
    StorageUploadOperationLock singleSlotLock =
        new StorageUploadOperationLock(millis -> openConnection(), ACQUIRE_TIMEOUT, 1);
    Long uploadId = nextId();
    StorageUploadOperationLock.Handle handle = singleSlotLock.acquire(uploadId);

    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> closers = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        closers.add(
            executor.submit(
                () -> {
                  assertTrue(start.await(5, TimeUnit.SECONDS));
                  handle.close();
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> closer : closers) {
        closer.get(5, TimeUnit.SECONDS);
      }
    }
    handle.close();

    try (StorageUploadOperationLock.Handle held = singleSlotLock.tryAcquire(uploadId)) {
      assertNotNull(held, "closing the handle must release both lock and permit");
      assertNull(
          singleSlotLock.tryAcquire(differentKey(uploadId)),
          "duplicate close must not over-release permits beyond maxConcurrentConnections");
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：阻塞取锁必须有界 —— 被占用的锁在会话局部 {@code statement_timeout} 到点后以「上传忙」失败，绝不让请求线程无限挂起，且失败会话被关闭。 */
  @Test
  void blockedAcquireFailsBoundedInsteadOfHanging() {
    Long uploadId = nextId();
    StorageUploadOperationLock shortTimeoutLock =
        new StorageUploadOperationLock(millis -> openConnection(), Duration.ofMillis(400), 2);
    try (StorageUploadOperationLock.Handle held = lock.acquire(uploadId)) {
      long startedAt = System.nanoTime();
      DomainException error =
          assertThrows(DomainException.class, () -> shortTimeoutLock.acquire(uploadId));
      assertEquals(DomainErrorCode.CONFLICT, error.code());
      assertEquals("STORAGE_CONFLICT", error.reason());
      long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
      assertTrue(elapsedMillis >= 300L, "the acquisition must actually wait: " + elapsedMillis);
      assertTrue(
          elapsedMillis < 5_000L, "the blocked acquisition must fail fast: " + elapsedMillis);
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：连接来源抛出 SQLException / RuntimeException / Error 时都必须上报失败并准确归还准入许可，绝不泄漏槽位。 */
  @Test
  void connectionOpenFailureIsReportedWithoutLeakingPermits() {
    AtomicInteger attempt = new AtomicInteger();
    StorageUploadOperationLock flakyLock =
        new StorageUploadOperationLock(
            millis -> {
              int step = attempt.getAndIncrement();
              if (step == 0) {
                throw new SQLException("lock connection unavailable");
              }
              if (step == 1) {
                throw new SQLException("tryAcquire connection unavailable");
              }
              if (step == 2) {
                throw new IllegalStateException("open runtime failure");
              }
              if (step == 3) {
                throw new AssertionError("open fatal error");
              }
              return openConnection();
            },
            ACQUIRE_TIMEOUT,
            1);
    Long uploadId = nextId();
    assertThrows(IllegalStateException.class, () -> flakyLock.acquire(uploadId));
    assertThrows(IllegalStateException.class, () -> flakyLock.tryAcquire(uploadId));
    IllegalStateException runtimeFailure =
        assertThrows(IllegalStateException.class, () -> flakyLock.acquire(uploadId));
    assertEquals("open runtime failure", runtimeFailure.getMessage());
    AssertionError fatalError =
        assertThrows(AssertionError.class, () -> flakyLock.tryAcquire(uploadId));
    assertEquals("open fatal error", fatalError.getMessage());

    try (StorageUploadOperationLock.Handle recovered = flakyLock.tryAcquire(uploadId)) {
      assertNotNull(recovered, "all failed open attempts must return the single admission permit");
    }
    assertAllSessionsClosed();
  }

  /**
   * 测试意图：Long -> key 必须稳定（跨进程/跨版本一致），否则滚动发布期间不同节点会落到不同的锁上；namespace 固定且与 Harness 的 Join 准入锁（双 int
   * 键空间的另一个使用者）不同，避免跨子域在同一把 advisory 锁上意外串行。
   */
  @Test
  void advisoryKeyIsStableAndNamespaced() {
    assertEquals(0x53544C4B, StorageUploadOperationLock.NAMESPACE);
    Long fixed = 4294967496L;
    assertEquals(201, StorageUploadOperationLock.advisoryKey(fixed));
    assertEquals(
        StorageUploadOperationLock.advisoryKey(fixed),
        StorageUploadOperationLock.advisoryKey(Long.valueOf(fixed.toString())));
    assertNotEquals(
        StorageUploadOperationLock.advisoryKey(fixed),
        StorageUploadOperationLock.advisoryKey(4294967497L));
  }

  /** 测试意图：取锁预算与最大并发物理连接数必须为正，非法参数在构造期确定性失败。 */
  @Test
  void rejectsInvalidConstructionArguments() {
    assertThrows(
        NullPointerException.class, () -> new StorageUploadOperationLock(null, ACQUIRE_TIMEOUT, 1));
    assertThrows(
        NullPointerException.class,
        () -> new StorageUploadOperationLock(millis -> openConnection(), null, 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> new StorageUploadOperationLock(millis -> openConnection(), Duration.ZERO, 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> new StorageUploadOperationLock(millis -> openConnection(), Duration.ofMillis(-1), 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> new StorageUploadOperationLock(millis -> openConnection(), ACQUIRE_TIMEOUT, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new StorageUploadOperationLock(millis -> openConnection(), ACQUIRE_TIMEOUT, -1));
  }

  /** 测试意图：会话上的 SQL 失败必须上报为锁基础设施失败，且失败会话立即关闭并归还准入许可。 */
  @Test
  void statementFailureIsReportedAndSessionClosedAndPermitReturned() throws SQLException {
    Connection real = openConnection();
    Connection failing =
        intercept(real, "prepareStatement", new SQLException("lock statement failed"));
    AtomicBoolean failFirst = new AtomicBoolean(true);
    StorageUploadOperationLock failingLock =
        new StorageUploadOperationLock(
            millis -> failFirst.getAndSet(false) ? failing : openConnection(), ACQUIRE_TIMEOUT, 1);

    assertThrows(IllegalStateException.class, () -> failingLock.tryAcquire(nextId()));
    assertTrue(real.isClosed(), "a failed acquisition must close its dedicated session");
    try (StorageUploadOperationLock.Handle recovered = failingLock.tryAcquire(nextId())) {
      assertNotNull(recovered, "a failed statement must return the admission permit");
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：驱动/连接运行期异常原样上抛，且关闭会话并归还准入许可。 */
  @Test
  void runtimeFailureDuringAcquisitionIsPropagatedAndSessionClosedAndPermitReturned()
      throws SQLException {
    Connection real = openConnection();
    Connection failing =
        intercept(real, "setAutoCommit", new IllegalStateException("driver exploded"));
    AtomicBoolean failFirst = new AtomicBoolean(true);
    StorageUploadOperationLock failingLock =
        new StorageUploadOperationLock(
            millis -> failFirst.getAndSet(false) ? failing : openConnection(), ACQUIRE_TIMEOUT, 1);

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> failingLock.acquire(nextId()));
    assertEquals("driver exploded", error.getMessage());
    assertTrue(real.isClosed(), "a failed acquisition must close its dedicated session");
    try (StorageUploadOperationLock.Handle recovered = failingLock.tryAcquire(nextId())) {
      assertNotNull(recovered, "a runtime failure during acquisition must return the permit");
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：关闭会话抛 SQLException 必须被吞掉且恰好归还一次许可；抛 RuntimeException 时异常上抛但许可仍恰好归还一次。 */
  @Test
  void closeFailureReturnsPermitExactlyOnce() throws SQLException {
    Connection realSqlFail = openConnection();
    Connection failingSqlClose = intercept(realSqlFail, "close", new SQLException("close failed"));
    AtomicInteger step = new AtomicInteger();
    Connection realRuntimeFail = openConnection();
    Connection failingRuntimeClose =
        intercept(realRuntimeFail, "close", new IllegalStateException("close runtime boom"));
    StorageUploadOperationLock singleSlotLock =
        new StorageUploadOperationLock(
            millis -> {
              int current = step.getAndIncrement();
              if (current == 0) {
                return failingSqlClose;
              }
              if (current == 1) {
                return failingRuntimeClose;
              }
              return openConnection();
            },
            ACQUIRE_TIMEOUT,
            1);

    StorageUploadOperationLock.Handle sqlFailHandle = singleSlotLock.tryAcquire(nextId());
    assertNotNull(sqlFailHandle);
    assertDoesNotThrow(
        sqlFailHandle::close, "a failing session close must not surface to the caller");
    sqlFailHandle.close();
    assertTrue(realSqlFail.isClosed(), "failed close must abort the session");

    StorageUploadOperationLock.Handle runtimeFailHandle = singleSlotLock.tryAcquire(nextId());
    assertNotNull(runtimeFailHandle, "permit must be returned even when close throws SQLException");
    IllegalStateException closeBoom =
        assertThrows(IllegalStateException.class, runtimeFailHandle::close);
    assertEquals("close runtime boom", closeBoom.getMessage());
    assertDoesNotThrow(
        runtimeFailHandle::close, "repeat close after failure must be idempotent no-op");
    assertTrue(realRuntimeFail.isClosed(), "failed close must abort the session");

    Long uploadId = nextId();
    try (StorageUploadOperationLock.Handle third = singleSlotLock.tryAcquire(uploadId)) {
      assertNotNull(
          third, "permit must be returned even when connection.close throws RuntimeException");
      assertNull(
          singleSlotLock.tryAcquire(differentKey(uploadId)),
          "repeat close after failure must not release extra permits");
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：显式解锁失败也必须关掉会话并归还准入许可 —— 会话结束释放锁是最后一道保证。 */
  @Test
  void unlockFailureStillReleasesTheLockAndReturnsPermit() throws SQLException {
    Long uploadId = nextId();
    Connection real = openConnection();
    Connection unlockFailing = interceptUnlock(real, new SQLException("unlock failed"));
    AtomicBoolean failFirst = new AtomicBoolean(true);
    StorageUploadOperationLock failingLock =
        new StorageUploadOperationLock(
            millis -> failFirst.getAndSet(false) ? unlockFailing : openConnection(),
            ACQUIRE_TIMEOUT,
            1);

    try (StorageUploadOperationLock.Handle handle = failingLock.tryAcquire(uploadId)) {
      assertNotNull(handle);
      assertNull(lock.tryAcquire(uploadId), "the lock must be held by the live session");
    }
    assertTrue(real.isClosed());
    try (StorageUploadOperationLock.Handle again = failingLock.tryAcquire(uploadId)) {
      assertNotNull(again, "closing the session must release both the lock and the permit");
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：同一 upload 上高并发争抢锁时，同时打开的物理连接与 PostgreSQL 真实会话数严格不超过上限，释放后归零。 */
  @Test
  void concurrentAcquireOnSameUploadBoundsOpenPhysicalConnections() throws Exception {
    int maxConnections = 3;
    int waiters = 8;
    String appName = "kk-upload-lock-same-" + UUID.randomUUID();
    AtomicInteger currentOpen = new AtomicInteger();
    AtomicInteger peakOpen = new AtomicInteger();
    AtomicInteger activeHolders = new AtomicInteger();
    AtomicInteger peakHolders = new AtomicInteger();
    StorageUploadOperationLock boundedLock =
        new StorageUploadOperationLock(
            millis -> openTrackedConnection(appName, currentOpen, peakOpen),
            Duration.ofSeconds(10),
            maxConnections);

    Long uploadId = nextId();
    CountDownLatch waitersLaunched = new CountDownLatch(waiters);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> futures = new ArrayList<>(waiters);
      try (StorageUploadOperationLock.Handle held = boundedLock.acquire(uploadId)) {
        assertEquals(1, activeHolders.incrementAndGet());
        peakHolders.accumulateAndGet(1, Math::max);
        for (int i = 0; i < waiters; i++) {
          futures.add(
              executor.submit(
                  () -> {
                    waitersLaunched.countDown();
                    try (StorageUploadOperationLock.Handle acquired =
                        boundedLock.acquire(uploadId)) {
                      assertNotNull(acquired);
                      int concurrent = activeHolders.incrementAndGet();
                      peakHolders.accumulateAndGet(concurrent, Math::max);
                      try {
                        assertTrue(
                            currentOpen.get() <= maxConnections,
                            "live connections must never exceed cap: " + currentOpen.get());
                        Thread.sleep(20);
                      } finally {
                        activeHolders.decrementAndGet();
                      }
                    }
                    return null;
                  }));
        }
        assertTrue(waitersLaunched.await(5, TimeUnit.SECONDS));
        waitUntilCondition(() -> currentOpen.get() == maxConnections, Duration.ofSeconds(3));
        assertEquals(
            maxConnections,
            currentOpen.get(),
            "admission must saturate exactly at maxConcurrentConnections while contended");
        int pgSessions = countPostgresSessions(appName);
        assertTrue(
            pgSessions <= maxConnections,
            "real PG sessions must stay <= " + maxConnections + " but was " + pgSessions);
        activeHolders.decrementAndGet();
      }
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    }

    assertEquals(1, peakHolders.get(), "same uploadId must remain strictly mutually exclusive");
    assertEquals(0, currentOpen.get(), "all physical lock connections must close after release");
    assertTrue(
        peakOpen.get() <= maxConnections,
        "peak concurrent physical connections must be <= "
            + maxConnections
            + " but was "
            + peakOpen.get());
    assertPostgresSessionsDrainToZero(appName);
    assertAllSessionsClosed();
  }

  /** 测试意图：不同 upload 上高并发持锁时，可并发至上限但绝不超过上限，释放后 PostgreSQL 真实会话数归零。 */
  @Test
  void concurrentAcquireOnDistinctUploadsBoundsOpenPhysicalConnections() throws Exception {
    int maxConnections = 3;
    int tasks = 12;
    String appName = "kk-upload-lock-distinct-" + UUID.randomUUID();
    AtomicInteger currentOpen = new AtomicInteger();
    AtomicInteger peakOpen = new AtomicInteger();
    List<Long> uploadIds = distinctKeyUploadIds(tasks);
    StorageUploadOperationLock boundedLock =
        new StorageUploadOperationLock(
            millis -> openTrackedConnection(appName, currentOpen, peakOpen),
            Duration.ofSeconds(10),
            maxConnections);

    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch allCapSlotsHeld = new CountDownLatch(maxConnections);
    CountDownLatch releaseFirstWave = new CountDownLatch(1);
    AtomicInteger firstWaveClaimed = new AtomicInteger();
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> futures = new ArrayList<>(tasks);
      for (Long uploadId : uploadIds) {
        futures.add(
            executor.submit(
                () -> {
                  assertTrue(start.await(5, TimeUnit.SECONDS));
                  try (StorageUploadOperationLock.Handle acquired = boundedLock.acquire(uploadId)) {
                    assertNotNull(acquired);
                    assertTrue(
                        currentOpen.get() <= maxConnections,
                        "live connections must never exceed cap: " + currentOpen.get());
                    if (firstWaveClaimed.incrementAndGet() <= maxConnections) {
                      allCapSlotsHeld.countDown();
                      assertTrue(releaseFirstWave.await(5, TimeUnit.SECONDS));
                    }
                  }
                  return null;
                }));
      }
      start.countDown();
      assertTrue(allCapSlotsHeld.await(5, TimeUnit.SECONDS));
      // 给其余竞争线程足够时间进入准入等待，确认活跃连接与真实 PG 会话严格封顶在 maxConnections。
      Thread.sleep(100);
      assertEquals(maxConnections, currentOpen.get());
      assertEquals(
          maxConnections,
          countPostgresSessions(appName),
          "real PG sessions must match and never exceed maxConcurrentConnections");
      releaseFirstWave.countDown();
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    }

    assertEquals(0, currentOpen.get());
    assertEquals(
        maxConnections,
        peakOpen.get(),
        "distinct upload locks should reach but never exceed maxConcurrentConnections");
    assertPostgresSessionsDrainToZero(appName);
    assertAllSessionsClosed();
  }

  /** 测试意图：槽位满时 tryAcquire 立即返回 null 且不打开新物理连接；pg_try_advisory_lock 返回 false 时也必须归还许可。 */
  @Test
  void tryAcquireReturnsNullImmediatelyWithoutOpeningConnectionWhenSlotsAreFull() {
    AtomicInteger openCalls = new AtomicInteger();
    StorageUploadOperationLock boundedLock =
        new StorageUploadOperationLock(
            millis -> {
              openCalls.incrementAndGet();
              return openConnection();
            },
            ACQUIRE_TIMEOUT,
            2);

    List<Long> keys = distinctKeyUploadIds(3);
    try (StorageUploadOperationLock.Handle first = boundedLock.tryAcquire(keys.get(0))) {
      assertNotNull(first);
      assertEquals(1, openCalls.get());
      // 同一 uploadId 竞争失败（打开会话后返回 false）：必须关闭会话并归还槽位。
      assertNull(boundedLock.tryAcquire(keys.get(0)));
      assertEquals(2, openCalls.get());

      try (StorageUploadOperationLock.Handle second = boundedLock.tryAcquire(keys.get(1))) {
        assertNotNull(second, "failed tryAcquire must return its permit for reuse");
        assertEquals(3, openCalls.get());

        long startedAt = System.nanoTime();
        assertNull(
            boundedLock.tryAcquire(keys.get(2)),
            "tryAcquire must return null immediately when admission slots are full");
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        assertTrue(elapsedMillis < 200L, "tryAcquire must not block: " + elapsedMillis);
        assertEquals(
            3,
            openCalls.get(),
            "tryAcquire must not open a physical connection when admission slots are full");
      }

      try (StorageUploadOperationLock.Handle third = boundedLock.tryAcquire(keys.get(2))) {
        assertNotNull(third, "releasing a slot must allow tryAcquire to proceed");
        assertEquals(4, openCalls.get());
      }
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：槽位满时阻塞 acquire 等待至 acquireTimeout 精准抛 STORAGE_CONFLICT，不新建物理连接且不泄漏许可。 */
  @Test
  void blockingAcquireTimesOutOnAdmissionWithoutOpeningConnectionOrLeakingPermits() {
    AtomicInteger openCalls = new AtomicInteger();
    StorageUploadOperationLock boundedLock =
        new StorageUploadOperationLock(
            millis -> {
              openCalls.incrementAndGet();
              return openConnection();
            },
            Duration.ofMillis(300),
            2);

    List<Long> keys = distinctKeyUploadIds(3);
    try (StorageUploadOperationLock.Handle first = boundedLock.acquire(keys.get(0));
        StorageUploadOperationLock.Handle second = boundedLock.acquire(keys.get(1))) {
      assertNotNull(first);
      assertNotNull(second);
      assertEquals(2, openCalls.get());

      long startedAt = System.nanoTime();
      DomainException error =
          assertThrows(DomainException.class, () -> boundedLock.acquire(keys.get(2)));
      long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
      assertEquals(DomainErrorCode.CONFLICT, error.code());
      assertEquals("STORAGE_CONFLICT", error.reason());
      assertTrue(elapsedMillis >= 250L, "acquire must wait up to acquireTimeout: " + elapsedMillis);
      assertTrue(elapsedMillis < 3_000L, "acquire must time out promptly: " + elapsedMillis);
      assertEquals(
          2,
          openCalls.get(),
          "timed-out admission wait must not open any physical lock connection");
    }

    // 释放后全部 2 个槽位必须可完整复用。
    try (StorageUploadOperationLock.Handle firstAgain = boundedLock.tryAcquire(keys.get(0));
        StorageUploadOperationLock.Handle secondAgain = boundedLock.tryAcquire(keys.get(1))) {
      assertNotNull(firstAgain);
      assertNotNull(secondAgain);
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：阻塞 acquire 等待准入期间（或调用前）线程被中断，立即抛 STORAGE_CONFLICT、保留中断标记且不打开物理连接。 */
  @Test
  void blockingAcquireInterruptedOnAdmissionThrowsConflictWithoutOpeningConnection()
      throws Exception {
    AtomicInteger openCalls = new AtomicInteger();
    StorageUploadOperationLock singleSlotLock =
        new StorageUploadOperationLock(
            millis -> {
              openCalls.incrementAndGet();
              return openConnection();
            },
            Duration.ofSeconds(5),
            1);

    List<Long> keys = distinctKeyUploadIds(2);
    try (StorageUploadOperationLock.Handle held = singleSlotLock.acquire(keys.get(0))) {
      assertNotNull(held);
      assertEquals(1, openCalls.get());

      CountDownLatch entered = new CountDownLatch(1);
      AtomicBoolean interruptPreserved = new AtomicBoolean();
      AtomicInteger conflictSeen = new AtomicInteger();
      Thread waiter =
          Thread.ofPlatform()
              .name("storage-lock-interrupt-waiter")
              .start(
                  () -> {
                    entered.countDown();
                    try {
                      singleSlotLock.acquire(keys.get(1));
                    } catch (DomainException error) {
                      if (error.code() == DomainErrorCode.CONFLICT
                          && "STORAGE_CONFLICT".equals(error.reason())) {
                        conflictSeen.incrementAndGet();
                      }
                      interruptPreserved.set(Thread.currentThread().isInterrupted());
                    }
                  });
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      waitUntilCondition(
          () -> waiter.getState() == Thread.State.TIMED_WAITING, Duration.ofSeconds(3));
      long startedAt = System.nanoTime();
      waiter.interrupt();
      waiter.join(3_000L);
      assertFalse(waiter.isAlive(), "interrupted waiter must abort promptly");
      long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
      assertTrue(elapsedMillis < 2_000L, "interrupted acquire must fail fast: " + elapsedMillis);
      assertEquals(1, conflictSeen.get());
      assertTrue(interruptPreserved.get(), "interrupt status must be restored");
      assertEquals(1, openCalls.get(), "interrupted waiter must not open a physical connection");
    }

    // 预中断线程调用 acquire 同样不打开连接并保留中断标记。
    Thread.currentThread().interrupt();
    try {
      DomainException error =
          assertThrows(DomainException.class, () -> singleSlotLock.acquire(keys.get(1)));
      assertEquals(DomainErrorCode.CONFLICT, error.code());
      assertEquals("STORAGE_CONFLICT", error.reason());
      assertTrue(Thread.currentThread().isInterrupted());
      assertEquals(1, openCalls.get());
    } finally {
      Thread.interrupted();
    }

    try (StorageUploadOperationLock.Handle recovered = singleSlotLock.tryAcquire(keys.get(0))) {
      assertNotNull(recovered, "interrupted acquires must leave admission permits intact");
    }
    assertAllSessionsClosed();
  }

  /** 测试意图：等待准入许可消耗的时间必须从总 acquireTimeout 中扣减，会话局部 statement_timeout 仅使用剩余预算。 */
  @Test
  void admissionWaitTimeIsDeductedFromStatementTimeout() throws Exception {
    List<Long> recordedTimeouts = new CopyOnWriteArrayList<>();
    StorageUploadOperationLock boundedLock =
        new StorageUploadOperationLock(
            millis -> recordStatementTimeouts(openConnection(), recordedTimeouts),
            Duration.ofMillis(1_000),
            2);

    List<Long> keys = distinctKeyUploadIds(2);
    Long uploadA = keys.get(0);
    Long uploadB = keys.get(1);

    try (StorageUploadOperationLock.Handle heldA = boundedLock.acquire(uploadA)) {
      StorageUploadOperationLock.Handle heldB = boundedLock.acquire(uploadB);
      recordedTimeouts.clear();

      CountDownLatch waiterStarted = new CountDownLatch(1);
      List<DomainException> observedErrors = new CopyOnWriteArrayList<>();
      Thread waiter =
          Thread.ofPlatform()
              .name("storage-lock-deadline-waiter")
              .start(
                  () -> {
                    waiterStarted.countDown();
                    observedErrors.add(
                        assertThrows(DomainException.class, () -> boundedLock.acquire(uploadA)));
                  });
      assertTrue(waiterStarted.await(5, TimeUnit.SECONDS));
      waitUntilCondition(
          () -> waiter.getState() == Thread.State.TIMED_WAITING, Duration.ofSeconds(3));
      long startedAt = System.nanoTime();
      // waiter 已在准入信号量上阻塞并冻结 deadline，再等待 450ms 后释放槽位 B 让其进入 PG 等待 uploadA。
      Thread.sleep(450);
      heldB.close();

      waiter.join(5_000L);
      assertFalse(waiter.isAlive(), "waiter must finish within acquireTimeout");
      long totalElapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
      assertEquals(1, observedErrors.size());
      DomainException error = observedErrors.get(0);
      assertEquals(DomainErrorCode.CONFLICT, error.code());
      assertEquals("STORAGE_CONFLICT", error.reason());
      assertEquals(1, recordedTimeouts.size(), "waiter must set statement_timeout once");
      long appliedTimeoutMillis = recordedTimeouts.get(0);
      assertTrue(
          appliedTimeoutMillis >= 1L && appliedTimeoutMillis <= 650L,
          "statement_timeout must deduct >= 450ms admission wait from 1000ms budget, got "
              + appliedTimeoutMillis
              + "ms");
      assertTrue(
          totalElapsedMillis < 2_000L,
          "total wait across admission and PG lock must stay bounded: "
              + totalElapsedMillis
              + "ms");
    }

    try (StorageUploadOperationLock.Handle slot1 = boundedLock.tryAcquire(uploadA);
        StorageUploadOperationLock.Handle slot2 = boundedLock.tryAcquire(uploadB)) {
      assertNotNull(slot1);
      assertNotNull(slot2);
    }
    assertAllSessionsClosed();
  }

  /** 慢建连属于设施故障；即使调用方已超时，也必须保留许可直到迟到会话真正关闭。 */
  @Test
  void expiredDeadlineAfterConnectionOpenClosesLateSessionWithoutSettingZeroTimeout()
      throws Exception {
    AtomicBoolean prepareStatementCalled = new AtomicBoolean();
    AtomicBoolean slowFirst = new AtomicBoolean(true);
    CountDownLatch resume = new CountDownLatch(1);
    CountDownLatch closed = new CountDownLatch(1);
    CountDownLatch returnPermit = new CountDownLatch(1);
    AtomicReference<Thread> opener = new AtomicReference<>();
    // 预先建立恢复会话，避免把连接建立耗时计入短预算；锁本身仍通过真实 SQL 获取。
    try (Connection delayed = openConnection();
        Connection next = openConnection()) {
      StorageUploadOperationLock slowOpenLock =
          new StorageUploadOperationLock(
              millis -> {
                if (slowFirst.getAndSet(false)) {
                  assertTrue(millis > 0 && millis <= 120);
                  opener.set(Thread.currentThread());
                  awaitResume(resume);
                  return (Connection)
                      Proxy.newProxyInstance(
                          Connection.class.getClassLoader(),
                          new Class<?>[] {Connection.class},
                          (proxy, called, args) -> {
                            if ("prepareStatement".equals(called.getName())) {
                              prepareStatementCalled.set(true);
                              throw new AssertionError(
                                  "must not issue SQL once acquireTimeout is exhausted");
                            }
                            Object result = delegateConnectionCall(delayed, proxy, called, args);
                            if ("close".equals(called.getName())) {
                              closed.countDown();
                              awaitResume(returnPermit);
                            }
                            return result;
                          });
                }
                return next;
              },
              Duration.ofMillis(120),
              1);

      long start = System.nanoTime();
      try {
        assertThrows(IllegalStateException.class, () -> slowOpenLock.acquire(nextId()));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1));
        assertNull(slowOpenLock.tryAcquire(nextId()));
        resume.countDown();
        assertTrue(closed.await(2, TimeUnit.SECONDS));
        assertTrue(delayed.isClosed());
        assertNull(slowOpenLock.tryAcquire(nextId()));
      } finally {
        resume.countDown();
        returnPermit.countDown();
      }
      assertTrue(opener.get().join(Duration.ofSeconds(2)));
      assertFalse(
          prepareStatementCalled.get(),
          "must never call set_config('statement_timeout', '0', false) after deadline expiry");

      try (StorageUploadOperationLock.Handle recovered = slowOpenLock.tryAcquire(nextId())) {
        assertNotNull(recovered, "expired slow-open attempt must close session and return permit");
      }
      assertAllSessionsClosed();
    }
  }

  @Test
  void canceledQueryIsNotLockContention() throws Exception {
    Connection real = openConnection();
    Connection canceled =
        proxy(
            real,
            (method, args) ->
                method.getName().equals("prepareStatement")
                    && args[0].toString().contains("pg_advisory_lock"),
            new SQLException("statement timeout", "57014"));
    StorageUploadOperationLock bounded =
        new StorageUploadOperationLock(millis -> canceled, ACQUIRE_TIMEOUT, 1);
    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> bounded.acquire(nextId()));
    assertEquals("57014", ((SQLException) failure.getCause()).getSQLState());
    assertAllSessionsClosed();
  }

  @Test
  void backgroundSqlTimeoutDoesNotReturnBusyOrReuseLateSession() throws Exception {
    Connection real = openConnection();
    CountDownLatch resume = new CountDownLatch(1);
    AtomicInteger networkTimeout = new AtomicInteger();
    Connection slow =
        proxy(
            real,
            (method, args) -> {
              if (method.getName().equals("setNetworkTimeout")) {
                networkTimeout.set((int) args[1]);
              }
              if (method.getName().equals("prepareStatement")
                  && args[0].toString().contains("pg_try_advisory_lock")) {
                awaitResume(resume);
              }
              return false;
            },
            new AssertionError());
    AtomicBoolean first = new AtomicBoolean(true);
    StorageUploadOperationLock bounded =
        new StorageUploadOperationLock(
            millis -> first.getAndSet(false) ? slow : openConnection(), ACQUIRE_TIMEOUT, 1);
    Long id = nextId();
    long start = System.nanoTime();
    try {
      assertThrows(IllegalStateException.class, () -> bounded.tryAcquire(id));
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
      assertTrue(networkTimeout.get() > 0 && networkTimeout.get() <= 1000);
      assertNull(bounded.tryAcquire(id));
      assertFalse(real.isClosed());
    } finally {
      resume.countDown();
    }
    try (StorageUploadOperationLock.Handle recovered = bounded.acquire(id)) {
      assertTrue(real.isClosed());
      assertNotNull(recovered);
    }
    assertAllSessionsClosed();
  }

  @Test
  void stalledCleanupRetainsPermitAndAllowsReentrantClose() throws Exception {
    Connection real = openConnection();
    CountDownLatch resume = new CountDownLatch(1);
    AtomicReference<StorageUploadOperationLock.Handle> handle = new AtomicReference<>();
    AtomicInteger unlocks = new AtomicInteger();
    Connection slow =
        proxy(
            real,
            (method, args) -> {
              if (method.getName().equals("prepareStatement")
                  && args[0].toString().contains("pg_advisory_unlock")) {
                handle.get().close();
                unlocks.incrementAndGet();
                return true;
              }
              if (method.getName().equals("close")) {
                awaitResume(resume);
              }
              return false;
            },
            new SQLException("unlock failed"));
    AtomicBoolean first = new AtomicBoolean(true);
    StorageUploadOperationLock bounded =
        new StorageUploadOperationLock(
            millis -> first.getAndSet(false) ? slow : openConnection(), ACQUIRE_TIMEOUT, 1);
    Long id = nextId();
    handle.set(bounded.acquire(id));
    long start = System.nanoTime();
    try {
      handle.get().close();
      handle.get().close();
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
      assertEquals(1, unlocks.get());
      assertNull(bounded.tryAcquire(id));
      assertFalse(real.isClosed());
    } finally {
      resume.countDown();
    }
    try (StorageUploadOperationLock.Handle recovered = bounded.acquire(id)) {
      assertTrue(real.isClosed());
      assertNotNull(recovered);
      assertNull(bounded.tryAcquire(differentKey(id)));
    }
    assertAllSessionsClosed();
  }

  private static void awaitResume(CountDownLatch resume) {
    try {
      assertTrue(resume.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  /** 测试意图：真实 PostgreSQL 17 会话异常断开（崩溃恢复）后，advisory lock 立即由数据库释放；关闭失效句柄也不泄漏许可。 */
  @Test
  void crashedPostgresSessionReleasesAdvisoryLockAndCleanupReturnsPermit() throws Exception {
    String appName = "kk-upload-lock-crash-" + UUID.randomUUID();
    StorageUploadOperationLock boundedLock =
        new StorageUploadOperationLock(millis -> openConnection(appName), ACQUIRE_TIMEOUT, 2);

    Long uploadId = nextId();
    StorageUploadOperationLock.Handle crashed = boundedLock.acquire(uploadId);
    assertNotNull(crashed);
    assertNull(boundedLock.tryAcquire(uploadId), "held lock must exclude other sessions");

    // 从独立控制连接强杀持锁后端会话，模拟持锁节点突然崩溃。
    int terminated = terminatePostgresSessions(appName);
    assertEquals(1, terminated, "must terminate the single live holder backend");
    assertPostgresSessionsDrainToZero(appName);

    // 后端断开后数据库自动释放会话级锁，新会话可立即重新获取同一 upload 的锁。
    try (StorageUploadOperationLock.Handle recovered = boundedLock.tryAcquire(uploadId)) {
      assertNotNull(recovered, "PostgreSQL must release session advisory lock on backend crash");
    }

    // 失效句柄 close 时会遇到已断开连接，必须吞掉 SQL 异常并归还准入许可。
    assertDoesNotThrow(crashed::close);
    List<Long> keys = distinctKeyUploadIds(2);
    try (StorageUploadOperationLock.Handle slot1 = boundedLock.tryAcquire(keys.get(0));
        StorageUploadOperationLock.Handle slot2 = boundedLock.tryAcquire(keys.get(1))) {
      assertNotNull(slot1);
      assertNotNull(slot2);
    }
    assertPostgresSessionsDrainToZero(appName);
    assertAllSessionsClosed();
  }

  /** 生产锁连接工厂在已有查询串的 JDBC URL 上追加参数，真实登录与取放锁正常且服务端不留锁。 */
  @Test
  void configuredLockConnectionsAppendBoundedParametersToUrlsWithExistingQuery() throws Exception {
    JdbcConnectionDetails details =
        new JdbcConnectionDetails() {
          @Override
          public String getUsername() {
            return POSTGRES.getUsername();
          }

          @Override
          public String getPassword() {
            return POSTGRES.getPassword();
          }

          @Override
          public String getJdbcUrl() {
            return POSTGRES.getJdbcUrl() + "?connectTimeout=30&socketTimeout=60&loginTimeout=5";
          }
        };
    StorageUploadOperationLock configured =
        new S3StorageConfiguration().storageUploadOperationLock(details);
    Long uploadId = nextId();
    try (StorageUploadOperationLock.Handle held = configured.acquire(uploadId)) {
      assertNotNull(held);
      assertEquals(1L, advisoryLockCount(uploadId));
      assertNull(configured.tryAcquire(uploadId));
    }
    assertEquals(0L, advisoryLockCount(uploadId));
    try (StorageUploadOperationLock.Handle again = configured.tryAcquire(uploadId)) {
      assertNotNull(again);
    }
    assertEquals(0L, advisoryLockCount(uploadId));
  }

  /** close 与 abort 都无法确认会话关闭时保留许可并抛 IllegalStateException，绝不超发连接槽位。 */
  @Test
  void unclosableSessionRetainsPermitInsteadOfOversubscribing() throws Exception {
    Long uploadId = nextId();
    Connection real = openConnection();
    AtomicBoolean unclosable = new AtomicBoolean(true);
    Connection wrapped =
        (Connection)
            Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                  switch (method.getName()) {
                    case "prepareStatement" -> {
                      throw new SQLException("injected statement failure");
                    }
                    case "close" -> {
                      if (unclosable.get()) {
                        throw new SQLException("close failed");
                      }
                    }
                    case "abort" -> {
                      if (unclosable.get()) {
                        throw new SQLException("abort failed");
                      }
                    }
                    case "isClosed" -> {
                      if (unclosable.get()) {
                        return false;
                      }
                    }
                    default -> {
                      // delegate below
                    }
                  }
                  return delegateConnectionCall(real, proxy, method, args);
                });
    StorageUploadOperationLock single =
        new StorageUploadOperationLock(millis -> wrapped, ACQUIRE_TIMEOUT, 1);

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> single.tryAcquire(uploadId));
    assertEquals("cannot abort storage lock session; retaining permit", error.getMessage());
    assertNull(
        single.tryAcquire(differentKey(uploadId)),
        "retained permit must keep the connection cap at 1 while session state is unknown");

    unclosable.set(false);
    real.close();
    assertAllSessionsClosed();
  }

  private long advisoryLockCount(Long uploadId) throws SQLException {
    try (Connection admin = openConnection();
        PreparedStatement statement =
            admin.prepareStatement(
                "select count(*) from pg_locks where locktype = 'advisory' and classid = ? and objid = ?")) {
      statement.setInt(1, StorageUploadOperationLock.NAMESPACE);
      statement.setInt(2, StorageUploadOperationLock.advisoryKey(uploadId));
      try (ResultSet rows = statement.executeQuery()) {
        assertTrue(rows.next());
        return rows.getLong(1);
      }
    }
  }

  /** 生成一个映射到不同 key 的 upload id，避免把「碰巧哈希碰撞」误当成锁失效。 */
  private static Long differentKey(Long uploadId) {
    int key = StorageUploadOperationLock.advisoryKey(uploadId);
    Long candidate = nextId();
    while (StorageUploadOperationLock.advisoryKey(candidate) == key) {
      candidate = nextId();
    }
    return candidate;
  }

  /** 生成若干映射到互不相同 advisory key 的 upload id。 */
  private static List<Long> distinctKeyUploadIds(int count) {
    List<Long> ids = new ArrayList<>(count);
    Set<Integer> keys = new HashSet<>(count);
    while (ids.size() < count) {
      Long candidate = nextId();
      if (keys.add(StorageUploadOperationLock.advisoryKey(candidate))) {
        ids.add(candidate);
      }
    }
    return ids;
  }

  /** 把真实会话的单个方法替换为确定性失败，其余调用透传；用于验证失败路径的资源清理。 */
  private static Connection intercept(Connection real, String methodName, Throwable thrown) {
    return proxy(real, (called, args) -> methodName.equals(called.getName()), thrown);
  }

  /** 只让显式解锁语句失败，其余语句（含 try-lock）透传。 */
  private static Connection interceptUnlock(Connection real, Throwable thrown) {
    return proxy(
        real,
        (called, args) ->
            "prepareStatement".equals(called.getName())
                && args != null
                && args.length > 0
                && args[0] instanceof String sql
                && sql.contains("advisory_unlock"),
        thrown);
  }

  /** 记录发送给 PostgreSQL 的 statement_timeout 毫秒值，同时透传真实执行。 */
  private static Connection recordStatementTimeouts(Connection real, List<Long> recordedTimeouts) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, called, args) -> {
              if ("prepareStatement".equals(called.getName())
                  && args != null
                  && args.length > 0
                  && args[0] instanceof String sql
                  && sql.contains("statement_timeout")) {
                PreparedStatement realStatement;
                try {
                  realStatement = (PreparedStatement) called.invoke(real, args);
                } catch (InvocationTargetException error) {
                  throw error.getCause();
                }
                return wrapTimeoutStatement(realStatement, recordedTimeouts);
              }
              return delegateConnectionCall(real, proxy, called, args);
            });
  }

  private static PreparedStatement wrapTimeoutStatement(
      PreparedStatement realStatement, List<Long> recordedTimeouts) {
    return (PreparedStatement)
        Proxy.newProxyInstance(
            PreparedStatement.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            (proxy, called, args) -> {
              if ("setString".equals(called.getName())
                  && args != null
                  && args.length == 2
                  && Integer.valueOf(1).equals(args[0])
                  && args[1] instanceof String value) {
                recordedTimeouts.add(Long.parseLong(value));
              }
              return switch (called.getName()) {
                case "toString" -> "recording statement";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> {
                  try {
                    yield called.invoke(realStatement, args);
                  } catch (InvocationTargetException error) {
                    throw error.getCause();
                  }
                }
              };
            });
  }

  private static Connection proxy(
      Connection real, BiPredicate<Method, Object[]> fails, Throwable thrown) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, called, args) -> {
              if (fails.test(called, args)) {
                throw thrown;
              }
              return delegateConnectionCall(real, proxy, called, args);
            });
  }

  private static Object delegateConnectionCall(
      Connection real, Object proxy, Method called, Object[] args) throws Throwable {
    return switch (called.getName()) {
      case "toString" -> "intercepted connection";
      case "hashCode" -> System.identityHashCode(proxy);
      case "equals" -> proxy == args[0];
      default -> {
        try {
          yield called.invoke(real, args);
        } catch (InvocationTargetException error) {
          throw error.getCause();
        }
      }
    };
  }

  private Connection openTrackedConnection(
      String appName, AtomicInteger currentOpen, AtomicInteger peakOpen) throws SQLException {
    Connection real = openConnection(appName);
    int live = currentOpen.incrementAndGet();
    peakOpen.accumulateAndGet(live, Math::max);
    AtomicBoolean closed = new AtomicBoolean();
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, called, args) -> {
              if ("close".equals(called.getName())) {
                try {
                  return called.invoke(real, args);
                } catch (InvocationTargetException error) {
                  throw error.getCause();
                } finally {
                  if (closed.compareAndSet(false, true)) {
                    currentOpen.decrementAndGet();
                  }
                }
              }
              return delegateConnectionCall(real, proxy, called, args);
            });
  }

  private int countPostgresSessions(String appName) throws SQLException {
    try (Connection admin =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        PreparedStatement statement =
            admin.prepareStatement(
                "select count(*) from pg_stat_activity where application_name = ?")) {
      statement.setString(1, appName);
      try (ResultSet result = statement.executeQuery()) {
        assertTrue(result.next());
        return result.getInt(1);
      }
    }
  }

  private int terminatePostgresSessions(String appName) throws SQLException {
    try (Connection admin =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        PreparedStatement statement =
            admin.prepareStatement(
                "select count(*) from ("
                    + "select pg_terminate_backend(pid) from pg_stat_activity "
                    + "where application_name = ? and pid <> pg_backend_pid()"
                    + ") terminated")) {
      statement.setString(1, appName);
      try (ResultSet result = statement.executeQuery()) {
        assertTrue(result.next());
        return result.getInt(1);
      }
    }
  }

  private void assertPostgresSessionsDrainToZero(String appName) throws Exception {
    waitUntilCondition(
        () -> {
          try {
            return countPostgresSessions(appName) == 0;
          } catch (SQLException error) {
            throw new IllegalStateException(error);
          }
        },
        Duration.ofSeconds(3));
    assertEquals(0, countPostgresSessions(appName), "PG sessions for " + appName + " must drain");
  }

  private static void waitUntilCondition(BooleanSupplier condition, Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (!condition.getAsBoolean() && deadline - System.nanoTime() > 0L) {
      Thread.sleep(15);
    }
  }

  private void assertAllSessionsClosed() {
    assertTrue(
        opened.stream().allMatch(StorageUploadOperationLockTest::isClosed), opened::toString);
  }

  private static boolean isClosed(Connection connection) {
    try {
      return connection.isClosed();
    } catch (SQLException error) {
      return false;
    }
  }

  private Connection openConnection() throws SQLException {
    return openConnection(null);
  }

  private Connection openConnection(String applicationName) throws SQLException {
    Properties props = new Properties();
    props.setProperty("user", POSTGRES.getUsername());
    props.setProperty("password", POSTGRES.getPassword());
    if (applicationName != null) {
      props.setProperty("ApplicationName", applicationName);
    }
    Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), props);
    opened.add(connection);
    return connection;
  }
}
