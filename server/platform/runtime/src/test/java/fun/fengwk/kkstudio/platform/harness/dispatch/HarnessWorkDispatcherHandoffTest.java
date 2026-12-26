package fun.fengwk.kkstudio.platform.harness.dispatch;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.LEASE;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.NOW;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.awaitTrue;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.clock;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.config;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.newStore;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.seedModel;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.seedThread;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.seedTool;
import static fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.work;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicyTestFixture;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessorConfig;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelStreamConfig;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.ModelSeed;
import fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.MutableClock;
import fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.RecordingScheduler;
import fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.ThreadSeed;
import fun.fengwk.kkstudio.platform.harness.dispatch.DispatcherTestSupport.ToolSeed;
import fun.fengwk.kkstudio.platform.harness.store.ExecutionExitTestSupport;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** handoff 语义：按类型路由、claim 字段、Processor 失败语义与真实 Processor wiring。 */
class HarnessWorkDispatcherHandoffTest {

  private final List<ExecutorService> ownedExecutors = new ArrayList<>();

  @AfterEach
  void tearDown() {
    for (ExecutorService executor : ownedExecutors) {
      executor.shutdownNow();
    }
  }

  private ExecutorService singleThread() {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    ownedExecutors.add(executor);
    return executor;
  }

  private HarnessWorkDispatcher newDispatcher(
      HarnessStore store,
      Clock clock,
      Executor drain,
      Executor worker,
      ScheduledExecutorService poll,
      int maxDispatchTasks,
      Consumer<ClaimedWork> threadHandler,
      Consumer<ClaimedWork> modelHandler,
      Consumer<ClaimedWork> toolHandler) {
    if (store instanceof InMemoryHarnessStore memory) {
      memory.setClock(clock);
    }
    Map<WorkTargetType, Consumer<ClaimedWork>> handlers = new LinkedHashMap<>();
    if (threadHandler != null) {
      handlers.put(WorkTargetType.THREAD, threadHandler);
    }
    if (modelHandler != null) {
      handlers.put(BuiltinWorkType.MODEL, modelHandler);
    }
    if (toolHandler != null) {
      handlers.put(WorkTargetType.TOOL, toolHandler);
    }
    return new HarnessWorkDispatcher(
        UUID.randomUUID(), store, config(maxDispatchTasks), drain, worker, poll, handlers);
  }

  @Test
  void routesClaimsToTheMatchingTypeConsumer() {
    InMemoryHarnessStore store = newStore();
    ThreadSeed threadSeed = seedThread(store);
    ModelSeed modelSeed = seedModel(store);
    ToolSeed toolSeed = seedTool(store);
    CopyOnWriteArrayList<ClaimedWork> threadClaims = new CopyOnWriteArrayList<>();
    CopyOnWriteArrayList<ClaimedWork> modelClaims = new CopyOnWriteArrayList<>();
    CopyOnWriteArrayList<ClaimedWork> toolClaims = new CopyOnWriteArrayList<>();
    HarnessWorkDispatcher dispatcher =
        newDispatcher(
            store,
            clock(),
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            3,
            threadClaims::add,
            modelClaims::add,
            toolClaims::add);

    dispatcher.start();
    awaitTrue(() -> threadClaims.size() == 1 && modelClaims.size() == 1 && toolClaims.size() == 1);
    assertEquals(
        new WorkTarget(WorkTargetType.THREAD, threadSeed.threadId()), threadClaims.get(0).target());
    assertEquals(
        new WorkTarget(BuiltinWorkType.MODEL, modelSeed.modelInvocationId()),
        modelClaims.get(0).target());
    assertEquals(
        new WorkTarget(WorkTargetType.TOOL, toolSeed.toolInvocationId()),
        toolClaims.get(0).target());
  }

