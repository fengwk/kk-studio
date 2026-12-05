package fun.fengwk.kkstudio.canvas.infra.function;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionNotSubmittedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 执行一个 frozen run，checkpoint 与 terminal 都通过短事务 CAS + canvas version/patch 收敛。 */
@Component
@Slf4j
public class CanvasFunctionWorker {

  private static final String PUBLIC_FAILURE = "Function execution failed";
  private static final String CATALOG_CHANGED =
      "Function is no longer available or its definition changed; start it again";
  private static final String AMBIGUOUS_SUBMISSION =
      "external submission outcome is unknown; manual verification required";

  private final PostgresqlCanvasFunctionRunRepository runRepository;
  private final PluginCanvasFunctionCatalogSource catalogSource;
  private final CanvasFunctionRunStateCodec stateCodec;
  private final CanvasFunctionRunTransactions transactions;
  private final PlatformCanvasFunctionBlobAccess blobAccess;
  private final ObjectProvider<CanvasBlobResourceMaterializer> materializers;
  private final CanvasFunctionWorkStore workStore;
  private final CanvasFunctionRuntimeProperties properties;
  private final ScheduledExecutorService heartbeatScheduler;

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
    AtomicBoolean ownershipLost = new AtomicBoolean();
    long heartbeatMillis = properties.getHeartbeatIntervalMillis();
    ScheduledFuture<?> heartbeat =
        heartbeatScheduler.scheduleWithFixedDelay(
            () -> renew(claim, ownershipLost),
            heartbeatMillis,
            heartbeatMillis,
            TimeUnit.MILLISECONDS);
    try {
      CanvasFunctionFrozenRun frozen = stateCodec.decode(claim.run().stateJson());
      if (frozen.submitState() == CanvasFunctionSubmitState.SUBMITTING) {
        // 提交意图已持久化但结果不明：绝不重新提交，退出自动调度等待人工核查。
        markUnknownIfOwned(claim, ownershipLost, AMBIGUOUS_SUBMISSION);
        return;
      }
      execute(claim, ownershipLost, frozen);
    } catch (CanvasFunctionUnknownException unknown) {
      log.warn(
          "Canvas Function reported unknown outcome nodeId={} requestId={}",
          claim.nodeId(),
          claim.requestId());
      markUnknownIfOwned(claim, ownershipLost, unknown.getMessage());
    } catch (CanvasFunctionNotSubmittedException notSubmitted) {
      failIfOwned(claim, ownershipLost, "External task was not created");
    } catch (CanvasFunctionInternalCancellation cancellation) {
      log.debug(
          "Canvas Function worker stopped after CAS cancellation nodeId={} requestId={}",
          claim.nodeId(),
          claim.requestId());
    } catch (Exception error) {
      // 只把可恢复的 Exception 收敛为有界公开失败；Error（如 OOM）必须原样向调用方传播，
      // 绝不能伪装成业务 FAILED 掩盖进程级故障。
      log.warn(
          "Canvas Function worker failed nodeId={} requestId={} type={}",
          claim.nodeId(),
          claim.requestId(),
          error.getClass().getSimpleName());
      failIfOwned(claim, ownershipLost, PUBLIC_FAILURE);
    } finally {
      heartbeat.cancel(false);
    }
  }

  /**
   * 在当前目录租用中执行，租用持有整个 submit/query/checkpoint/complete 期间。
   *
   * <p>尚未提交的 Run 要求函数定义与冻结定义一致，否则失败、不发出外部请求；已提交的 Run 只需同名函数仍存在，用于继续查询外部任务结果，绝不重新提交。
   */
  private void execute(
      ClaimedRun claim, AtomicBoolean ownershipLost, CanvasFunctionFrozenRun frozen) {
    // Canvas Run persistence does not yet store its initiating actor (K2 owns that migration).
    // Host-only acquisition keeps builtin functions available and fails closed for user plugins.
    try (PluginCanvasFunctionCatalogSource.Lease lease = catalogSource.acquire()) {
      CanvasFunctionCatalog.RegisteredFunction registered =
          frozen.submitted()
              ? lease
                  .catalog()
                  .find(frozen.binding().definition().name())
                  .orElseThrow(
                      () ->
                          new CanvasFunctionUnknownException(
                              "Canvas Function was removed after submission; verify the external"
                                  + " result manually"))
              : requireUnchanged(lease, claim, ownershipLost, frozen);
      if (registered == null) {
        return;
      }
      registered.requireAvailable();
      CanvasFunctionExecutionContextImpl context =
          new CanvasFunctionExecutionContextImpl(
              runRepository, transactions, blobAccess, materializers, claim, ownershipLost, frozen);
      CanvasFunctionFrozenRun current = frozen;
      if (!current.submitted()) {
        current = transactions.beginSubmit(current, claim.leaseToken());
        context.replace(current);
        current = submitAndConfirm(registered, context, current, claim, ownershipLost);
        context.replace(current);
      }
      if (!runRepository.ownsRunningRequest(
          current.canvasId(), claim.nodeId(), claim.requestId(), claim.leaseToken())) {
        throw new CanvasFunctionInternalCancellation("Canvas Function lease was lost");
      }
      List<UUID> result = List.copyOf(registered.adapter().execute(context, current));
      requireOwnership(ownershipLost);
      if (!result.equals(current.outputResourceIds())) {
        throw new IllegalArgumentException(
            "adapter result must equal the frozen output plan, in order");
      }
      transactions.completeSuccess(context.currentRun(), claim.leaseToken(), result);
    }
  }

  /**
   * SUBMITTING 已落库后进入外部提交与确认窗口：除非是内部 CAS 取消或进程级 Error，任何未明确证明未提交的异常都必须收敛为 UNKNOWN，禁止回退成可重提的 FAILED。
   */
  private CanvasFunctionFrozenRun submitAndConfirm(
      CanvasFunctionCatalog.RegisteredFunction registered,
      CanvasFunctionExecutionContextImpl context,
      CanvasFunctionFrozenRun submitting,
      ClaimedRun claim,
      AtomicBoolean ownershipLost) {
    try {
      registered.adapter().submit(context, submitting);
      requireOwnership(ownershipLost);
      return transactions.confirmSubmitted(context.currentRun(), claim.leaseToken());
    } catch (CanvasFunctionUnknownException
        | CanvasFunctionNotSubmittedException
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
      AtomicBoolean ownershipLost,
      CanvasFunctionFrozenRun frozen) {
    try {
      return lease.require(frozen.binding());
    } catch (IllegalStateException changed) {
      failIfOwned(claim, ownershipLost, CATALOG_CHANGED);
      return null;
    }
  }

  private void markUnknownIfOwned(ClaimedRun claim, AtomicBoolean ownershipLost, String reason) {
    if (ownershipLost.get()) {
      return;
    }
    try {
      transactions.markUnknown(claim.nodeId(), claim.requestId(), claim.leaseToken(), reason);
    } catch (CanvasFunctionInternalCancellation cancellation) {
      log.debug(
          "Canvas Function worker stopped after CAS cancellation nodeId={} requestId={}",
          claim.nodeId(),
          claim.requestId());
    }
  }

  private void failIfOwned(ClaimedRun claim, AtomicBoolean ownershipLost, String error) {
    if (ownershipLost.get()) {
      return;
    }
    try {
      transactions.failIfRunning(claim.nodeId(), claim.requestId(), claim.leaseToken(), error);
    } catch (CanvasFunctionInternalCancellation cancellation) {
      log.debug(
          "Canvas Function worker stopped after CAS cancellation nodeId={} requestId={}",
          claim.nodeId(),
          claim.requestId());
    }
  }

  private void renew(ClaimedRun claim, AtomicBoolean ownershipLost) {
    if (ownershipLost.get()) {
      return;
    }
    try {
      if (!workStore.renew(claim, Duration.ofMillis(properties.getLeaseDurationMillis()))) {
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

  private static void requireOwnership(AtomicBoolean ownershipLost) {
    if (ownershipLost.get()) {
      throw new CanvasFunctionInternalCancellation("Canvas Function lease was lost");
    }
  }
}
