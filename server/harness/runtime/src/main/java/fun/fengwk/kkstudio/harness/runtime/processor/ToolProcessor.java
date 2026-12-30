package fun.fengwk.kkstudio.harness.runtime.processor;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.ToolExecutionAuthorization;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolGateway.ExecutionScope;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.harness.spi.store.ClaimAdmissionGuard;
import fun.fengwk.kkstudio.harness.spi.store.ClaimedExecutionSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorExceptions;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Target Tool processor：消费 dispatcher 已 claim 的 TOOL Work，驱动一次 Tool invocation 的完整生命周期。
 *
 * <p>只依赖单一 {@link HarnessStore} + {@link ToolGateway} + {@link RealtimeEventSink}，不自行全局 poll；不做任何
 * Entry / head / ToolResult Entry / Usage 写入。短事务按 own Thread -&gt; ToolInvocation -&gt; Work
 * 加锁（同事务需要 THREAD Work 时先 request/upsert THREAD Work，再 lockClaimed TOOL Work）；成功物化事务在 Thread 前另取
 * Session KEY SHARE。 不取执行树锁或祖先锁；工具能力来自发起调用的模型请求，由 Driver 状态提供。公共所有权与准入协议见包说明。
 *
 * <p>状态机：READY + approval null 在 ensure 完整 lease margin 后于事务外执行 {@link ToolGateway#preflight}
 * （preflight 期间由本地 heartbeat 维持 lease）；锁内解析实际 YOLO 开关（执行根读自身，子代理读执行根）为 true 时跳过 preflight 直接
 * Allow（不调用 evaluator / gateway），Allow 在短事务内持久 markApprovalNotRequired（Thread version +1）后进入执行；Ask
 * 转 WAITING_APPROVAL（version+1 + complete，不 request THREAD）；Deny 转 FAILED（version+1 + THREAD wake +
 * complete）；preflight 抛异常保持 READY / approval null / version 不变，按 {@code preflightFailureDelay}
 * reschedule。READY prepare 内读取执行上下文事实（执行根会话 / 分支视图 / 冻结媒体能力）抛出异常时事务完整回滚，工具保持 READY 并按 {@code
 * admitFailureDelay} 有界重排。READY + completed approval 直接进入执行。WAITING_APPROVAL 只 complete TOOL
 * Work；RUNNING 恢复时 TASK 回 READY、version+1 并立即重排，匹配唯一可挂接远端事实时只重新挂接；其余转 UNKNOWN （attempt 保留）+
 * version+1 + THREAD wake + complete。terminal 行只确保 THREAD Work 后 complete，不重复 bump version。
 *
 * <p>执行：{@link ToolGateway#admit} 做纯本地 admission（Busy 按 retryAfter reschedule、Rejected 转
 * FAILED，两者都肯定无副作用，attempt 不变）， Admitted 后在任何副作用之前持久化 {@code READY -> RUNNING}，再由 {@link
 * ToolExecution} 在独占虚拟线程上阻塞执行至终态， 终态与资源释放都发生在该线程上。heartbeat 只 renew 当前 Work lease。
 */
@Slf4j
public final class ToolProcessor implements AutoCloseable {

  private final HarnessStore store;
  private final LocalExecutionLifecycle lifecycle;
  private final ExecutionExitConfirmer exitConfirmer;
  private final ToolGateway gateway;
  private final RealtimeEventSink realtimeEventSink;
  private final ToolProcessorConfig config;
  private final Clock clock;
  private final ScheduledExecutorService scheduler;
  private final Executor heartbeatWorker;
  private final ToolResultHistoryMaterializer toolResultHistoryMaterializer;
  private final ClaimedExecutionSupport<ToolExecution> executions;
  private final ToolPrepare toolPrepare;
  private final ToolWorkWrites workWrites;

  public ToolProcessor(
      HarnessStore store,
      ToolGateway gateway,
      RealtimeEventSink realtimeEventSink,
      ToolProcessorConfig config,
      Clock clock,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker,
      LocalExecutionLifecycle lifecycle,
      ExecutionExitConfirmer exitConfirmer,
      ToolResultHistoryMaterializer toolResultHistoryMaterializer,
      DriverRegistry driverRegistry,
      ToolExecutionAuthorization authorization) {
    this.store = Objects.requireNonNull(store, "store");
    this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
    this.exitConfirmer = Objects.requireNonNull(exitConfirmer, "exitConfirmer");
    this.gateway = Objects.requireNonNull(gateway, "gateway");
    this.realtimeEventSink = Objects.requireNonNull(realtimeEventSink, "realtimeEventSink");
    this.config = Objects.requireNonNull(config, "config");
    this.clock = MillisecondTime.millisecondClock(clock);
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    this.heartbeatWorker = Objects.requireNonNull(heartbeatWorker, "heartbeatWorker");
    this.toolResultHistoryMaterializer =
        Objects.requireNonNull(toolResultHistoryMaterializer, "toolResultHistoryMaterializer");
    this.executions = new ClaimedExecutionSupport<>(store, WorkTargetType.TOOL);
    this.toolPrepare =
        new ToolPrepare(
            store,
            executions,
            Objects.requireNonNull(driverRegistry, "driverRegistry"),
            Objects.requireNonNull(authorization, "authorization"));
    this.workWrites = new ToolWorkWrites(store);
  }

  /**
   * 处理一次 dispatcher 已 claim 的 TOOL Work。
   *
   * <p>经 {@link ClaimAdmissionGuard} 准入后，prepare 短事务复核状态与所有权，按当前状态处理人工输入、进入 preflight 或直接执行；RUNNING
   * 恢复时重排 TASK、挂接已有远端执行或收敛为 UNKNOWN，终态分支只清理 Work 并确保 THREAD 唤醒。
   *
   * @return 启动执行返回 STARTED，失权或重复投递返回 LOST_OWNERSHIP。重排通常返回 RESCHEDULED，但 RUNNING 的 TASK 恢复为 READY
   *     并立即重排时返回 TERMINATED。TERMINATED 只表示本次处理结束，不表示调用已到终态。
   */
  public ProcessResult process(ClaimedWork claim) {
    ClaimAdmissionGuard.Ticket<ToolExecution> ticket = executions.admit(claim);
    if (ticket == null) {
      return ProcessResult.LOST_OWNERSHIP;
    }
    try (ticket) {
      ToolPrepare.Step prepare;
      try {
        prepare =
            store.transaction(
                tx -> toolPrepare.prepare(tx, claim, tx.now(), config.leaseConfigProvider().get()));
      } catch (ToolPrepare.ExecutionScopeReadFailure failure) {
        // 事务已完整回滚：工具未执行、也没有任何外部副作用，按 admission 失败路径有界重排。
        return rescheduleScopeReadFailure(claim, failure);
      }
      return switch (prepare) {
        case ToolPrepare.Step.Lost ignored -> ProcessResult.LOST_OWNERSHIP;
        case ToolPrepare.Step.Terminated ignored -> ProcessResult.TERMINATED;
        case ToolPrepare.Step.Input input -> requestInput(claim, input.threadId());
        case ToolPrepare.Step.Denied denied -> decision(
            workWrites.fail(claim, denied.threadId(), denied.attempt(), denied.error()));
        case ToolPrepare.Step.Preflight preflight -> preflight(claim, preflight, ticket);
        case ToolPrepare.Step.Allowed allowed -> applyPreflightAllow(
            claim,
            allowed.scope(),
            allowed.attempt(),
            allowed.request(),
            allowed.taskChildThreadId(),
            null,
            ticket);
        case ToolPrepare.Step.Dispatched dispatched -> launch(claim, dispatched, null, ticket);
        case ToolPrepare.Step.Reattach reattach -> launchReattach(claim, reattach, ticket);
      };
    } catch (ClaimLostSignal ignored) {
      return ProcessResult.LOST_OWNERSHIP;
    }
  }

  /**
   * 取消一个进程内本地 execution（供 Stop durable commit 后 best-effort 调用）；结果不反写任何 durable 状态。
   *
   * @return 是否存在并已取消对应本地 execution
   */
  public boolean cancel(Long invocationId) {
    return executions.cancel(invocationId);
  }

  /** 取消全部本地 execution 并停止各自 heartbeat；不 shutdown 调用方注入的 scheduler；幂等。 */
  @Override
  public void close() {
    executions.close();
  }

  /** 在调用方给定的总停机预算内移交活跃执行：先快照仍在等待远端结果的执行并逐个移交（共用单调 deadline），然后调用 close 处理其余执行。 */
  public void drain(Duration timeout) {
    Objects.requireNonNull(timeout, "timeout");
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("drain timeout must not be negative");
    }
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    List<ToolExecution> awaiting =
        executions.activeExecutions().stream().filter(ToolExecution::isAwaitingRemote).toList();
    for (ToolExecution execution : awaiting) {
      try {
        execution.handover(remainingUntil(deadlineNanos));
      } catch (RuntimeException failure) {
        log.warn(
            "Failed to handover awaiting remote tool execution for invocation {}; its claim remains until lease expiry",
            execution.invocationId(),
            failure);
      }
    }
    close();
  }

  /** 只使用单调时钟计算调用方剩余预算；已到期返回零，避免扩大上层 deadline。 */
  private static Duration remainingUntil(long deadlineNanos) {
    long remainingNanos = deadlineNanos - System.nanoTime();
    return remainingNanos <= 0 ? Duration.ZERO : Duration.ofNanos(remainingNanos);
  }

  /** 当前 JVM 是否持有任何活跃的本地 Tool execution。 */
  public boolean hasActiveExecution() {
    return executions.hasActiveExecution();
  }

  /**
   * Allow（含 YOLO 直接 Allow）：把 READY / null approval 持久为 not-required approval（Thread version
   * +1），然后进入 执行。意图提交失败（lost / 状态被并发改写）完整 no-op。
   *
   * <p>{@code execution} 为 null 表示 YOLO 直接 Allow 路径（未创建事务外 preflight execution）：执行段在 {@link
   * #launch} 中新建。
   */
  private ProcessResult applyPreflightAllow(
      ClaimedWork claim,
      ExecutionScope scope,
      int attempt,
      ToolInvocationRequest request,
      Long taskChildThreadId,
      ToolExecution execution,
      ClaimAdmissionGuard.Ticket<ToolExecution> ticket) {
    if (!workWrites.allow(claim, scope.threadId(), attempt)) {
      return ProcessResult.LOST_OWNERSHIP;
    }
    ToolPrepare.Step.Dispatched dispatched =
        new ToolPrepare.Step.Dispatched(
            scope, attempt, request, ToolApproval.notRequired(), taskChildThreadId);
    return launch(claim, dispatched, execution, ticket);
  }

  /** 内部人工输入工具的冻结结果：READY -&gt; WAITING_INPUT，或契约破坏时确定性失败。 */
  private ProcessResult requestInput(ClaimedWork claim, Long threadId) {
    return toolPrepare.freezeInput(claim, threadId)
        ? ProcessResult.TERMINATED
        : ProcessResult.LOST_OWNERSHIP;
  }

  /**
   * 事务外 preflight：先建本地 execution 并启动 heartbeat（preflight 期间维持 lease，且 close / cancel 可中止），再调用
   * {@link ToolGateway#preflight}。preflight 抛异常 / 返回 null（确定无副作用）时保持 READY / approval null /
   * version 不变，按配置延迟 reschedule；所有结果提交前二次校验 claim + READY + attempt + approval null，lost 完整 no-op。
   */
  private ProcessResult preflight(
      ClaimedWork claim,
      ToolPrepare.Step.Preflight preflight,
      ClaimAdmissionGuard.Ticket<ToolExecution> ticket) {
    Long invocationId = claim.target().id();
    ToolExecution execution =
        newExecution(
            claim,
            preflight.scope().threadId(),
            Math.addExact(preflight.attempt(), 1),
            preflight.request(),
            preflight.scope().turnStartEntryId());
    if (!ticket.attach(execution)) {
      execution.abandon();
      return executions.isClosed()
          ? bouncePreflight(claim, preflight)
          : ProcessResult.LOST_OWNERSHIP;
    }
    boolean started = false;
    try {
      if (executions.isClosed()
          || !execution.startHeartbeat()
          || execution.abandoned()
          || ticket.isSuperseded()) {
        return bouncePreflight(claim, preflight);
      }
      ToolGateway.PreflightResult result;
      try {
        result = gateway.preflight(preflight.request(), preflight.scope());
      } catch (RuntimeException failure) {
        // 契约：抛异常表示 preflight 确定无副作用（listener / Gateway start 尚未发生）。
        log.warn(
            "tool preflight failed for invocation {}: {}",
            invocationId,
            ProcessorExceptions.describe(failure));
        return bouncePreflight(claim, preflight);
      }
      if (execution.abandoned() || ticket.isSuperseded()) {
        // close / cancel / heartbeat loss 在 preflight 期间获胜：claim 仍 owned时立即重排，否则 LOST。
        return bouncePreflight(claim, preflight);
      }
      if (result == null) {
        // 契约违反：preflight 结果未知但无副作用，按 preflightFailureDelay 重排。
        log.warn("tool preflight returned null for invocation {}", invocationId);
        return bouncePreflight(claim, preflight);
      }
      ProcessResult outcome =
          switch (result) {
            case ToolGateway.Allow ignored -> applyPreflightAllow(
                claim,
                preflight.scope(),
                preflight.attempt(),
                preflight.request(),
                preflight.taskChildThreadId(),
                execution,
                ticket);
            case ToolGateway.Ask ask -> decision(
                workWrites.ask(claim, preflight.scope().threadId(), preflight.attempt(), ask));
            case ToolGateway.Deny deny -> decision(
                workWrites.fail(
                    claim, preflight.scope().threadId(), preflight.attempt(), deny.error()));
          };
      if (outcome == ProcessResult.STARTED) {
        started = true;
      }
      return outcome;
    } finally {
      if (!started) {
        execution.abandon();
      }
    }
  }

  private ProcessResult bouncePreflight(ClaimedWork claim, ToolPrepare.Step.Preflight preflight) {
    return rescheduleResult(
        workWrites.rescheduleReady(
            claim,
            preflight.scope().threadId(),
            preflight.attempt(),
            config.preflightFailureDelayProvider().get()));
  }

  /** 已提交的 durable 决策映射为处理器结果：写入成立即 TERMINATED，否则视为失权。 */
  private static ProcessResult decision(boolean committed) {
    return committed ? ProcessResult.TERMINATED : ProcessResult.LOST_OWNERSHIP;
  }

  private static ProcessResult rescheduleResult(boolean committed) {
    return committed ? ProcessResult.RESCHEDULED : ProcessResult.LOST_OWNERSHIP;
  }

  /**
   * 执行上下文事实读取失败（例如分支 / TURN_START 查询异常）：prepare 事务已完整回滚，工具未执行、也没有任何外部副作用。按 {@code
   * admitFailureDelay} 有界重排；锁后重新校验 claim + Thread + READY + attempt，任一条件不满足即完整 no-op（绝不写入、绝不改
   * attempt）。
   *
   * <p>只处理 scope 读取的失败：其它 prepare 错误保持原样抛出，绝不被这里捕获或重排。
   */
  private ProcessResult rescheduleScopeReadFailure(
      ClaimedWork claim, ToolPrepare.ExecutionScopeReadFailure failure) {
    log.warn(
        "tool execution scope read failed for invocation {}: {}",
        claim.target().id(),
        ProcessorExceptions.describe(failure.getCause()));
    return rescheduleResult(
        workWrites.rescheduleReady(
            claim,
            failure.threadId(),
            failure.attempt(),
            config.admitFailureDelayProvider().get()));
  }

  /**
   * 后台 shell 在此登记为持久任务，不经过 ToolGateway。
   *
   * <p>执行段：新建 execution 并启动 heartbeat，随后准入并执行。任何未达 STARTED 的异常与放弃路径统一在 finally 中 abandon 本地
   * execution。Admitted 之后持久化 RUNNING 并启动执行线程，由 {@link ToolExecution} 接管 run 的关闭。
   */
  private ProcessResult launch(
      ClaimedWork claim,
      ToolPrepare.Step.Dispatched dispatched,
      ToolExecution preflightExecution,
      ClaimAdmissionGuard.Ticket<ToolExecution> ticket) {
    boolean background = BackgroundShell.matches(dispatched.request());
    if ((preflightExecution != null || background)
        && (executions.isClosed()
            || ticket.isSuperseded()
            || (preflightExecution != null && preflightExecution.abandoned()))) {
      return rescheduleResult(claim, dispatched, config.admitFailureDelayProvider().get());
    }
    if (background) {
      return decision(
          workWrites.registerBackgroundShell(
              claim, dispatched.scope().threadId(), dispatched.attempt(), dispatched.request()));
    }
    if (preflightExecution != null) {
      return admitAndRun(claim, dispatched, preflightExecution, ticket);
    }
    ToolExecution execution =
        newExecution(
            claim,
            dispatched.scope().threadId(),
            Math.addExact(dispatched.attempt(), 1),
            dispatched.request(),
            dispatched.scope().turnStartEntryId());
    if (!ticket.attach(execution)) {
      execution.abandon();
      return executions.isClosed()
          ? rescheduleResult(claim, dispatched, config.admitFailureDelayProvider().get())
          : ProcessResult.LOST_OWNERSHIP;
    }
    boolean started = false;
    try {
      if (executions.isClosed()
          || !execution.startHeartbeat()
          || execution.abandoned()
          || ticket.isSuperseded()) {
        return rescheduleResult(claim, dispatched, config.admitFailureDelayProvider().get());
      }
      ProcessResult outcome = admitAndRun(claim, dispatched, execution, ticket);
      if (outcome == ProcessResult.STARTED) {
        started = true;
      }
      return outcome;
    } finally {
      if (!started) {
        execution.abandon();
      }
    }
  }

  private ProcessResult admitAndRun(
      ClaimedWork claim,
      ToolPrepare.Step.Dispatched dispatched,
      ToolExecution execution,
      ClaimAdmissionGuard.Ticket<ToolExecution> ticket) {
    Long invocationId = claim.target().id();
    ToolGateway.Admission admission;
    try {
      admission =
          gateway.admit(
              new ToolGateway.Execution(
                  invocationId,
                  dispatched.scope(),
                  dispatched.request(),
                  dispatched.approval(),
                  execution.remoteExecutions(),
                  dispatched.taskChildThreadId()));
    } catch (RuntimeException failure) {
      // 契约：抛异常表示 admission 没有任何副作用，保持 READY 并 reschedule（attempt 不变）。
      log.warn(
          "tool admission failed for invocation {}: {}",
          invocationId,
          ProcessorExceptions.describe(failure));
      return rescheduleResult(claim, dispatched, config.admitFailureDelayProvider().get());
    }
    if (admission == null) {
      // 契约违反：admission 结果未知但无副作用，按 admitFailureDelay 重排。
      log.warn("tool admission returned null for invocation {}", invocationId);
      return rescheduleResult(claim, dispatched, config.admitFailureDelayProvider().get());
    }
    return switch (admission) {
      case ToolGateway.Admitted admitted -> {
        if (execution.abandoned() || ticket.isSuperseded()) {
          // close / cancel 在 admission 期间获胜：工具尚未执行，释放已持有的资源并 reschedule，不持久化 RUNNING。
          try {
            admitted.run().close();
          } catch (RuntimeException failure) {
            log.warn("cannot release tool run resources for {}", invocationId, failure);
          }
          yield rescheduleResult(claim, dispatched, config.admitFailureDelayProvider().get());
        }
        yield execution.start(admitted.run());
      }
      case ToolGateway.Busy busy -> rescheduleResult(claim, dispatched, busy.retryAfter());
      case ToolGateway.Rejected rejected -> decision(
          workWrites.fail(
              claim, dispatched.scope().threadId(), dispatched.attempt(), rejected.error()));
    };
  }

  private ProcessResult rescheduleResult(
      ClaimedWork claim, ToolPrepare.Step.Dispatched dispatched, Duration delay) {
    return rescheduleResult(
        workWrites.rescheduleReady(
            claim, dispatched.scope().threadId(), dispatched.attempt(), delay));
  }

  private ProcessResult launchReattach(
      ClaimedWork claim,
      ToolPrepare.Step.Reattach reattach,
      ClaimAdmissionGuard.Ticket<ToolExecution> ticket) {
    ToolExecution execution =
        newExecution(
            claim,
            reattach.threadId(),
            reattach.attempt(),
            reattach.request(),
            reattach.remoteFact().turnStartEntryId());
    if (!ticket.attach(execution)) {
      execution.abandon();
      return executions.isClosed()
          ? rescheduleReattachResult(claim, reattach, config.admitFailureDelayProvider().get())
          : ProcessResult.LOST_OWNERSHIP;
    }
    boolean started = false;
    try {
      if (executions.isClosed()
          || !execution.startHeartbeat()
          || execution.abandoned()
          || ticket.isSuperseded()) {
        return rescheduleReattachResult(claim, reattach, config.admitFailureDelayProvider().get());
      }
      ProcessResult outcome = reattachAndRun(claim, reattach, execution, ticket);
      if (outcome == ProcessResult.STARTED) {
        started = true;
      }
      return outcome;
    } finally {
      if (!started) {
        execution.abandon();
      }
    }
  }

  private ProcessResult reattachAndRun(
      ClaimedWork claim,
      ToolPrepare.Step.Reattach reattach,
      ToolExecution execution,
      ClaimAdmissionGuard.Ticket<ToolExecution> ticket) {
    Long invocationId = claim.target().id();
    ToolGateway.Run run;
    try {
      run =
          gateway.reattach(
              new ToolGateway.ReattachExecution(
                  reattach.request(),
                  reattach.remoteFact().environmentId(),
                  reattach.remoteFact().executionId(),
                  reattach.remoteFact().capability(),
                  config.reattachWindow(),
                  execution.reattachRemoteExecutions(reattach.remoteFact())));
    } catch (EnvironmentCapabilityUnavailableException unavailable) {
      log.warn(
          "tool reattach unavailable for invocation {}: {}",
          invocationId,
          ProcessorExceptions.describe(unavailable));
      return rescheduleReattachResult(claim, reattach, config.admitFailureDelayProvider().get());
    } catch (RuntimeException failure) {
      log.warn(
          "tool reattach failed for invocation {}: {}",
          invocationId,
          ProcessorExceptions.describe(failure));
      return rescheduleReattachResult(claim, reattach, config.admitFailureDelayProvider().get());
    }
    if (execution.abandoned() || ticket.isSuperseded()) {
      try {
        run.close();
      } catch (RuntimeException failure) {
        log.warn("cannot release tool run resources for {}", invocationId, failure);
      }
      return rescheduleReattachResult(claim, reattach, config.admitFailureDelayProvider().get());
    }
    return execution.startReattach(run, reattach.remoteFact());
  }

  private ProcessResult rescheduleReattachResult(
      ClaimedWork claim, ToolPrepare.Step.Reattach reattach, Duration delay) {
    return workWrites.rescheduleRunning(claim, reattach.threadId(), reattach.attempt(), delay)
        ? ProcessResult.RESCHEDULED
        : ProcessResult.LOST_OWNERSHIP;
  }

  private ToolExecution newExecution(
      ClaimedWork claim,
      Long threadId,
      int attempt,
      ToolInvocationRequest request,
      Long turnStartEntryId) {
    return new ToolExecution(
        store,
        realtimeEventSink,
        claim,
        threadId,
        attempt,
        turnStartEntryId,
        request,
        config,
        clock,
        scheduler,
        heartbeatWorker,
        executions::release,
        lifecycle,
        exitConfirmer,
        toolResultHistoryMaterializer);
  }
}