  @Test
  void claimsUsePerTypeLeasesFreshTokensAndWholeMillisecondTime() {
    InMemoryHarnessStore store = newStore();
    seedThread(store);
    seedModel(store);
    seedTool(store);
    CopyOnWriteArrayList<ClaimedWork> claims = new CopyOnWriteArrayList<>();
    HarnessWorkDispatcher dispatcher =
        newDispatcher(
            store,
            clock(),
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            3,
            claims::add,
            claims::add,
            claims::add);

    dispatcher.start();
    awaitTrue(() -> claims.size() == 3);
    for (ClaimedWork claim : claims) {
      assertEquals(NOW.plus(LEASE), claim.leaseUntil());
      assertNotNull(claim.leaseToken());
    }

    // 同一目标再次 claim 必须拿到新 token。
    ClaimedWork firstThreadClaim = claims.get(0);
    store.transaction(
        tx -> {
          tx.work().reschedule(firstThreadClaim, Duration.ZERO);
          return null;
        });
    dispatcher.wake();
    awaitTrue(() -> claims.size() == 4);
    ClaimedWork secondThreadClaim = claims.get(3);
    assertEquals(WorkTargetType.THREAD, secondThreadClaim.target().type());
    assertNotEquals(firstThreadClaim.leaseToken(), secondThreadClaim.leaseToken());
  }

  @Test
  void onlyClaimsAndDispatchesRegisteredWorkTargetTypesInCanonicalOrder() {
    InMemoryHarnessStore store = newStore();
    seedThread(store);
    seedModel(store);
    ToolSeed toolSeed = seedTool(store);

    CopyOnWriteArrayList<ClaimedWork> claims = new CopyOnWriteArrayList<>();
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config(4),
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            Map.of(
                BuiltinWorkType.MODEL, claims::add,
                WorkTargetType.THREAD, claims::add));

    dispatcher.start();
    awaitTrue(() -> claims.size() == 2);
    // 轮转顺序严格按类型 rank：THREAD 优先于 MODEL，即便注册 Map 的插入顺序相反
    assertEquals(WorkTargetType.THREAD, claims.get(0).target().type());
    assertEquals(BuiltinWorkType.MODEL, claims.get(1).target().type());

