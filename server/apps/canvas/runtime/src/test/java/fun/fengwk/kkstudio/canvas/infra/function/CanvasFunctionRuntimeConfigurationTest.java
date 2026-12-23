package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.context.ContextSnapshotFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.ClaimedRun;
import fun.fengwk.kkstudio.work.BoundedWorkDispatcher;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Canvas Function 调度配置的 claim、worker 执行与 ownership-fenced 归还。
 *
 * <p>共享调度骨架的合并 wake、容量与 stop 契约由 work 模块覆盖；这里只验证配置回调保持 Canvas 专有语义。
 */
class CanvasFunctionRuntimeConfigurationTest {

  private static final Instant NOW = Instant.parse("2026-02-03T04:05:06.123Z");

  private final ExecutorService drain = Executors.newSingleThreadExecutor();
  private final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
  private final ScheduledExecutorService poll = Executors.newSingleThreadScheduledExecutor();

  @AfterEach
  void tearDown() {
    drain.shutdownNow();
    workerExecutor.shutdownNow();
    poll.shutdownNow();
  }

  /** 心跳调度器独立创建时也使用配置前缀拒绝无效并发数。 */
  @Test
  void heartbeatSchedulerValidatesConcurrencyIndependently() {
    CanvasFunctionRuntimeConfiguration configuration = new CanvasFunctionRuntimeConfiguration();
    CanvasFunctionRuntimeProperties properties = new CanvasFunctionRuntimeProperties();
    properties.setWorkerConcurrency(0);
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> configuration.canvasFunctionHeartbeatScheduler(properties));
    assertEquals(
        "kk-studio.canvas.function.runtime.worker-concurrency must be at least 1",
        error.getMessage());

