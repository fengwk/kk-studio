package fun.fengwk.kkstudio.canvas.infra.function;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFailedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmission;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.ClaimedRun;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 执行一个 frozen run：在 {@code PENDING} 下准备，写入 {@code SUBMITTING} 后做一次外部提交，写入 {@code SUBMITTED}
 * 后查询结果；checkpoint 与 terminal 都通过短事务 CAS + canvas version/patch 收敛。
 *
 * <p>停机时由 {@link #handover()} 移交仍在执行的 Run：先放弃所有权，再归还 claim 并中断本地线程，因此中断不会写成执行失败。
 */
@Component
@Slf4j
public class CanvasFunctionWorker {

  private static final String PUBLIC_FAILURE = "Function execution failed";
  private static final String PREPARATION_FAILED =
      "Function preparation failed; nothing was submitted";
  private static final String CATALOG_CHANGED =
      "Function is no longer available or its definition changed; start it again";
  private static final String AMBIGUOUS_SUBMISSION =
      "external submission outcome is unknown; manual verification required";
  private static final String UNREADABLE_RESULT =
      "external task result could not be retrieved; resume to query the original task";

  private final PostgresqlCanvasFunctionRunRepository runRepository;
  private final PluginCanvasFunctionCatalogSource catalogSource;
  private final CanvasFunctionRunStateCodec stateCodec;
  private final CanvasFunctionRunTransactions transactions;
  private final PlatformCanvasFunctionBlobAccess blobAccess;
  private final ObjectProvider<CanvasBlobResourceMaterializer> materializers;
  private final CanvasFunctionWorkStore workStore;
  private final CanvasFunctionRuntimeProperties properties;
  private final ScheduledExecutorService heartbeatScheduler;
  private final Set<Execution> executions = ConcurrentHashMap.newKeySet();

  public CanvasFunctionWorker(
      PostgresqlCanvasFunctionRunRepository runRepository,
      PluginCanvasFunctionCatalogSource catalogSource,
      CanvasFunctionRunStateCodec stateCodec,
      CanvasFunctionRunTransactions transactions,
      PlatformCanvasFunctionBlobAccess blobAccess,
      ObjectProvider<CanvasBlobResourceMaterializer> materializers,
      CanvasFunctionWorkStore workStore,
      CanvasFunctionRuntimeProperties properties,
      @Qualifier("canvasFunctionHeartbeatScheduler") ScheduledExecutorService heartbeatScheduler) {
    this.runRepository = runRepository;
    this.catalogSource = catalogSource;
    this.stateCodec = stateCodec;
    this.transactions = transactions;
    this.blobAccess = blobAccess;
    this.materializers = materializers;
    this.workStore = workStore;
    this.properties = properties;
    this.heartbeatScheduler = heartbeatScheduler;
  }

  public void run(ClaimedRun claim) {
    Execution execution = new Execution(claim);
    executions.add(execution);
    ScheduledFuture<?> heartbeat = null;
    try {
      CanvasFunctionFrozenRun frozen = stateCodec.decode(claim.run().stateJson());
      execution.submitted = frozen.submitted();
      UUID canvasId = frozen.canvasId();
      if (!checkActor(claim, canvasId)) {
        return;
      }
      long heartbeatMillis = properties.getHeartbeatIntervalMillis();
      heartbeat =
          heartbeatScheduler.scheduleWithFixedDelay(
              () -> renew(execution, canvasId),
              heartbeatMillis,
              heartbeatMillis,
              TimeUnit.MILLISECONDS);
      if (frozen.submitState() == CanvasFunctionSubmitState.SUBMITTING) {
        // 提交意图已持久化但结果不明：绝不重新提交，退出自动调度等待人工核查。
        throw new CanvasFunctionUnknownException(AMBIGUOUS_SUBMISSION);
      }
      execute(execution, frozen);
    } catch (Exception error) {
      // 只把可恢复的 Exception 收敛为有界公开状态；Error（如 OOM）必须原样向调用方传播，
      // 绝不能伪装成业务 FAILED 掩盖进程级故障。
      converge(execution, error);
    } finally {
      if (heartbeat != null) {
        heartbeat.cancel(false);
      }
      executions.remove(execution);
    }
  }

  /**
   * 停机移交：归还正在执行的 Run 并中断其本地线程，由接手的节点继续。
   *
   * <p>准备与结果查询阶段的 Run 会立即归还；跳过外部提交窗口内的 Run，因为中断会让提交结果不明，调用方在停机期限内重复调用，提交确认后的下一次调用再移交它。
   */
  public void handover() {
    for (Execution execution : executions) {
      if (execution.abandon()) {
        release(execution.claim);
        execution.thread.interrupt();
      }
    }
  }

  private void release(ClaimedRun claim) {
    try {
      workStore.reschedule(claim, Duration.ZERO);
    } catch (RuntimeException error) {
      log.warn(
          "cannot return Canvas Function claim nodeId={} requestId={} during handover;"
              + " it remains until lease expiry",
          claim.nodeId(),
          claim.requestId(),
          error);
    }
  }

  /**
   * 在当前目录租用中执行，租用持有整个 prepare/submit/query/checkpoint/complete 期间。
   *
   * <p>只使用持久化 Actor 的原插件配置。尚未提交的 Run 还要求完整定义一致；已提交的 Run 只查询原任务，绝不重新提交。
   */
  private void execute(Execution execution, CanvasFunctionFrozenRun frozen) {
    ClaimedRun claim = execution.claim;
    try (PluginCanvasFunctionCatalogSource.Lease lease = acquire(claim, frozen)) {
      CanvasFunctionCatalog.RegisteredFunction registered =
          frozen.submitted()
              ? lease
                  .catalog()
                  .find(frozen.binding().definition().name())
                  .filter(entry -> frozen.binding().samePluginConfiguration(lease.bind(entry)))
                  .orElseThrow(CanvasFunctionWorker::originalPluginUnavailable)
              : requireUnchanged(lease, claim, frozen);
      if (registered == null) {
        return;
      }
      try {
        registered.requireAvailable();
      } catch (RuntimeException unavailable) {
        if (frozen.submitted()) {
          throw originalPluginUnavailable();
        }
        throw unavailable;
      }
      CanvasFunctionExecutionContextImpl context =
          new CanvasFunctionExecutionContextImpl(
              runRepository,
              transactions,
              blobAccess,
              materializers,
              claim,
              execution.ownershipLost,
              frozen);
      if (!frozen.submitted()) {
        prepare(registered, context, execution)
            .ifPresent(submission -> submit(context, execution, submission));
      }
      CanvasFunctionFrozenRun current = context.currentRun();
      requireRunningAccess(execution, current.canvasId());
      List<UUID> result = List.copyOf(registered.adapter().execute(context, current));
      execution.requireOwnership();
      if (!result.equals(current.outputResourceIds())) {
        throw new IllegalArgumentException(
            "adapter result must equal the frozen output plan, in order");
      }
      transactions.completeSuccess(context.currentRun(), claim.leaseToken(), result);
    }
  }

  /** 准备阶段还没有创建外部任务，普通异常一律表示未提交；原始原因可能含远端内容，只记录类型。 */
  private Optional<CanvasFunctionSubmission> prepare(
      CanvasFunctionCatalog.RegisteredFunction registered,
      CanvasFunctionExecutionContextImpl context,
      Execution execution) {
    try {
      return registered.adapter().prepare(context, context.currentRun());
    } catch (CanvasFunctionInternalCancellation cancellation) {
      throw cancellation;
    } catch (Exception failure) {
      if (!execution.ownershipLost.get()) {
        log.warn(
            "Canvas Function preparation failed nodeId={} requestId={} type={}",
            execution.claim.nodeId(),
            execution.claim.requestId(),
            failure.getClass().getSimpleName());
      }
      throw new CanvasFunctionFailedException(PREPARATION_FAILED);
    }
  }

  /** 先持久化提交意图，再创建外部任务并落库任务身份；期间不接受停机移交。 */
  private void submit(
      CanvasFunctionExecutionContextImpl context,
      Execution execution,
      CanvasFunctionSubmission submission) {
    execution.beginSubmission();
    try {
      context.replace(transactions.beginSubmit(context.currentRun(), execution.claim.leaseToken()));
      context.replace(createTask(context.currentRun(), execution, submission));
      execution.submitted = true;
    } finally {
      execution.endSubmission();
    }
  }

  /**
   * SUBMITTING 已落库后进入外部提交与确认窗口：除非是内部 CAS 取消或进程级 Error，任何未明确证明未提交的异常都必须收敛为 UNKNOWN，禁止回退成可重提的 FAILED。
   *
   * <p>任务创建后立即落库，不先检查本地所有权：写入由租约令牌保护，跳过它只会丢失任务身份。
   */
  private CanvasFunctionFrozenRun createTask(
      CanvasFunctionFrozenRun submitting,
      Execution execution,
      CanvasFunctionSubmission submission) {
    ClaimedRun claim = execution.claim;
    try {
      requireRunningAccess(execution, submitting.canvasId());
      return transactions.confirmSubmitted(submitting, submission.submit(), claim.leaseToken());
    } catch (CanvasFunctionUnknownException
        | CanvasFunctionFailedException
        | CanvasFunctionInternalCancellation passthrough) {
      throw passthrough;
    } catch (Exception error) {
      log.warn(
          "Canvas Function submission outcome ambiguous nodeId={} requestId={} type={}",
          claim.nodeId(),
          claim.requestId(),
          error.getClass().getSimpleName());
      throw new CanvasFunctionUnknownException(AMBIGUOUS_SUBMISSION);
    }
  }

  /** 未提交的 Run 遇到函数被移除或定义变化时直接失败，并给出可操作的说明。 */
  private CanvasFunctionCatalog.RegisteredFunction requireUnchanged(
      PluginCanvasFunctionCatalogSource.Lease lease,
      ClaimedRun claim,
      CanvasFunctionFrozenRun frozen) {
    try {
      return lease.require(frozen.binding());
    } catch (IllegalStateException changed) {
      fail(claim, CATALOG_CHANGED);
      return null;
    }
  }

  /** 把执行异常写成公开状态；失去所有权后的异常只是本地停止的结果，不写回也不告警。 */
  private void converge(Execution execution, Exception error) {
    ClaimedRun claim = execution.claim;
    if (execution.ownershipLost.get()) {
      log.debug(
          "Canvas Function worker stopped after losing ownership nodeId={} requestId={}",
          claim.nodeId(),
          claim.requestId());
      return;
    }
    switch (error) {
      case CanvasFunctionUnknownException unknown -> {
        log.warn(
            "Canvas Function reported unknown outcome nodeId={} requestId={}",
            claim.nodeId(),
            claim.requestId());
        markUnknown(claim, unknown.getMessage());
      }
      case CanvasFunctionFailedException failed -> fail(claim, failed.getMessage());
      case CanvasFunctionInternalCancellation ignored -> {
        var frozen = stateCodec.decode(claim.run().stateJson());
        transactions.stopIfRevoked(frozen.canvasId(), claim.nodeId(), claim.requestId());
        log.debug(
            "Canvas Function worker stopped after CAS cancellation nodeId={} requestId={}",
            claim.nodeId(),
            claim.requestId());
      }
      default -> {
        log.warn(
            "Canvas Function worker failed nodeId={} requestId={} type={}",
            claim.nodeId(),
            claim.requestId(),
            error.getClass().getSimpleName());
        if (execution.submitted) {
          // 普通异常只说明没取回结果，不能当作任务失败；人工恢复后继续取回。
          markUnknown(claim, UNREADABLE_RESULT);
        } else {
          fail(claim, PUBLIC_FAILURE);
        }
      }
    }
  }

  private void markUnknown(ClaimedRun claim, String reason) {
    try {
      transactions.markUnknown(claim.nodeId(), claim.requestId(), claim.leaseToken(), reason);
    } catch (CanvasFunctionInternalCancellation cancellation) {
      log.debug(
          "Canvas Function worker stopped after CAS cancellation nodeId={} requestId={}",
          claim.nodeId(),
          claim.requestId());
    }
  }

  private void fail(ClaimedRun claim, String error) {
    try {
      transactions.failIfRunning(claim.nodeId(), claim.requestId(), claim.leaseToken(), error);
    } catch (CanvasFunctionInternalCancellation cancellation) {
      log.debug(
          "Canvas Function worker stopped after CAS cancellation nodeId={} requestId={}",
          claim.nodeId(),
          claim.requestId());
    }
  }

  private void requireRunningAccess(Execution execution, UUID canvasId) {
    ClaimedRun claim = execution.claim;
    execution.requireOwnership();
    if (!runRepository.ownsRunningRequest(
            canvasId, claim.nodeId(), claim.requestId(), claim.leaseToken())
        || !checkActor(claim, canvasId)) {
      throw new CanvasFunctionInternalCancellation("Canvas Function can no longer run");
    }
  }

  private boolean checkActor(ClaimedRun claim, UUID canvasId) {
    if (transactions.actorEligible(canvasId, claim.run())) {
      return true;
    }
    transactions.stopIfRevoked(canvasId, claim.nodeId(), claim.requestId());
    return false;
  }

  private PluginCanvasFunctionCatalogSource.Lease acquire(
      ClaimedRun claim, CanvasFunctionFrozenRun frozen) {
    try {
      return catalogSource.acquire(claim.run().actorUserId(), frozen.binding().pluginId());
    } catch (RuntimeException unavailable) {
      if (frozen.submitted()) {
        throw originalPluginUnavailable();
      }
      throw unavailable;
    }
  }

  private static CanvasFunctionUnknownException originalPluginUnavailable() {
    return new CanvasFunctionUnknownException(
        "Original Canvas Function plugin configuration is unavailable; verify the external result manually");
  }

  private void renew(Execution execution, UUID canvasId) {
    AtomicBoolean ownershipLost = execution.ownershipLost;
    if (ownershipLost.get()) {
      return;
    }
    ClaimedRun claim = execution.claim;
    try {
      if (!checkActor(claim, canvasId)
          || !workStore.renew(claim, Duration.ofMillis(properties.getLeaseDurationMillis()))) {
        ownershipLost.set(true);
      }
    } catch (RuntimeException error) {
      ownershipLost.set(true);
      log.warn(
          "Canvas Function heartbeat failed nodeId={} requestId={} type={}",
          claim.nodeId(),
          claim.requestId(),
          error.getClass().getSimpleName());
    }
  }

  /** 一次本地执行；外部提交窗口与停机移交互斥。 */
  private static final class Execution {

    private final ClaimedRun claim;
    private final Thread thread = Thread.currentThread();
    private final AtomicBoolean ownershipLost = new AtomicBoolean();
    private boolean submitted;
    private boolean submitting;

    private Execution(ClaimedRun claim) {
      this.claim = claim;
    }

    /** 从提交意图落库到确认期间不能放弃，否则无法判断外部任务是否已创建。 */
    private synchronized void beginSubmission() {
      requireOwnership();
      submitting = true;
    }

    private synchronized void endSubmission() {
      submitting = false;
    }

    /** 放弃所有权；已失去所有权或仍在外部提交窗口内时返回 false。 */
    private synchronized boolean abandon() {
      return !submitting && ownershipLost.compareAndSet(false, true);
    }

    private void requireOwnership() {
      if (ownershipLost.get()) {
        throw new CanvasFunctionInternalCancellation("Canvas Function lease was lost");
      }
    }
  }
}