    // 未注册的 TOOL 绝不能被 claim
    Work toolWork = work(store, new WorkTarget(WorkTargetType.TOOL, toolSeed.toolInvocationId()));
    assertEquals(null, toolWork.leaseToken());
    assertEquals(NOW, toolWork.availableAt());
  }

  @Test
  void subMillisecondClockIsRoundedToMilliseconds() {
    InMemoryHarnessStore store = newStore();
    ThreadSeed seed = seedThread(store);
    CopyOnWriteArrayList<ClaimedWork> claims = new CopyOnWriteArrayList<>();
    // 亚毫秒源时钟：事务时间必须截断到毫秒精度。
    Instant subMillisecondNow = NOW.plusNanos(123_456_789);
    HarnessWorkDispatcher dispatcher =
        newDispatcher(
            store,
            Clock.fixed(subMillisecondNow, ZoneOffset.UTC),
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            1,
            claims::add,
            claims::add,
            claims::add);

    dispatcher.start();
    awaitTrue(() -> claims.size() == 1);
    Instant truncatedNow = NOW.plusMillis(123);
    assertEquals(truncatedNow.plus(LEASE), claims.get(0).leaseUntil());
    assertEquals(0, claims.get(0).leaseUntil().getNano() % 1_000_000);
    assertEquals(seed.threadId(), claims.get(0).target().id());
  }

  @Test
  void normalProcessorReturnDoesNotTriggerAnyDispatcherDurableMutation() {
    InMemoryHarnessStore store = newStore();
    ThreadSeed threadSeed = seedThread(store);
    ModelSeed modelSeed = seedModel(store);
    CopyOnWriteArrayList<ClaimedWork> claims = new CopyOnWriteArrayList<>();
    HarnessWorkDispatcher dispatcher =
        newDispatcher(
            store,
            clock(),
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            1,
            claims::add,
            claims::add,
            claims::add);

    dispatcher.start();
    awaitTrue(() -> claims.size() >= 1);
    ClaimedWork claim = claims.get(0);
    Work work = work(store, new WorkTarget(WorkTargetType.THREAD, threadSeed.threadId()));
    // dispatcher 不 complete / reschedule / delete：lease 原样保留。
    assertEquals(claim.leaseToken(), work.leaseToken());
    assertEquals(claim.leaseUntil(), work.leaseUntil());
    assertEquals(NOW, work.availableAt());
    assertEquals(1L, work.wakeVersion());

    // slot 释放后下一个 due 目标被 claim。
    awaitTrue(() -> claims.size() == 2);
    assertEquals(
        new WorkTarget(BuiltinWorkType.MODEL, modelSeed.modelInvocationId()),
        claims.get(1).target());
  }

  /**
   * Processor RuntimeException 语义：dispatcher 边界恰好记录一条 ERROR，消息含 target type/id、lease
   * token/deadline、claimed wake version、required environment 与 lease-expiry recovery
   * action，并保留原始异常与栈；同时不 complete / reschedule / delete（lease 原样保留），且本地 capacity 仍被释放。
   */
  @Test
  void runtimeExceptionFromTheProcessorKeepsTheLeaseButReleasesTheSlot() {
    InMemoryHarnessStore store = newStore();
    ThreadSeed threadSeed = seedThread(store);
    ModelSeed modelSeed = seedModel(store);
    CopyOnWriteArrayList<ClaimedWork> claims = new CopyOnWriteArrayList<>();
    AtomicReference<Throwable> processorFailure = new AtomicReference<>();
    Consumer<ClaimedWork> failingHandler =
        claim -> {
          claims.add(claim);
          // 异常在 processor 调用点创建：日志必须原样保留该对象的完整栈（含 handoff 帧）。
          IllegalStateException boom = new IllegalStateException("processor boom");
          processorFailure.set(boom);
          throw boom;
        };
    ListAppender<ILoggingEvent> logs = attachListAppender(HarnessWorkDispatcher.class);
    HarnessWorkDispatcher dispatcher =
        newDispatcher(
            store,
            clock(),
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            1,
            failingHandler,
            claims::add,
            claims::add);

    try {
      dispatcher.start();
      awaitTrue(() -> claims.size() >= 1);
      Work work = work(store, new WorkTarget(WorkTargetType.THREAD, threadSeed.threadId()));
      // 保留 lease 待过期恢复：不 complete / reschedule / delete。
      assertEquals(claims.get(0).leaseToken(), work.leaseToken());
      assertEquals(claims.get(0).leaseUntil(), work.leaseUntil());
      assertEquals(NOW, work.availableAt());

      // 本地 capacity 已释放：下一个 due 目标仍可被 claim（该 claim 晚于失败 handoff 的 ERROR）。
      awaitTrue(() -> claims.size() == 2);
      assertEquals(
          new WorkTarget(BuiltinWorkType.MODEL, modelSeed.modelInvocationId()),
          claims.get(1).target());
    } finally {
      detachListAppender(HarnessWorkDispatcher.class, logs);
    }

    // 恰好一条日志：dispatcher 边界不重复记录 Thread/Model/Tool 级别的失败日志。
    assertEquals(1, logs.list.size());
    ILoggingEvent event = logs.list.get(0);
    assertEquals(Level.ERROR, event.getLevel());
    ClaimedWork claim = claims.get(0);
    String message = event.getFormattedMessage();
    assertTrue(message.contains("target type=THREAD"), message);
    assertTrue(message.contains("id=" + threadSeed.threadId()), message);
    assertTrue(message.contains("leaseToken=" + claim.leaseToken()), message);
    assertTrue(message.contains("leaseUntil=" + claim.leaseUntil()), message);
    assertTrue(message.contains("claimedWakeVersion=" + claim.claimedWakeVersion()), message);
    assertTrue(message.contains("requiredEnvironmentId=null"), message);
    assertTrue(
        message.contains("its lease is left to expire so the work can be recovered"), message);

    // Throwable 必须作为最后一个参数传入：日志事件保留异常身份与完整栈，而不是只剩格式化消息。
    Throwable boom = processorFailure.get();
    assertSame(boom, ((ThrowableProxy) event.getThrowableProxy()).getThrowable());
    assertEquals(IllegalStateException.class.getName(), event.getThrowableProxy().getClassName());
    assertEquals("processor boom", event.getThrowableProxy().getMessage());
    StackTraceElementProxy[] frames = event.getThrowableProxy().getStackTraceElementProxyArray();
    // 完整栈：logback 未截断帧数，且保留异常创建处的 processor / dispatcher 边界帧。
    assertEquals(boom.getStackTrace().length, frames.length);
    assertTrue(
        Arrays.stream(frames)
            .anyMatch(frame -> "runHandoff".equals(frame.getStackTraceElement().getMethodName())),
        () -> "stack trace must retain the dispatcher frame: " + Arrays.toString(frames));
  }

  @Test
  void errorFromTheProcessorIsNotSwallowedButTheSlotIsStillReleased() {
    InMemoryHarnessStore store = newStore();
    seedThread(store);
    ModelSeed modelSeed = seedModel(store);
    AtomicReference<Throwable> uncaught = new AtomicReference<>();
    ExecutorService worker =
        Executors.newSingleThreadExecutor(
            runnable -> {
              Thread thread = new Thread(runnable);
              thread.setUncaughtExceptionHandler((t, error) -> uncaught.set(error));
              return thread;
            });
    ownedExecutors.add(worker);
    CopyOnWriteArrayList<ClaimedWork> claims = new CopyOnWriteArrayList<>();
    AssertionError boom = new AssertionError("processor boom");
    Consumer<ClaimedWork> failingHandler =
        claim -> {
          claims.add(claim);
          throw boom;
        };
    HarnessWorkDispatcher dispatcher =
        newDispatcher(
            store,
            clock(),
            singleThread(),
            worker,
            new RecordingScheduler(),
            1,
            failingHandler,
            claims::add,
            claims::add);

    dispatcher.start();
    awaitTrue(() -> uncaught.get() != null);
    assertSame(boom, uncaught.get());

    // finally 仍然执行：capacity 释放，下一个 due 目标可被 claim。
    awaitTrue(() -> claims.size() == 2);
    assertEquals(
        new WorkTarget(BuiltinWorkType.MODEL, modelSeed.modelInvocationId()),
        claims.get(1).target());
  }

  @Test
  void routesClaimsToTheRealProcessors() {
    InMemoryHarnessStore store = newStore();
    ThreadSeed threadSeed = seedThread(store);
    ModelSeed modelSeed = seedModel(store);
    ToolSeed toolSeed = seedTool(store);
    MutableClock clock = clock();
    FakeModelGateway modelGateway = new FakeModelGateway();
    FakeToolGateway toolGateway = new FakeToolGateway();
    RealtimeEventSink sink = event -> {};
    ProcessorLeaseConfig leaseConfig =
        new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(5));
    InvocationRetryPolicy noRetry =
        new InvocationRetryPolicy(
            0, InvocationRetryBackoffStrategy.FIXED, Duration.ofSeconds(1), Duration.ofSeconds(1));
    ScheduledExecutorService processorScheduler = Executors.newScheduledThreadPool(1);
    ownedExecutors.add(processorScheduler);
    ThreadProcessor threadProcessor =
        new ThreadProcessor(
            store,
            builtinRegistry(
                store,
                (threadId, rootSessionId, path, preparation, preparationJson) -> {
                  throw new AssertionError("resolver must not be called for a quiescent thread");
                }),
            new ThreadProcessorConfig(
                () -> Duration.ofSeconds(1), () -> new CompactionConfig(20_000)));
    ModelProcessor modelProcessor =
        new ModelProcessor(
            store,
            modelGateway,
            sink,
            new ModelProcessorConfig(
                ignoredTurn -> false,
                () -> leaseConfig,
                () -> noRetry,
                () -> Duration.ofSeconds(5),
                ModelStreamConfig.DEFAULT,
                null,
                providerName -> ModelHttpErrorPolicyTestFixture.DEFAULT),
            clock,
            processorScheduler,
            Runnable::run,
            Runnable::run,
            ExecutionExitTestSupport.lifecycle(store, clock));
    ToolProcessor toolProcessor =
        new ToolProcessor(
            store,
            toolGateway,
            sink,
            new ToolProcessorConfig(
                () -> leaseConfig,
                () -> noRetry,
                () -> Duration.ofSeconds(7),
                () -> Duration.ofSeconds(9),
                Duration.ofMinutes(10)),
            clock,
            processorScheduler,
            Runnable::run,
            ExecutionExitTestSupport.lifecycle(store, clock),
            ExecutionExitTestSupport.confirmer(store, clock),
            (sessionId, toolName, result) -> result,
            new DriverRegistry(new FakeAgentDriver("builtin")),
            (identity, request) -> Optional.empty());
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config(3),
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            Map.of(
                WorkTargetType.THREAD,
                threadProcessor::process,
                BuiltinWorkType.MODEL,
                modelProcessor::process,
                WorkTargetType.TOOL,
                toolProcessor::process));

    dispatcher.start();
    awaitTrue(
        () ->
            work(store, new WorkTarget(WorkTargetType.THREAD, threadSeed.threadId())) == null
                && modelGateway.started.size() == 1
                && toolGateway.preflightCalls.get() == 1
                && toolGateway.started.size() == 1);
    awaitTrue(
        () ->
            store
                        .transaction(
                            tx ->
                                builtin(store, tx)
                                    .findModelInvocation(modelSeed.modelInvocationId())
                                    .orElseThrow())
                        .status()
                    == ModelInvocationStatus.READY
                && store
                        .transaction(
                            tx -> tx.tools().find(toolSeed.toolInvocationId()).orElseThrow())
                        .status()
                    == ToolInvocationStatus.READY);

    // THREAD claim 由 ThreadProcessor 处理：quiescent 路径 completeWork 删除了行。
    // MODEL claim 由 ModelProcessor 处理：gateway 收到正确的 invocation id。
    assertEquals(modelSeed.modelInvocationId(), modelGateway.started.get(0));
    // TOOL claim 由 ToolProcessor 处理：gateway 收到正确的 invocation id。
    assertEquals(toolSeed.toolInvocationId(), toolGateway.started.get(0));
    // 两个 invocation 都被 Busy bounce 回 READY（未开始执行）。
    ModelInvocation model =
        store
            .transaction(
                tx -> builtin(store, tx).findModelInvocation(modelSeed.modelInvocationId()))
            .orElseThrow();
    assertEquals(ModelInvocationStatus.READY, model.status());
    ToolInvocation tool =
        store.transaction(tx -> tx.tools().find(toolSeed.toolInvocationId())).orElseThrow();
    assertEquals(ToolInvocationStatus.READY, tool.status());
    assertEquals(0, model.attempt());
    assertEquals(0, tool.attempt());
  }

  /**
   * 在途与等待态 claim 由真实 Model/Tool Processor 收敛：终态唤醒各自 THREAD，等待态只完成 Work；此测试在 THREAD handoff
   * 边界记录唤醒，历史物化与后续模型执行由恢复集成测试覆盖。
   */
  @Test
  void routesInFlightAndWaitingClaimsToTheRealProcessors() {
    InMemoryHarnessStore store = newStore();
    ThreadSeed threadSeed = seedThread(store);
    ModelSeed modelSeed = seedModel(store);
    ToolSeed toolSeed = seedTool(store);
    ToolSeed waitingSeed = seedTool(store);
    Instant started = NOW.plusSeconds(5);
    markModelRunning(store, modelSeed.modelInvocationId(), started);
    markToolRunning(store, toolSeed.toolInvocationId(), started);
    parkToolForInput(store, waitingSeed.toolInvocationId(), started);
    MutableClock clock = clock();
    clock.set(started.plusSeconds(60));
    FakeModelGateway modelGateway = new FakeModelGateway();
    FakeToolGateway toolGateway = new FakeToolGateway();
    RealtimeEventSink sink = event -> {};
    ProcessorLeaseConfig leaseConfig =
        new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(5));
    InvocationRetryPolicy noRetry =
        new InvocationRetryPolicy(
            0, InvocationRetryBackoffStrategy.FIXED, Duration.ofSeconds(1), Duration.ofSeconds(1));
    ScheduledExecutorService processorScheduler = Executors.newScheduledThreadPool(1);
    ownedExecutors.add(processorScheduler);
    ModelProcessor modelProcessor =
        new ModelProcessor(
            store,
            modelGateway,
            sink,
            new ModelProcessorConfig(
                ignoredTurn -> false,
                () -> leaseConfig,
                () -> noRetry,
                () -> Duration.ofSeconds(5),
                ModelStreamConfig.DEFAULT,
                null,
                providerName -> ModelHttpErrorPolicyTestFixture.DEFAULT),
            clock,
            processorScheduler,
            Runnable::run,
            Runnable::run,
            ExecutionExitTestSupport.lifecycle(store, clock));
    ToolProcessor toolProcessor =
        new ToolProcessor(
            store,
            toolGateway,
            sink,
            new ToolProcessorConfig(
                () -> leaseConfig,
                () -> noRetry,
                () -> Duration.ofSeconds(7),
                () -> Duration.ofSeconds(9),
                Duration.ofMinutes(10)),
            clock,
            processorScheduler,
            Runnable::run,
            ExecutionExitTestSupport.lifecycle(store, clock),
            ExecutionExitTestSupport.confirmer(store, clock),
            (sessionId, toolName, result) -> result,
            new DriverRegistry(new FakeAgentDriver("builtin")),
            (identity, request) -> Optional.empty());
    CopyOnWriteArrayList<UUID> threadHandoffs = new CopyOnWriteArrayList<>();
    Consumer<ClaimedWork> recordThreadHandoff =
        claim -> {
          threadHandoffs.add(claim.target().id());
          store.transaction(
              tx -> {
                tx.work().complete(claim);
                return null;
              });
        };
    HarnessWorkDispatcher dispatcher =
        newDispatcher(
            store,
            clock,
            singleThread(),
            singleThread(),
            new RecordingScheduler(),
            4,
            recordThreadHandoff,
            modelProcessor::process,
            toolProcessor::process);

    dispatcher.start();
    try {
      awaitTrue(
          () ->
              work(store, new WorkTarget(BuiltinWorkType.MODEL, modelSeed.modelInvocationId()))
                      == null
                  && work(store, new WorkTarget(WorkTargetType.TOOL, toolSeed.toolInvocationId()))
                      == null
                  && work(
                          store,
                          new WorkTarget(WorkTargetType.TOOL, waitingSeed.toolInvocationId()))
                      == null
                  && work(store, new WorkTarget(WorkTargetType.THREAD, threadSeed.threadId()))
                      == null
                  && threadHandoffs.containsAll(
                      List.of(threadSeed.threadId(), modelSeed.threadId(), toolSeed.threadId()))
                  && work(store, new WorkTarget(WorkTargetType.THREAD, modelSeed.threadId()))
                      == null
                  && work(store, new WorkTarget(WorkTargetType.THREAD, toolSeed.threadId()))
                      == null);
      // 恢复只收敛 durable 事实，聚合终态不由 Gateway 产生；等待态只完成 Work 而不触碰外部执行。
      assertTrue(modelGateway.started.isEmpty());
      assertTrue(toolGateway.started.isEmpty());
      assertEquals(
          ModelInvocationStatus.FAILED,
          store
              .transaction(
                  tx ->
                      builtin(store, tx)
                          .findModelInvocation(modelSeed.modelInvocationId())
                          .orElseThrow())
              .status());
      assertEquals(ToolInvocationStatus.UNKNOWN, tool(store, toolSeed.toolInvocationId()));
      assertEquals(ToolInvocationStatus.WAITING_INPUT, tool(store, waitingSeed.toolInvocationId()));
      assertEquals(3, threadHandoffs.size());
    } finally {
      dispatcher.stop();
      modelProcessor.close();
      toolProcessor.close();
    }
  }

  private static void markModelRunning(
      InMemoryHarnessStore store, UUID modelInvocationId, Instant now) {
    store.transaction(
        tx -> {
          ModelInvocation model =
              builtin(store, tx).lockModelInvocation(modelInvocationId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.markRunning(now));
          return null;
        });
  }

  private static void markToolRunning(
      InMemoryHarnessStore store, UUID toolInvocationId, Instant now) {
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolInvocationId).orElseThrow();
          // preflight 通过后才是 READY -> RUNNING：每一步都是 Store 认可的单个跃迁。
          tx.tools().update(List.of(tool.markApprovalNotRequired(now)));
          tx.tools().update(List.of(tool.markApprovalNotRequired(now).markRunning(now)));
          return null;
        });
  }

  private static void parkToolForInput(
      InMemoryHarnessStore store, UUID toolInvocationId, Instant now) {
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(toolInvocationId).orElseThrow();
          tx.tools().update(List.of(tool.requestInput(now)));
          return null;
        });
  }

  private static ToolInvocationStatus tool(HarnessStore store, UUID toolInvocationId) {
    return store.transaction(tx -> tx.tools().find(toolInvocationId).orElseThrow()).status();
  }

  @Test
  void constructorsFailFastOnNullArguments() {
    HarnessWorkDispatcherConfig config = config(1);
    Consumer<ClaimedWork> handler = claim -> {};
    Map<WorkTargetType, Consumer<ClaimedWork>> handlers =
        Map.of(
            WorkTargetType.THREAD,
            handler,
            BuiltinWorkType.MODEL,
            handler,
            WorkTargetType.TOOL,
            handler);
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                null,
                config,
                singleThread(),
                singleThread(),
                new RecordingScheduler(),
                handlers));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                null,
                singleThread(),
                singleThread(),
                new RecordingScheduler(),
                handlers));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config,
                null,
                singleThread(),
                new RecordingScheduler(),
                handlers));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config,
                singleThread(),
                null,
                new RecordingScheduler(),
                handlers));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config,
                singleThread(),
                singleThread(),
                null,
                handlers));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config,
                singleThread(),
                singleThread(),
                new RecordingScheduler(),
                (Map<WorkTargetType, Consumer<ClaimedWork>>) null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config,
                singleThread(),
                singleThread(),
                new RecordingScheduler(),
                Map.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config,
                singleThread(),
                singleThread(),
                new RecordingScheduler(),
                Map.of(BuiltinWorkType.MODEL, handler)));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config,
                singleThread(),
                singleThread(),
                new RecordingScheduler(),
                Collections.singletonMap(WorkTargetType.THREAD, null)));
  }

  @Test
  void constructorsRejectKnownNonFailFastThreadPoolRejectionPolicies() {
    ThreadPoolExecutor callerRuns =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1),
            new ThreadPoolExecutor.CallerRunsPolicy());
    ThreadPoolExecutor discard =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1),
            new ThreadPoolExecutor.DiscardPolicy());
    ThreadPoolExecutor discardOldest =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    ownedExecutors.add(callerRuns);
    ownedExecutors.add(discard);
    ownedExecutors.add(discardOldest);
    Consumer<ClaimedWork> handler = claim -> {};
    Map<WorkTargetType, Consumer<ClaimedWork>> handlers =
        Map.of(
            WorkTargetType.THREAD,
            handler,
            BuiltinWorkType.MODEL,
            handler,
            WorkTargetType.TOOL,
            handler);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config(1),
                callerRuns,
                Runnable::run,
                new RecordingScheduler(),
                handlers));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config(1),
                discard,
                Runnable::run,
                new RecordingScheduler(),
                handlers));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new HarnessWorkDispatcher(
                UUID.randomUUID(),
                newStore(),
                config(1),
                Runnable::run,
                discardOldest,
                new RecordingScheduler(),
                handlers));
  }

  /** 给指定 logger 临时挂一个 logback ListAppender，用于断言日志的 level、格式化消息与 throwable。 */
  private static ListAppender<ILoggingEvent> attachListAppender(Class<?> type) {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    ((Logger) LoggerFactory.getLogger(type)).addAppender(appender);
    return appender;
  }

  private static void detachListAppender(Class<?> type, ListAppender<ILoggingEvent> appender) {
    ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
    appender.stop();
  }

  private static final class FakeModelGateway extends SingleModelGateway {

    private final List<UUID> started = new CopyOnWriteArrayList<>();

    @Override
    public Admission admit(Execution execution) {
      started.add(execution.invocationId());
      return new ModelGateway.Busy(Duration.ofSeconds(5));
    }
  }

  private static final class FakeToolGateway implements ToolGateway {

    private final List<UUID> started = new CopyOnWriteArrayList<>();
    private final AtomicInteger preflightCalls = new AtomicInteger();

    @Override
    public PreflightResult preflight(ToolInvocationRequest request, ExecutionScope scope) {
      preflightCalls.incrementAndGet();
      return new ToolGateway.Allow();
    }

    @Override
    public Admission admit(Execution execution) {
      started.add(execution.invocationId());
      return new ToolGateway.Busy(Duration.ofSeconds(9));
    }

    @Override
    public Run reattach(ReattachExecution execution) {
      throw new UnsupportedOperationException();
    }
  }
}
