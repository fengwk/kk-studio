package fun.fengwk.kkstudio.harness.builtin.processor;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.model.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionHandle;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionIdentity;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimAdmissionGuard;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorExceptions;
import fun.fengwk.kkstudio.harness.spi.work.WorkHeartbeat;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 一次 claim 的进程内 Model execution 编排：运行线程上的流式增量接收、终态提交、所有权围栏与 lease heartbeat。
 *
 * <p>整个 execution 由 {@link ModelProcessor} 的一个虚拟线程驱动：{@link #markRunning} 持久化 RUNNING，{@link #run}
 * 阻塞等待 Gateway 结束（增量在运行线程上同步进入 {@link ModelStreamPublisher#onEvent}），{@link #finish}
 * 提交终态。三个协作组件分别负责单一职责：
 *
 * <ul>
 *   <li>{@link ModelStreamPublisher}：增量接收、推送窗口与追帧节奏，拥有流式状态与唯一锁；
 *   <li>{@link ModelCheckpointCommitter}：累计 text/thinking 的 checkpoint 落库与 RUNNING + attempt +
 *       claim 围栏；
 *   <li>{@link ModelTerminalCommitter}：成功 / 重试 / 失败 / UNKNOWN / 模型组终态的唯一提交事务。
 * </ul>
 *
 * <p>推送与落库是两条独立节奏：delta 在 {@link ModelStreamConfig#pushWindow()} 内合并为小批次后直接发布（不等待数据库、不依赖提交）；累计
 * text/thinking 按 {@link ModelStreamConfig#checkpointInterval()}（或追帧请求）持久化，事务只锁 ModelInvocation 与
 * claimed Work（不取执行树锁，因为不唤醒 Thread），围栏重校验 RUNNING + attempt + lease。terminal / retry 只写本 Thread 的
 * Thread/Model/Work：事务按本 Thread 行 -&gt; ModelInvocation -&gt; claimed Work 加锁并以 Thread 行锁与
 * delete/Stop 串行化，唤醒 THREAD Work 只是 hint，不需要执行树锁。随后只发布已提交的终态补齐 delta；lost ownership 或 Stop 竞态下
 * {@link #abandon} 中断运行线程并停止一切发布与写入。
 */
@Slf4j
public final class ModelExecution
    implements ModelGateway.Sink, ClaimAdmissionGuard.GuardedExecution {

  private final HarnessStore store;
  private final BuiltinStore builtinStore;
  private final LocalExecutionLifecycle lifecycle;
  private final ClaimedWork claim;
  private final UUID invocationId;
  private final UUID executionId = UUID.randomUUID();
  private final UUID threadId;
  private final UUID turnStartEntryId;
  private final int attempt;

  /** PREPARED 之后、登记事务提交后由生命周期端口返回的物理句柄。 */
  private volatile LocalExecutionHandle localHandle;

  private final WorkHeartbeat heartbeat;
  private final Consumer<ModelExecution> ownerRelease;
  private final LongSupplier nanoTime;

  private final AtomicBoolean abandoned = new AtomicBoolean();

  /** 是否真正进入 Gateway body；attach 与取消由物理句柄串行化。 */
  private volatile boolean bodyStarted;

  private final ModelStreamPublisher stream;
  private final ModelTerminalCommitter terminal;

  /**
   * 完整构造器：{@code providerName} 是本次 Invocation 冻结的 Provider 身份，{@code groupInvocation} 表示冻结请求来自模型组；
   * {@code nanoTime} 是采集流式生成计时的单调时间源（checkpoint 节奏固定用 System.nanoTime）， 生产默认 {@link
   * System#nanoTime}，测试可注入可控来源。
   */
  public ModelExecution(
      HarnessStore store,
      ModelGateway gateway,
      RealtimeEventSink realtimeEventSink,
      ClaimedWork claim,
      UUID threadId,
      int attempt,
      boolean ownerSettledSummary,
      List<ToolBinding> bindings,
      ModelProcessorConfig config,
      String providerName,
      boolean groupInvocation,
      Clock clock,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker,
      Executor flushExecutor,
      Consumer<ModelExecution> ownerRelease,
      LocalExecutionLifecycle lifecycle) {
    this(
        store,
        gateway,
        realtimeEventSink,
        claim,
        threadId,
        attempt,
        ownerSettledSummary,
        bindings,
        config,
        providerName,
        groupInvocation,
        clock,
        scheduler,
        heartbeatWorker,
        flushExecutor,
        ownerRelease,
        System::nanoTime,
        lifecycle);
  }

  public ModelExecution(
      HarnessStore store,
      ModelGateway gateway,
      RealtimeEventSink realtimeEventSink,
      ClaimedWork claim,
      UUID threadId,
      UUID turnStartEntryId,
      int attempt,
      boolean ownerSettledSummary,
      List<ToolBinding> bindings,
      ModelProcessorConfig config,
      String providerName,
      boolean groupInvocation,
      Clock clock,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker,
      Executor flushExecutor,
      Consumer<ModelExecution> ownerRelease,
      LocalExecutionLifecycle lifecycle) {
    this(
        store,
        gateway,
        realtimeEventSink,
        claim,
        threadId,
        turnStartEntryId,
        attempt,
        ownerSettledSummary,
        bindings,
        config,
        providerName,
        groupInvocation,
        clock,
        scheduler,
        heartbeatWorker,
        flushExecutor,
        ownerRelease,
        System::nanoTime,
        lifecycle);
  }

  public ModelExecution(
      HarnessStore store,
      ModelGateway gateway,
      RealtimeEventSink realtimeEventSink,
      ClaimedWork claim,
      UUID threadId,
      int attempt,
      boolean ownerSettledSummary,
      List<ToolBinding> bindings,
      ModelProcessorConfig config,
      String providerName,
      boolean groupInvocation,
      Clock clock,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker,
      Executor flushExecutor,
      Consumer<ModelExecution> ownerRelease,
      LongSupplier nanoTime,
      LocalExecutionLifecycle lifecycle) {
    this(
        store,
        gateway,
        realtimeEventSink,
        claim,
        threadId,
        null,
        attempt,
        ownerSettledSummary,
        bindings,
        config,
        providerName,
        groupInvocation,
        clock,
        scheduler,
        heartbeatWorker,
        flushExecutor,
        ownerRelease,
        nanoTime,
        lifecycle);
  }

  public ModelExecution(
      HarnessStore store,
      ModelGateway gateway,
      RealtimeEventSink realtimeEventSink,
      ClaimedWork claim,
      UUID threadId,
      UUID turnStartEntryId,
      int attempt,
      boolean ownerSettledSummary,
      List<ToolBinding> bindings,
      ModelProcessorConfig config,
      String providerName,
      boolean groupInvocation,
      Clock clock,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker,
      Executor flushExecutor,
      Consumer<ModelExecution> ownerRelease,
      LongSupplier nanoTime,
      LocalExecutionLifecycle lifecycle) {
    this.store = Objects.requireNonNull(store, "store");
    this.builtinStore = requireBuiltinStore(store);
    this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
    this.claim = Objects.requireNonNull(claim, "claim");
    this.invocationId = claim.target().id();
    this.threadId = Objects.requireNonNull(threadId, "threadId");
    this.turnStartEntryId = turnStartEntryId;
    this.attempt = attempt;
    this.ownerRelease = Objects.requireNonNull(ownerRelease, "ownerRelease");
    this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    this.heartbeat = createHeartbeat(config, scheduler, heartbeatWorker);
    this.stream =
        createStream(
            realtimeEventSink,
            config,
            MillisecondTime.millisecondClock(clock),
            scheduler,
            flushExecutor);
    this.terminal =
        createTerminal(
            gateway, config, ownerSettledSummary, bindings, providerName, groupInvocation);
  }

  /** lease heartbeat 在每次 tick 时读取部署配置；停止或丢失 lease 即 abandon。 */
  private WorkHeartbeat createHeartbeat(
      ModelProcessorConfig config, ScheduledExecutorService scheduler, Executor heartbeatWorker) {
    return new WorkHeartbeat(
        store,
        Objects.requireNonNull(scheduler, "scheduler"),
        Objects.requireNonNull(heartbeatWorker, "heartbeatWorker"),
        Objects.requireNonNull(config, "config").leaseConfigProvider().get(),
        this::abandon);
  }

  private ModelStreamPublisher createStream(
      RealtimeEventSink realtimeEventSink,
      ModelProcessorConfig config,
      Clock storeClock,
      ScheduledExecutorService scheduler,
      Executor flushExecutor) {
    ModelCheckpointCommitter checkpoints =
        new ModelCheckpointCommitter(store, builtinStore, claim, invocationId, attempt);
    return new ModelStreamPublisher(
        threadId,
        invocationId,
        attempt,
        config,
        Objects.requireNonNull(realtimeEventSink, "realtimeEventSink"),
        storeClock,
        scheduler,
        Objects.requireNonNull(flushExecutor, "flushExecutor"),
        nanoTime,
        abandoned::get,
        checkpoints,
        this::abandon);
  }

  private ModelTerminalCommitter createTerminal(
      ModelGateway gateway,
      ModelProcessorConfig config,
      boolean ownerSettledSummary,
      List<ToolBinding> bindings,
      String providerName,
      boolean groupInvocation) {
    return new ModelTerminalCommitter(
        store,
        builtinStore,
        Objects.requireNonNull(gateway, "gateway"),
        config,
        claim,
        threadId,
        invocationId,
        attempt,
        ownerSettledSummary,
        Objects.requireNonNull(bindings, "bindings"),
        Objects.requireNonNull(providerName, "providerName"),
        groupInvocation,
        stream);
  }

  private static BuiltinStore requireBuiltinStore(HarnessStore store) {
    if (store instanceof BuiltinStore builtin) {
      return builtin;
    }
    throw new IllegalArgumentException("model execution requires a BuiltinStore runtime store");
  }

  private <T> T inTransaction(Function<BuiltinStore.Transaction, T> work) {
    return store.transaction(tx -> work.apply(builtinStore.in(tx)));
  }

  UUID invocationId() {
    return invocationId;
  }

  /** body 与本地资源释放之后确认 Studio 退出。持久化失败保持未确认。 */
  void confirmStudioExit() {
    confirm(ExecutionExitState.STUDIO_EXITED);
  }

  /** 无法证明退出：保留 PREPARED 与未确认事实，并要求日志目录锁保留到 JVM 退出。 */
  void exitNotProven() {
    LocalExecutionHandle handle = localHandle;
    if (handle != null) {
      handle.exitNotProven();
    }
  }

  private void confirm(ExecutionExitState state) {
    LocalExecutionHandle handle = localHandle;
    if (handle == null) {
      log.warn("model execution {} was not registered and remains unconfirmed", executionId);
      return;
    }
    try {
      handle.provenExit(state);
    } catch (RuntimeException failure) {
      log.warn(
          "cannot confirm model execution exit for {}; phase=MODEL_EXIT_CONFIRM; exception={}",
          executionId,
          failure.getClass().getSimpleName());
    }
  }

  private UUID executionId() {
    return executionId;
  }

  /** 本 execution 持有的 claim（供 processor 的 duplicate admission fencing 比较 token）。 */
  @Override
  public ClaimedWork claim() {
    return claim;
  }

  /** execution 是否已被 abandon（close / cancel / lost ownership 竞态检查用）。 */
  boolean abandoned() {
    return abandoned.get();
  }

  /** 是否真正进入过 Gateway body；未进入 body 的 cancel 不是退出，不能确认退出事实。 */
  boolean bodyStarted() {
    return bodyStarted;
  }

  /** 启动 lease heartbeat；scheduler 拒绝时返回 false。 */
  boolean startHeartbeat() {
    return heartbeat.start(claim);
  }

  /**
   * 先持久化 PREPARED，再在事务内把 READY 推进为 RUNNING（attempt + 1）并登记本代执行事实；只有事务提交成功且未取消时返回 {@code true}。
   *
   * <p>持久句柄由生命周期端口持有：lost / stale / Stop 获胜或 PREPARED 写入失败时不返回可执行句柄，调用方必须先释放已取得资源再结束句柄。
   */
  public boolean markRunning() {
    LocalExecutionHandle handle;
    try {
      handle =
          lifecycle.begin(
              new LocalExecutionIdentity(
                  executionId,
                  threadId,
                  turnStartEntryId,
                  invocationId,
                  attempt,
                  claim.leaseToken(),
                  ExecutionExitKind.DRIVER),
              this::registerRunning);
    } catch (RuntimeException failure) {
      log.warn("cannot prepare model execution state for {}", invocationId, failure);
      return false;
    }
    localHandle = handle;
    return handle.registered() && !abandoned.get();
  }

  /** 在 PREPARED 已落盘后登记 RUNNING + 退出事实；事务提交成功但未登记（stale / Stop / 失权）时返回 {@code null}。 */
  private ExecutionExitFact registerRunning() {
    return inTransaction(
        tx -> {
          Instant now = tx.now();
          ThreadState thread = tx.threads().lock(threadId).orElse(null);
          if (thread == null) {
            return null;
          }
          ModelInvocation model = tx.lockModelInvocation(invocationId).orElse(null);
          if (model == null || tx.work().lockClaimed(claim).isEmpty()) {
            return null;
          }
          if (model.status() != ModelInvocationStatus.READY || model.attempt() != attempt - 1) {
            return null;
          }
          tx.updateModelInvocation(model.markRunning(now));
          tx.threads().update(thread.touchVersion(now));
          return ExecutionExitLedger.register(
              tx,
              executionId(),
              threadId,
              invocationId,
              attempt,
              claim.leaseToken(),
              ExecutionExitKind.DRIVER,
              null,
              null,
              model.turnStartEntryId());
        });
  }

  /** 本代是否已经持久登记。启动失败只在登记成功后才能确认未启动。 */
  boolean registered() {
    LocalExecutionHandle handle = localHandle;
    return handle != null && handle.registered();
  }

  /** 已登记或已持有 PREPARED 但执行线程确定没有启动；资源释放成功后由生命周期端口结束该代次。 */
  public void confirmNotStarted() {
    if (localHandle != null) {
      confirm(ExecutionExitState.NOT_STARTED);
    }
  }

  /**
   * 在当前（运行）线程上阻塞执行 Gateway；取消早于 body attach 时返回 {@code null} 且绝不再进入 body。返回 {@code null} 表示
   * execution 已被 abandon，调用方不得再提交任何状态。
   */
  public ModelGateway.Outcome run(ModelGateway.Admitted admitted) {
    LocalExecutionHandle handle = localHandle;
    if (abandoned.get() || handle == null || !handle.attachBody(Thread.currentThread())) {
      return null;
    }
    bodyStarted = true;
    try {
      ModelGateway.Outcome outcome = admitted.run(this);
      return abandoned.get() ? null : outcome;
    } catch (RuntimeException failure) {
      if (abandoned.get()) {
        return null;
      }
      log.warn(
          "model gateway run failed for {}: {}",
          invocationId,
          ProcessorExceptions.describe(failure));
      return new ModelGateway.Unknown(
          new ModelInvocationError(
              ProviderErrorKind.TRANSIENT,
              "model gateway run failed unexpectedly; provider outcome cannot be confirmed"));
    } finally {
      handle.detachBody();
      // 清除 abandon 留下的中断标记，之后的持久化事务不受影响。
      Thread.interrupted();
    }
  }

  /** 运行线程上的增量入口：只追加内存缓冲，不触达数据库。 */
  @Override
  public void onEvent(ProviderStreamEvent event) {
    stream.onEvent(event);
  }

  /**
   * 追帧请求：仅当本 execution 仍是 active owner 且 attempt 匹配时，合并安排一次立即 checkpoint。
   *
   * <p>best-effort：每个 execution 最多一项 in-flight 追帧任务；重复请求在已有任务未完成时返回 {@code true}（已有请求会覆盖当前累计状态）。
   * executor 拒绝只返回 {@code false}，绝不 abandon execution，也不影响周期 checkpoint 与 terminal。终态、取消/abandon 或
   * attempt 不匹配返回 {@code false}。
   */
  public boolean requestCheckpoint(int requestedAttempt) {
    return stream.requestCheckpoint(requestedAttempt);
  }

  /**
   * 运行结束后在运行线程上提交终态并释放 execution。{@code outcome == null}（已 abandon）或提交时所有权已丢失一律不写任何状态，durable 状态留给
   * lease recovery 收敛。
   */
  public ProcessResult finish(ModelGateway.Outcome outcome) {
    ModelTerminalCommitter.Applied applied = ModelTerminalCommitter.Applied.LOST;
    try {
      if (outcome != null && !abandoned.get()) {
        long successNanos = outcome instanceof ModelGateway.Succeeded ? nanoTime.getAsLong() : 0L;
        // Renderer 属于可插拔 Tool 代码，不在 execution 锁内调用。
        ProviderCompletion completion = null;
        if (outcome instanceof ModelGateway.Succeeded succeeded && stream.eventFailure() == null) {
          completion = terminal.freezeHistoryActions(succeeded.completion());
        }
        List<ModelStreamPublisher.Publish> publishes = new ArrayList<>();
        synchronized (stream.lock()) {
          stream.markFinished();
          if (!abandoned.get()) {
            applied = terminal.commit(outcome, completion, successNanos, publishes);
          }
        }
        if (applied != ModelTerminalCommitter.Applied.LOST) {
          stream.publish(publishes);
        }
      }
    } catch (RuntimeException failure) {
      log.warn(
          "cannot persist model terminal for {}: {}",
          invocationId,
          ProcessorExceptions.describe(failure));
      applied = ModelTerminalCommitter.Applied.LOST;
    } finally {
      synchronized (stream.lock()) {
        stream.markFinished();
      }
      abandon();
    }
    return switch (applied) {
      case TERMINAL -> ProcessResult.TERMINATED;
      case RETRY -> ProcessResult.RESCHEDULED;
      case LOST -> ProcessResult.LOST_OWNERSHIP;
    };
  }

  /** 停止 heartbeat 与 tick、请求取消物理 body（含迟到 attach）并从 registry 释放；幂等。 */
  @Override
  public void abandon() {
    if (!abandoned.compareAndSet(false, true)) {
      return;
    }
    heartbeat.stop();
    stream.cancelTick();
    LocalExecutionHandle handle = localHandle;
    if (handle != null) {
      handle.requestCancel();
    }
    ownerRelease.accept(this);
  }
}