    properties.setWorkerConcurrency(3);
    ScheduledExecutorService scheduler = configuration.canvasFunctionHeartbeatScheduler(properties);
    try {
      assertEquals(3, ((ScheduledThreadPoolExecutor) scheduler).getCorePoolSize());
    } finally {
      scheduler.shutdownNow();
    }
  }

  /** 部署拓扑与时间边界在创建 executor/dispatcher 时拒绝非法值。 */
  @Test
  void rejectsInvalidDeploymentSettings() {
    CanvasFunctionRuntimeProperties properties = properties(1_000);
    properties.setWorkerConcurrency(0);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CanvasFunctionRuntimeConfiguration()
                .canvasFunctionWorkerExecutor(
                    properties, ContextSnapshotFactory.builder().build()));

    properties.setWorkerConcurrency(1);
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    properties.setMaxDispatchTasks(2);
    assertThrows(
        IllegalArgumentException.class,
        () -> dispatcher(store, worker, workerExecutor, properties));
    properties.setMaxDispatchTasks(0);
    assertThrows(
        IllegalArgumentException.class,
        () -> dispatcher(store, worker, workerExecutor, properties));
    properties.setMaxDispatchTasks(1);
    properties.setLeaseDurationMillis(0);
    assertThrows(
        IllegalArgumentException.class,
        () -> dispatcher(store, worker, workerExecutor, properties));
    properties.setLeaseDurationMillis(30_000);
    properties.setHeartbeatIntervalMillis(0);
    assertThrows(
        IllegalArgumentException.class,
        () -> dispatcher(store, worker, workerExecutor, properties));
    properties.setHeartbeatIntervalMillis(30_000);
    assertThrows(
        IllegalArgumentException.class,
        () -> dispatcher(store, worker, workerExecutor, properties));
    properties.setHeartbeatIntervalMillis(10_000);
    properties.setRejectionDelayMillis(0);
    assertThrows(
        IllegalArgumentException.class,
        () -> dispatcher(store, worker, workerExecutor, properties));
    properties.setRejectionDelayMillis(1_000);
    properties.setPollIntervalMillis(0);
    assertThrows(
        IllegalArgumentException.class,
        () -> dispatcher(store, worker, workerExecutor, properties));
  }

  /** start 必须立即 wake；worker 占满唯一容量时不能继续 claim，释放后由 worker finally 再 wake。 */
  @Test
  void startupWakeAndCapacityPreventOverClaim() throws Exception {
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    ClaimedRun first = claim("first");
    ClaimedRun second = claim("second");
    when(store.claimNext(any(), any(UUID.class)))
        .thenReturn(Optional.of(first), Optional.of(second), Optional.empty());
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(
            ignored -> {
              entered.countDown();
              release.await();
              return null;
            })
        .when(worker)
        .run(first);
    BoundedWorkDispatcher<ClaimedRun> dispatcher =
        dispatcher(store, worker, workerExecutor, properties(1_000));

    dispatcher.start();
    assertTrue(entered.await(5, TimeUnit.SECONDS));
    verify(worker, never()).run(second);
    release.countDown();
    await(
        () -> {
          verify(worker).run(second);
          return true;
        });
    dispatcher.stop();
  }

  /**
   * worker 抛出的 Error 必须原样传播（不能被 dispatcher 吞掉或转成业务终态），且 dispatch permit 一定归还： maxDispatchTasks=1
   * 时，只有 permit 归还后 drain 才可能 claim 并派遣下一个 run。
   */
  @Test
  void workerErrorPropagatesAndStillReleasesTheDispatchPermit() throws Exception {
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    ClaimedRun first = claim("fatal");
    ClaimedRun second = claim("after-fatal");
    when(store.claimNext(any(), any(UUID.class)))
        .thenReturn(Optional.of(first), Optional.of(second), Optional.empty());
    OutOfMemoryError fatal = new OutOfMemoryError("simulated fatal error");
    doThrow(fatal).when(worker).run(first);
    CountDownLatch secondDispatched = new CountDownLatch(1);
    doAnswer(
            ignored -> {
              secondDispatched.countDown();
              return null;
            })
        .when(worker)
        .run(second);
    // 内联执行 worker 任务并把逃逸的 Throwable 记下来：Error 只可能在 executor 边界被观察到。
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    Executor workers =
        task -> {
          try {
            task.run();
          } catch (Throwable thrown) {
            escaped.set(thrown);
          }
        };
    BoundedWorkDispatcher<ClaimedRun> dispatcher =
        dispatcher(store, worker, workers, properties(1_000));

    dispatcher.start();
    assertTrue(secondDispatched.await(5, TimeUnit.SECONDS));
    assertSame(fatal, escaped.get());
    verify(worker).run(first);
    dispatcher.stop();
  }

  /**
   * worker executor 在「接收 task 之前」同步抛 Error（例如池内部故障）时必须归还 claim 并释放 permit：共享调度骨架把这种 接收前失败与接收后
   * worker 失败区分开。maxDispatchTasks=1 时，只有 permit 释放后 drain 才可能再 claim 并派遣下一个 run，因此 second
   * 被派遣即可观察归还与放行。
   */
  @Test
  void workerExecutorErrorBeforeAcceptReturnsTheClaimAndReleasesThePermit() throws Exception {
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    ClaimedRun first = claim("executor-rejected");
    ClaimedRun second = claim("after-executor-error");
    when(store.claimNext(any(), any(UUID.class)))
        .thenReturn(Optional.of(first), Optional.of(second), Optional.empty());
    AssertionError fatal = new AssertionError("worker executor failed before accepting the task");
    AtomicBoolean rejectFirst = new AtomicBoolean(true);
    Executor workers =
        task -> {
          if (rejectFirst.compareAndSet(true, false)) {
            throw fatal;
          }
          task.run();
        };
    // 内联 drain：接收前 Error 直接在 start() 调用栈上被观察到。
    BoundedWorkDispatcher<ClaimedRun> dispatcher =
        dispatcher(store, worker, Runnable::run, workers, properties(1_000));

    assertSame(fatal, assertThrows(AssertionError.class, dispatcher::start));
    // claim 被 ownership-fenced 归还，且 permit 未泄漏。
    verify(store).reschedule(eq(first), any());
    dispatcher.wake();
    await(
        () -> {
          verify(worker).run(second);
          return true;
        });
    dispatcher.stop();
  }

  /** worker executor 同步拒绝时必须归还 claim，且本次 drain 不再 claim-reject 热循环。 */
  @Test
  void rejectionReschedulesTheClaimAndStopsTheDrain() throws Exception {
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    ClaimedRun claim = claim("rejected");
    when(store.claimNext(any(), any(UUID.class))).thenReturn(Optional.of(claim));
    Executor rejecting =
        task -> {
          throw new RejectedExecutionException("full");
        };
    BoundedWorkDispatcher<ClaimedRun> dispatcher =
        dispatcher(store, worker, rejecting, properties(1_000));

    dispatcher.start();
    await(
        () -> {
          verify(store).reschedule(any(), any());
          return true;
        });
    verify(store).claimNext(any(), any(UUID.class));
    dispatcher.stop();
  }

  /** 没有 NOTIFY 时 fixed-delay poll 仍必须重新 drain 新出现的 READY 行。 */
  @Test
  void periodicPollRecoversLostNotification() throws Exception {
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    ClaimedRun delayed = claim("poll");
    when(store.claimNext(any(), any(UUID.class)))
        .thenReturn(Optional.empty(), Optional.of(delayed), Optional.empty());
    BoundedWorkDispatcher<ClaimedRun> dispatcher =
        dispatcher(store, worker, workerExecutor, properties(20));

    dispatcher.start();
    await(
        () -> {
          verify(worker).run(delayed);
          return true;
        });
    dispatcher.stop();
    assertFalse(dispatcher.isRunning());
    verify(store, atLeastOnce()).claimNext(any(), any(UUID.class));
  }

  /** 调度器在 start 前与 stop 后都不触库，且 stop 后禁止重启。 */
  @Test
  void stoppedDispatcherDoesNotClaim() {
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    when(store.claimNext(any(), any(UUID.class))).thenReturn(Optional.empty());
    BoundedWorkDispatcher<ClaimedRun> dispatcher =
        dispatcher(store, worker, workerExecutor, properties(1_000));

    dispatcher.wake();
    verify(store, never()).claimNext(any(), any(UUID.class));
    dispatcher.start();
    dispatcher.stop();
    dispatcher.wake();
    dispatcher.close();

    assertThrows(IllegalStateException.class, dispatcher::start);
  }

  /** drain executor 拒绝与 store 扫描异常都只放弃本次 drain，后续 wake 仍可恢复。 */
  @Test
  void drainFailuresReleaseTheSingleDrainGate() throws Exception {
    CanvasFunctionWorkStore store = mock(CanvasFunctionWorkStore.class);
    CanvasFunctionWorker worker = mock(CanvasFunctionWorker.class);
    Executor rejectingDrain =
        task -> {
          throw new RejectedExecutionException("drain full");
        };
    BoundedWorkDispatcher<ClaimedRun> rejected =
        dispatcher(store, worker, rejectingDrain, workerExecutor, properties(1_000));
    rejected.start();
    rejected.wake();
    verify(store, never()).claimNext(any(), any(UUID.class));
    rejected.stop();

    when(store.claimNext(any(), any(UUID.class)))
        .thenThrow(new IllegalStateException("database unavailable"))
        .thenReturn(Optional.empty());
    BoundedWorkDispatcher<ClaimedRun> retryable =
        dispatcher(store, worker, workerExecutor, properties(1_000));
    retryable.start();
    await(
        () -> {
          verify(store, atLeastOnce()).claimNext(any(), any(UUID.class));
          return true;
        });
    retryable.wake();
    retryable.stop();
  }

  private BoundedWorkDispatcher<ClaimedRun> dispatcher(
      CanvasFunctionWorkStore store,
      CanvasFunctionWorker worker,
      Executor workers,
      CanvasFunctionRuntimeProperties properties) {
    return dispatcher(store, worker, drain, workers, properties);
  }

  private BoundedWorkDispatcher<ClaimedRun> dispatcher(
      CanvasFunctionWorkStore store,
      CanvasFunctionWorker worker,
      Executor drainExecutor,
      Executor workers,
      CanvasFunctionRuntimeProperties properties) {
    return new CanvasFunctionRuntimeConfiguration()
        .canvasFunctionDispatcher(store, properties, drainExecutor, workers, poll, worker);
  }

  private static CanvasFunctionRuntimeProperties properties(long pollMillis) {
    CanvasFunctionRuntimeProperties properties = new CanvasFunctionRuntimeProperties();
    properties.setWorkerConcurrency(1);
    properties.setMaxDispatchTasks(1);
    properties.setPollIntervalMillis(pollMillis);
    return properties;
  }

  private static ClaimedRun claim(String seed) {
    UUID nodeId = UUID.nameUUIDFromBytes(("node-" + seed).getBytes(StandardCharsets.UTF_8));
    UUID requestId = UUID.nameUUIDFromBytes(("request-" + seed).getBytes(StandardCharsets.UTF_8));
    CanvasFunctionRun run =
        new CanvasFunctionRun(
            nodeId,
            requestId,
            UUID.randomUUID(),
            0,
            CanvasFunctionRunStatus.RUNNING,
            1,
            "QUEUED",
            "{\"stage\":\"QUEUED\"}",
            null,
            NOW,
            NOW);
    return new ClaimedRun(
        run, new WorkClaim(run.nodeId(), 1L, UUID.randomUUID(), Instant.EPOCH.plusSeconds(30)));
  }

  private static void await(Check check) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    AssertionError last = null;
    while (System.nanoTime() < deadline) {
      try {
        if (check.done()) {
          return;
        }
      } catch (AssertionError error) {
        last = error;
      }
      Thread.sleep(5);
    }
    if (last != null) {
      throw last;
    }
    throw new AssertionError("condition not met");
  }

  @FunctionalInterface
  private interface Check {
    boolean done();
  }
}
