package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** {@link HarnessRuntimeLifecycle} 的 dispatcher 启停、单一停机 deadline、失败回滚与 workers 开关语义。 */
class HarnessRuntimeLifecycleTest {

  private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration LEASE_DURATION = Duration.ofSeconds(30);
  private final DriverRegistry drivers = mock(DriverRegistry.class);
  private final ShellJobProcessor shellJobs = mock(ShellJobProcessor.class);

  private HarnessRuntimeLifecycle defaultLifecycle(
      boolean workersEnabled,
      HarnessWorkDispatcher dispatcher,
      LocalExecutionLifecycle executionLifecycle,
      ToolProcessor toolProcessor,
      ObjectProvider<EnvironmentDaemonServer> daemonServerProvider,
      Duration drainTimeout) {
    return new HarnessRuntimeLifecycle(
        workersEnabled,
        dispatcher,
        executionLifecycle,
        drivers,
        toolProcessor,
        shellJobs,
        daemonServerProvider,
        drainTimeout,
        () -> LEASE_DURATION);
  }

  @Test
  void startsAndStopsDispatcher() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);

    lifecycle.start();
    lifecycle.stop();

    verify(executionLifecycle).start();
    verify(dispatcher).start();
    verify(dispatcher).stop();
    verify(drivers).handoverWork();
    verify(shellJobs).close();
    verify(executionLifecycle, times(2)).awaitDrain(any());
    verify(executionLifecycle).close();
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void startFailureStopsDispatcherAndRethrows() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    doThrow(new IllegalStateException("dispatcher failed to start")).when(dispatcher).start();
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);

    assertThrows(IllegalStateException.class, lifecycle::start);

    verify(executionLifecycle).start();
    verify(dispatcher).start();
    verify(dispatcher).stop();
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void startRollbackWithStopFailuresPreservesFirstExceptionAndRetryIsNotSkipped() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    IllegalStateException startFailure = new IllegalStateException("dispatcher failed to start");
    doThrow(startFailure).when(dispatcher).start();
    doThrow(new IllegalStateException("dispatcher stop failed")).when(dispatcher).stop();
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);

    IllegalStateException thrown = assertThrows(IllegalStateException.class, lifecycle::start);
    assertSame(startFailure, thrown);
    verify(dispatcher).stop();
    assertEquals(1, thrown.getSuppressed().length);
    assertEquals("dispatcher stop failed", thrown.getSuppressed()[0].getMessage());
    assertFalse(lifecycle.isRunning());

    doNothing().when(dispatcher).start();
    lifecycle.start();
    verify(dispatcher, times(2)).start();
    verify(executionLifecycle, times(1)).start();
    assertTrue(lifecycle.isRunning());
  }

  @Test
  void stopFailureKeepsRunningSoCleanupCanBeRetried() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    doThrow(new IllegalStateException("dispatcher stop failed"))
        .doNothing()
        .when(dispatcher)
        .stop();
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);

    lifecycle.start();
    IllegalStateException thrown = assertThrows(IllegalStateException.class, lifecycle::stop);

    assertEquals("dispatcher stop failed", thrown.getMessage());
    verify(dispatcher).stop();
    assertTrue(lifecycle.isRunning());
    verify(executionLifecycle, never()).awaitDrain(any());

    lifecycle.stop();
    verify(dispatcher, times(2)).stop();
    verify(executionLifecycle, times(2)).awaitDrain(any());
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void stopCallbackRunsEvenWhenStopFailsAndKeepsRunning() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    doThrow(new IllegalStateException("dispatcher stop failed")).when(dispatcher).stop();
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);
    AtomicBoolean callbackRan = new AtomicBoolean();

    lifecycle.start();
    assertThrows(IllegalStateException.class, () -> lifecycle.stop(() -> callbackRan.set(true)));

    assertTrue(callbackRan.get(), "callback 必须无条件执行");
    assertTrue(lifecycle.isRunning(), "停止未确认时必须保持 running");
  }

  @Test
  void workersDisabledRecoversJournalWithoutStartingDispatcher() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            false,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);

    lifecycle.start();

    verify(executionLifecycle).start();
    verifyNoInteractions(dispatcher);
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void repeatedStartAndStopAreIdempotent() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);

    lifecycle.start();
    lifecycle.start();
    lifecycle.stop();
    lifecycle.stop();

    verify(executionLifecycle, times(1)).start();
    verify(dispatcher, times(1)).start();
    verify(dispatcher, times(1)).stop();
    verify(executionLifecycle, times(1)).close();
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void stopCallbackRunsEvenWhenAlreadyStopped() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);
    AtomicBoolean callbackRan = new AtomicBoolean();

    lifecycle.stop(() -> callbackRan.set(true));

    assertTrue(callbackRan.get());
    verifyNoInteractions(dispatcher);
    verifyNoInteractions(executionLifecycle);
  }

  @Test
  void normalShutdownSequenceOrchestratesAllSteps() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    ToolProcessor toolProcessor = mock(ToolProcessor.class);
    ObjectProvider<EnvironmentDaemonServer> daemonServerProvider =
        provider(mock(EnvironmentDaemonServer.class));
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            toolProcessor,
            daemonServerProvider,
            DRAIN_TIMEOUT);

    lifecycle.start();
    lifecycle.stop();

    InOrder inOrder =
        inOrder(
            dispatcher,
            executionLifecycle,
            drivers,
            daemonServerProvider,
            shellJobs,
            toolProcessor);
    inOrder.verify(dispatcher).stop();
    inOrder.verify(executionLifecycle).awaitDrain(DRAIN_TIMEOUT);
    inOrder.verify(drivers).handoverWork();
    inOrder.verify(daemonServerProvider).ifAvailable(any());
    inOrder.verify(shellJobs).close();
    inOrder.verify(toolProcessor).drain(any());
    inOrder.verify(executionLifecycle).awaitDrain(any());
    inOrder.verify(executionLifecycle).close();
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void blockingHandoverStaysBoundedAndStillClosesPhysicalLifecycle() throws Exception {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    ToolProcessor toolProcessor = mock(ToolProcessor.class);
    EnvironmentDaemonServer daemonServer = mock(EnvironmentDaemonServer.class);

    CountDownLatch daemonEntered = new CountDownLatch(1);
    CountDownLatch daemonRelease = new CountDownLatch(1);
    CountDownLatch toolEntered = new CountDownLatch(1);
    CountDownLatch toolRelease = new CountDownLatch(1);
    AtomicReference<Thread> handoverThread = new AtomicReference<>();
    doAnswer(
            invocation -> {
              handoverThread.compareAndSet(null, Thread.currentThread());
              daemonEntered.countDown();
              awaitIgnoringInterrupt(daemonRelease);
              return null;
            })
        .when(daemonServer)
        .drain();
    doAnswer(
            invocation -> {
              handoverThread.compareAndSet(null, Thread.currentThread());
              toolEntered.countDown();
              awaitIgnoringInterrupt(toolRelease);
              return null;
            })
        .when(toolProcessor)
        .drain(any());

    HarnessRuntimeLifecycle lifecycle =
        new HarnessRuntimeLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            drivers,
            toolProcessor,
            shellJobs,
            provider(daemonServer),
            Duration.ZERO,
            () -> Duration.ofMillis(200));
    lifecycle.start();

    Thread handover = null;
    try {
      long startedAt = System.nanoTime();
      assertTimeoutPreemptively(
          Duration.ofSeconds(2),
          () -> {
            lifecycle.stop();
          });
      Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);
      assertTrue(
          elapsed.compareTo(Duration.ofSeconds(2)) < 0,
          "stop must return without waiting for a blocking handover: " + elapsed);
      assertTrue(daemonEntered.await(5, TimeUnit.SECONDS), "daemon drain must start");
      assertEquals(1, toolEntered.getCount(), "daemon drain must still be blocking tool handover");
      verify(executionLifecycle, times(2)).awaitDrain(any());
      verify(executionLifecycle).close();

      daemonRelease.countDown();
      assertTrue(
          toolEntered.await(5, TimeUnit.SECONDS), "tool handover must start after daemon drain");
    } finally {
      daemonRelease.countDown();
      toolRelease.countDown();
      handover = handoverThread.get();
      if (handover != null) {
        handover.join(5_000);
      }
    }

    assertNotNull(handover, "handover must execute on its own thread");
    assertFalse(handover.isAlive(), "handover must finish after the test releases it");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 3})
  void localFailureNeverSkipsClosingThePhysicalLifecycle(int failingStage) {
    // 两次等待与 close 的任何本地故障都须上报，且不能绕过目录锁保留的 close。
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle physical = mock(LocalExecutionLifecycle.class);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true, dispatcher, physical, mock(ToolProcessor.class), provider(null), Duration.ZERO);
    IllegalStateException failure = new IllegalStateException("local lifecycle failure");
    switch (failingStage) {
      case 1 -> when(physical.awaitDrain(any())).thenThrow(failure);
      case 2 -> when(physical.awaitDrain(any())).thenReturn(null).thenThrow(failure);
      case 3 -> doThrow(failure).when(physical).close();
      default -> throw new AssertionError(failingStage);
    }
    lifecycle.start();

    assertSame(failure, assertThrows(IllegalStateException.class, lifecycle::stop));
    verify(physical, times(2)).awaitDrain(any());
    verify(physical).close();
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void handoverFailureIsReportedAfterPhysicalLifecycleClose() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    ToolProcessor toolProcessor = mock(ToolProcessor.class);
    EnvironmentDaemonServer daemonServer = mock(EnvironmentDaemonServer.class);
    IllegalStateException handoverFailure = new IllegalStateException("daemon drain failed");
    doThrow(handoverFailure).when(daemonServer).drain();
    HarnessRuntimeLifecycle lifecycle =
        new HarnessRuntimeLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            drivers,
            toolProcessor,
            shellJobs,
            provider(daemonServer),
            DRAIN_TIMEOUT,
            () -> LEASE_DURATION);

    lifecycle.start();

    assertSame(handoverFailure, assertThrows(IllegalStateException.class, lifecycle::stop));
    verify(executionLifecycle).close();
    verify(toolProcessor, never()).drain(any());
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void singleDeadlineCapsRemainingBudgetToTotal() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    ToolProcessor toolProcessor = mock(ToolProcessor.class);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true, dispatcher, executionLifecycle, toolProcessor, provider(null), DRAIN_TIMEOUT);

    lifecycle.start();
    lifecycle.stop();

    ArgumentCaptor<Duration> lifecycleBudgets = ArgumentCaptor.forClass(Duration.class);
    verify(executionLifecycle, times(2)).awaitDrain(lifecycleBudgets.capture());
    assertEquals(DRAIN_TIMEOUT, lifecycleBudgets.getAllValues().getFirst());

    Duration totalBudget = DRAIN_TIMEOUT.plus(LEASE_DURATION);
    Duration remainingBudget = lifecycleBudgets.getValue();
    assertTrue(
        remainingBudget.compareTo(totalBudget) <= 0,
        "remaining lifecycle drain must stay inside the total budget: " + remainingBudget);

    ArgumentCaptor<Duration> toolBudget = ArgumentCaptor.forClass(Duration.class);
    verify(toolProcessor).drain(toolBudget.capture());
    assertTrue(
        toolBudget.getValue().compareTo(totalBudget) <= 0,
        "tool handover must stay inside the same total budget: " + toolBudget.getValue());
  }

  @Test
  void unconfiguredEnvironmentDaemonServerSkipsServerDrain() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    ToolProcessor toolProcessor = mock(ToolProcessor.class);
    ObjectProvider<EnvironmentDaemonServer> daemonServerProvider = provider(null);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            toolProcessor,
            daemonServerProvider,
            DRAIN_TIMEOUT);

    lifecycle.start();
    lifecycle.stop();

    verify(dispatcher).stop();
    verify(toolProcessor).drain(any());
    verify(daemonServerProvider).ifAvailable(any());
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void drainTimeoutZeroDoesNotWaitAndStillUsesOneTotalBudget() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    ToolProcessor toolProcessor = mock(ToolProcessor.class);
    ObjectProvider<EnvironmentDaemonServer> daemonServerProvider = provider(null);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            toolProcessor,
            daemonServerProvider,
            Duration.ZERO);

    lifecycle.start();
    lifecycle.stop();

    verify(dispatcher).stop();
    ArgumentCaptor<Duration> lifecycleBudgets = ArgumentCaptor.forClass(Duration.class);
    verify(executionLifecycle, times(2)).awaitDrain(lifecycleBudgets.capture());
    assertEquals(Duration.ZERO, lifecycleBudgets.getAllValues().getFirst());
    assertTrue(lifecycleBudgets.getValue().compareTo(LEASE_DURATION) <= 0);
    verify(toolProcessor).drain(any());
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void negativeDrainTimeoutAndCurrentLeaseDurationThrow() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    LocalExecutionLifecycle executionLifecycle = mock(LocalExecutionLifecycle.class);
    ToolProcessor toolProcessor = mock(ToolProcessor.class);
    ObjectProvider<EnvironmentDaemonServer> daemonServerProvider = provider(null);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new HarnessRuntimeLifecycle(
                true,
                dispatcher,
                executionLifecycle,
                drivers,
                toolProcessor,
                shellJobs,
                daemonServerProvider,
                Duration.ofSeconds(-1),
                () -> LEASE_DURATION));
    HarnessRuntimeLifecycle lifecycle =
        new HarnessRuntimeLifecycle(
            true,
            dispatcher,
            executionLifecycle,
            drivers,
            toolProcessor,
            shellJobs,
            daemonServerProvider,
            DRAIN_TIMEOUT,
            () -> Duration.ofSeconds(-1));
    lifecycle.start();
    assertThrows(IllegalArgumentException.class, lifecycle::stop);
  }

  /** 内核在应用任务调度之前启动、之后停止。 */
  @Test
  void lifecyclePhaseIsBelowApplicationDispatchers() {
    HarnessWorkDispatcher dispatcher = mock(HarnessWorkDispatcher.class);
    HarnessRuntimeLifecycle lifecycle =
        defaultLifecycle(
            true,
            dispatcher,
            mock(LocalExecutionLifecycle.class),
            mock(ToolProcessor.class),
            provider(null),
            DRAIN_TIMEOUT);
    assertEquals(Integer.MAX_VALUE - 1, lifecycle.getPhase());
  }

  @SuppressWarnings("unchecked")
  private static ObjectProvider<EnvironmentDaemonServer> provider(EnvironmentDaemonServer server) {
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    doAnswer(
            invocation -> {
              Consumer<EnvironmentDaemonServer> consumer = invocation.getArgument(0);
              if (server != null) {
                consumer.accept(server);
              }
              return null;
            })
        .when(provider)
        .ifAvailable(any());
    return provider;
  }

  /** 模拟忽略中断的阻塞 JDBC 移交；只有测试显式 release 才继续。 */
  private static void awaitIgnoringInterrupt(CountDownLatch latch) {
    while (true) {
      try {
        latch.await();
        return;
      } catch (InterruptedException ignored) {
        // 故意保留阻塞，验证 stop 不依赖后台移交响应中断。
      }
    }
  }
}
