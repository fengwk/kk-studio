package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFailedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenOutput;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmission;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.ClaimedRun;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.testing.TestCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** worker heartbeat 续租、准备与两阶段提交流程、SUBMITTING 崩溃恢复与 UNKNOWN 收敛验证。 */
class CanvasFunctionWorkerHeartbeatTest {

  private static final Instant NOW = Instant.parse("2026-02-03T04:05:06.123Z");
  private static final Map<String, Object> TASK = Map.of("jobId", "job-1");

  /** 先准备，再依次持久化 SUBMITTING、创建外部任务、与任务身份一起持久化 SUBMITTED，最后查询结果并完成。 */
  @Test
  void persistsIntentBeforeSubmittingAndTaskIdentityBeforeQuerying() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.PENDING);
    when(fixture.workStore.renew(any(), any())).thenReturn(true);
    when(fixture.transactions.beginSubmit(any(), eq(fixture.claim.leaseToken())))
        .thenReturn(fixture.frozenSubmitting);
    when(fixture.submission.submit()).thenReturn(TASK);
    when(fixture.transactions.confirmSubmitted(any(), any(), eq(fixture.claim.leaseToken())))
        .thenReturn(fixture.frozenSubmitted);
    when(fixture.adapter.execute(any(), any())).thenReturn(List.of(fixture.targetResourceId));

    try {
      fixture.worker.run(fixture.claim);

      InOrder order = inOrder(fixture.adapter, fixture.transactions, fixture.submission);
      order.verify(fixture.adapter).prepare(any(), eq(fixture.frozen));
      order.verify(fixture.transactions).beginSubmit(fixture.frozen, fixture.claim.leaseToken());
      order.verify(fixture.submission).submit();
      order
          .verify(fixture.transactions)
          .confirmSubmitted(fixture.frozenSubmitting, TASK, fixture.claim.leaseToken());
      order.verify(fixture.adapter).execute(any(), eq(fixture.frozenSubmitted));
      order
          .verify(fixture.transactions)
          .completeSuccess(
              any(), eq(fixture.claim.leaseToken()), eq(List.of(fixture.targetResourceId)));
    } finally {
      fixture.close();
    }
  }

  /** 提交期间续租失败只影响本地执行；任务已创建时仍要尝试落库，由租约令牌决定写入是否有效。 */
  @Test
  void taskIdentityIsPersistedEvenWhenTheHeartbeatFailedDuringSubmission() {
    try (Fixture fixture = new Fixture(CanvasFunctionSubmitState.PENDING)) {
      CountDownLatch submitting = new CountDownLatch(1);
      CountDownLatch heartbeatFailed = new CountDownLatch(1);
      when(fixture.workStore.renew(any(), any()))
          .thenAnswer(
              invocation -> {
                if (submitting.getCount() > 0) {
                  return true;
                }
                heartbeatFailed.countDown();
                throw new IllegalStateException("transient database failure");
              });
      when(fixture.transactions.beginSubmit(any(), eq(fixture.claim.leaseToken())))
          .thenReturn(fixture.frozenSubmitting);
      when(fixture.submission.submit())
          .thenAnswer(
              invocation -> {
                submitting.countDown();
                assertTrue(heartbeatFailed.await(5, TimeUnit.SECONDS));
                // 单线程调度器：空任务完成说明失败的续租已处理完。
                fixture.scheduler.submit(() -> {}).get(5, TimeUnit.SECONDS);
                return TASK;
              });
      when(fixture.transactions.confirmSubmitted(any(), any(), eq(fixture.claim.leaseToken())))
          .thenReturn(fixture.frozenSubmitted);

      fixture.worker.run(fixture.claim);

      verify(fixture.transactions)
          .confirmSubmitted(fixture.frozenSubmitting, TASK, fixture.claim.leaseToken());
      verify(fixture.adapter, never()).execute(any(), any());
      verify(fixture.transactions, never()).markUnknown(any(), any(), any(), any());
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
    }
  }

  /** prepare 写入 checkpoint 后，beginSubmit 必须使用 context 中最新的 Run 快照。 */
  @Test
  void beginSubmitUsesLatestSnapshotAfterPrepareCheckpoint() {
    try (Fixture fixture = new Fixture(CanvasFunctionSubmitState.PENDING)) {
      when(fixture.workStore.renew(any(), any())).thenReturn(true);
      var prepared =
          new CanvasFunctionFrozenRun(
              fixture.frozen.canvasId(),
              fixture.frozen.spaceId(),
              fixture.frozen.nodeId(),
              fixture.frozen.nodeName(),
              fixture.frozen.requestId(),
              fixture.frozen.binding(),
              fixture.frozen.args(),
              fixture.frozen.manifest(),
              fixture.frozen.outputs(),
              fixture.frozen.submitState(),
              "UPLOADS_READY",
              Map.of("uploadId", "u-1"));
      when(fixture.transactions.checkpoint(any(), any(), any(), any(), eq("UPLOADS_READY"), any()))
          .thenReturn(prepared);
      when(fixture.adapter.prepare(any(), any()))
          .thenAnswer(
              invocation -> {
                invocation
                    .<CanvasFunctionExecutionContext>getArgument(0)
                    .checkpoint("UPLOADS_READY", Map.of("uploadId", "u-1"));
                return Optional.of(fixture.submission);
              });
      when(fixture.transactions.beginSubmit(prepared, fixture.claim.leaseToken()))
          .thenReturn(fixture.frozenSubmitting);
      when(fixture.transactions.confirmSubmitted(any(), any(), eq(fixture.claim.leaseToken())))
          .thenReturn(fixture.frozenSubmitted);
      when(fixture.adapter.execute(any(), any())).thenReturn(List.of(fixture.targetResourceId));

      fixture.worker.run(fixture.claim);

      verify(fixture.transactions).beginSubmit(prepared, fixture.claim.leaseToken());
    }
  }

  /** 准备阶段普通异常写 FAILED，公开原因为固定文案，不进入外部提交窗口。 */
  @Test
  void preparationFailureUsesFixedReasonAndSkipsSubmitWindow() {
    try (Fixture fixture = new Fixture(CanvasFunctionSubmitState.PENDING)) {
      when(fixture.workStore.renew(any(), any())).thenReturn(true);
      doThrow(new IllegalStateException("upload provider internal error"))
          .when(fixture.adapter)
          .prepare(any(), any());

      fixture.worker.run(fixture.claim);

      verify(fixture.transactions)
          .failIfRunning(
              fixture.claim.nodeId(),
              fixture.claim.requestId(),
              fixture.claim.leaseToken(),
              "Function preparation failed; nothing was submitted");
      verify(fixture.transactions, never()).beginSubmit(any(), any());
      verify(fixture.transactions, never()).markUnknown(any(), any(), any(), any());
    }
  }

  /** 如果 Run 以 SUBMITTING 状态恢复，Worker 绝不准备或提交，而是直接收敛为 UNKNOWN 等待人工核查。 */
  @Test
  void resumedSubmittingRunConvergesDirectlyToUnknownWithoutCallingSubmit() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTING);
    when(fixture.workStore.renew(any(), any())).thenReturn(true);

    try {
      fixture.worker.run(fixture.claim);
      verify(fixture.adapter, never()).prepare(any(), any());
      verify(fixture.submission, never()).submit();
      verify(fixture.adapter, never()).execute(any(), any());
      verify(fixture.transactions)
          .markUnknown(
              fixture.claim.nodeId(),
              fixture.claim.requestId(),
              fixture.claim.leaseToken(),
              "external submission outcome is unknown; manual verification required");
    } finally {
      fixture.close();
    }
  }

  /** 提交结果不明的恢复运行若写 UNKNOWN 失败，保持原状等待下次领取，不能改写成可重新提交的 FAILED。 */
  @Test
  void resumedSubmittingRunNeverFallsBackToFailedWhenMarkingUnknownFails() {
    try (Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTING)) {
      IllegalStateException transientFailure = new IllegalStateException("database unavailable");
      when(fixture.transactions.markUnknown(any(), any(), any(), any()))
          .thenThrow(transientFailure);

      IllegalStateException propagated =
          assertThrows(IllegalStateException.class, () -> fixture.worker.run(fixture.claim));

      assertSame(transientFailure, propagated);
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
      verify(fixture.adapter, never()).prepare(any(), any());
      verify(fixture.submission, never()).submit();
    }
  }

  /** 恢复已提交任务时不能等首次异步 heartbeat 才检查所有权。 */
  @Test
  void resumedSubmittedRunChecksOwnershipBeforeExecute() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
    when(fixture.runRepository.ownsRunningRequest(any(), any(), any(), any())).thenReturn(false);
    try {
      fixture.worker.run(fixture.claim);
      verify(fixture.adapter, never()).prepare(any(), any());
      verify(fixture.submission, never()).submit();
      verify(fixture.adapter, never()).execute(any(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
    } finally {
      fixture.close();
    }
  }

  /** 原 Actor 插件不可用时，已提交的持久化任务只能收敛为 UNKNOWN，不能重提或执行。 */
  @Test
  void resumedSubmittedRunWithUnavailableActorPluginConvergesToUnknown() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED, "test.plugin");
    when(fixture.workStore.renew(any(), any())).thenReturn(true);
    doThrow(new IllegalStateException("persisted Actor plugin is unavailable"))
        .when(fixture.catalogSource)
        .acquire(fixture.claim.run().actorUserId(), fixture.frozen.binding().pluginId());

    try {
      fixture.worker.run(fixture.claim);
      verify(fixture.catalogSource)
          .acquire(fixture.claim.run().actorUserId(), fixture.frozen.binding().pluginId());
      verify(fixture.transactions)
          .markUnknown(
              fixture.claim.nodeId(),
              fixture.claim.requestId(),
              fixture.claim.leaseToken(),
              "Original Canvas Function plugin configuration is unavailable; verify the external result manually");
      verify(fixture.adapter, never()).prepare(any(), any());
      verify(fixture.submission, never()).submit();
      verify(fixture.adapter, never()).execute(any(), any());
      verify(fixture.transactions, never()).beginSubmit(any(), any());
      verify(fixture.transactions, never()).confirmSubmitted(any(), any(), any());
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
    } finally {
      fixture.close();
    }
  }

  /** adapter 抛出 CanvasFunctionUnknownException 时 Worker 收敛为 UNKNOWN。 */
  @Test
  void adapterUnknownExceptionConvergesToUnknownStatus() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
    when(fixture.workStore.renew(any(), any())).thenReturn(true);
    doThrow(new CanvasFunctionUnknownException("external task timeout"))
        .when(fixture.adapter)
        .execute(any(), any());

    try {
      fixture.worker.run(fixture.claim);
      verify(fixture.transactions)
          .markUnknown(
              fixture.claim.nodeId(),
              fixture.claim.requestId(),
              fixture.claim.leaseToken(),
              "external task timeout");
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
    } finally {
      fixture.close();
    }
  }

  /** 阻塞 adapter 运行期间 heartbeat 会 renew，完成后仍使用同一 token 写 terminal。 */
  @Test
  void heartbeatRenewsWhileBlockingAdapterRuns() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
    when(fixture.workStore.renew(any(), any()))
        .thenAnswer(
            ignored -> {
              fixture.renewed.countDown();
              return true;
            });
    when(fixture.adapter.execute(any(), any()))
        .thenAnswer(
            ignored -> {
              assertTrue(fixture.renewed.await(5, TimeUnit.SECONDS));
              return List.of(fixture.targetResourceId);
            });

    try {
      fixture.worker.run(fixture.claim);
      assertTrue(fixture.renewed.await(5, TimeUnit.SECONDS));
      verify(fixture.transactions)
          .completeSuccess(
              fixture.frozen, fixture.claim.leaseToken(), List.of(fixture.targetResourceId));
    } finally {
      fixture.close();
    }
  }

  /** heartbeat 返回 false 表示 ownership 已丢失；adapter 即使随后返回也不能 checkpoint/terminal。 */
  @Test
  void heartbeatLossCancelsCheckpointAndTerminalWrite() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
    when(fixture.workStore.renew(any(), any()))
        .thenAnswer(
            ignored -> {
              fixture.renewed.countDown();
              return false;
            });
    when(fixture.adapter.execute(any(), any()))
        .thenAnswer(
            invocation -> {
              CanvasFunctionExecutionContext context = invocation.getArgument(0);
              assertTrue(fixture.ownershipLost.await(5, TimeUnit.SECONDS));
              assertThrows(
                  CanvasFunctionInternalCancellation.class,
                  () -> context.checkpoint("LATE", Map.of("jobId", "late")));
              return List.of(fixture.targetResourceId);
            });

    try {
      try (var workerExecutor = Executors.newSingleThreadExecutor()) {
        var future = workerExecutor.submit(() -> fixture.worker.run(fixture.claim));
        assertTrue(fixture.renewed.await(5, TimeUnit.SECONDS));
        fixture.scheduler.execute(fixture.ownershipLost::countDown);
        future.get(5, TimeUnit.SECONDS);
      }
      verify(fixture.transactions, never())
          .checkpoint(any(), any(), any(UUID.class), any(UUID.class), anyString(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
    } finally {
      fixture.close();
    }
  }

  /** heartbeat 存储异常与 renew=false 同义：立即丢 ownership，旧 worker 不写终态。 */
  @Test
  void heartbeatExceptionCancelsTerminalWrite() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
    when(fixture.workStore.renew(any(), any()))
        .thenAnswer(
            ignored -> {
              fixture.renewed.countDown();
              throw new IllegalStateException("database unavailable");
            });
    when(fixture.adapter.execute(any(), any()))
        .thenAnswer(
            invocation -> {
              CanvasFunctionExecutionContext context = invocation.getArgument(0);
              assertTrue(fixture.ownershipLost.await(5, TimeUnit.SECONDS));
              assertThrows(
                  CanvasFunctionInternalCancellation.class,
                  () -> context.checkpoint("LATE", Map.of("jobId", "late")));
              return List.of(fixture.targetResourceId);
            });

    try {
      try (var workerExecutor = Executors.newSingleThreadExecutor()) {
        var future = workerExecutor.submit(() -> fixture.worker.run(fixture.claim));
        assertTrue(fixture.renewed.await(5, TimeUnit.SECONDS));
        fixture.scheduler.execute(fixture.ownershipLost::countDown);
        future.get(5, TimeUnit.SECONDS);
      }
      verify(fixture.transactions, never())
          .checkpoint(any(), any(), any(UUID.class), any(UUID.class), anyString(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
    } finally {
      fixture.close();
    }
  }

  /** 停机移交归还 claim 失败时，Run 保持原状等待租约到期；随后的本地中断不会写成任何终态。 */
  @Test
  void failedHandoverReleaseLeavesTheRunToLeaseExpiry() throws Exception {
    try (Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
        var workerExecutor = Executors.newSingleThreadExecutor()) {
      CountDownLatch querying = new CountDownLatch(1);
      when(fixture.adapter.execute(any(), any()))
          .thenAnswer(
              ignored -> {
                querying.countDown();
                try {
                  Thread.sleep(Duration.ofMinutes(1));
                  return List.of(fixture.targetResourceId);
                } catch (InterruptedException interrupted) {
                  throw new IllegalStateException("polling was interrupted", interrupted);
                }
              });
      doThrow(new IllegalStateException("database unavailable"))
          .when(fixture.workStore)
          .reschedule(any(), any());
      var running = workerExecutor.submit(() -> fixture.worker.run(fixture.claim));
      assertTrue(querying.await(5, TimeUnit.SECONDS));

      fixture.worker.handover();

      running.get(5, TimeUnit.SECONDS);
      verify(fixture.workStore).reschedule(fixture.claim, Duration.ZERO);
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
      verify(fixture.transactions, never()).markUnknown(any(), any(), any(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
    }
  }

  /** 没有外部提交的本地函数不写提交状态；执行异常时记为失败，公开原因为固定文案。 */
  @Test
  void localFunctionFailureUsesFencedPublicFailureTransition() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.PENDING);
    when(fixture.adapter.prepare(any(), any())).thenReturn(Optional.empty());
    when(fixture.workStore.renew(any(), any())).thenReturn(true);
    doThrow(new IllegalStateException("provider")).when(fixture.adapter).execute(any(), any());

    try {
      fixture.worker.run(fixture.claim);
      verify(fixture.transactions)
          .failIfRunning(
              fixture.claim.nodeId(),
              fixture.claim.requestId(),
              fixture.claim.leaseToken(),
              "Function execution failed");
      verify(fixture.transactions, never()).beginSubmit(any(), any());
      verify(fixture.transactions, never()).confirmSubmitted(any(), any(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
      verify(fixture.transactions, never()).markUnknown(any(), any(), any(), any());
    } finally {
      fixture.close();
    }
  }

  /** 外部任务已经存在时，查询前、查询中或写回时的普通异常都只说明没取回结果，恢复后继续取回。 */
  @ParameterizedTest
  @ValueSource(strings = {"eligibility", "ownership", "execute", "result", "complete"})
  void ordinaryFailureNeverFailsARunWithAnExternalTask(String failurePoint) {
    try (Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED)) {
      when(fixture.workStore.renew(any(), any())).thenReturn(true);
      when(fixture.adapter.execute(any(), any())).thenReturn(List.of(fixture.targetResourceId));
      IllegalStateException failure = new IllegalStateException("private detail");
      switch (failurePoint) {
        case "eligibility" -> when(fixture.transactions.actorEligible(any(), any()))
            .thenThrow(failure);
        case "ownership" -> when(fixture.runRepository.ownsRunningRequest(
                any(), any(), any(), any()))
            .thenThrow(failure);
        case "execute" -> when(fixture.adapter.execute(any(), any())).thenThrow(failure);
        case "result" -> when(fixture.adapter.execute(any(), any())).thenReturn(List.of());
        case "complete" -> doThrow(failure)
            .when(fixture.transactions)
            .completeSuccess(any(), any(), any());
        default -> throw new AssertionError(failurePoint);
      }

      fixture.worker.run(fixture.claim);

      verify(fixture.transactions)
          .markUnknown(
              fixture.claim.nodeId(),
              fixture.claim.requestId(),
              fixture.claim.leaseToken(),
              "external task result could not be retrieved; resume to query the original task");
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
    }
  }

  /**
   * Error（进程级故障）不属于「业务失败」：它必须原样向调用方传播，绝不写 FAILED/UNKNOWN/SUCCESS 任何业务终态， 且 finally 一定取消
   * heartbeat，故障进程不能继续续租。
   */
  @Test
  void errorFromAdapterPropagatesWithoutAnyBusinessTerminalWrite() throws Exception {
    Fixture fixture = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
    when(fixture.workStore.renew(any(), any())).thenReturn(true);
    OutOfMemoryError fatal = new OutOfMemoryError("simulated fatal error");
    doThrow(fatal).when(fixture.adapter).execute(any(), any());

    try {
      OutOfMemoryError propagated =
          assertThrows(OutOfMemoryError.class, () -> fixture.worker.run(fixture.claim));
      assertSame(fatal, propagated);
      verify(fixture.transactions, never()).failIfRunning(any(), any(), any(), any());
      verify(fixture.transactions, never()).markUnknown(any(), any(), any(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
      // cancel 之后 heartbeat 不再被调度：清掉已取消的任务后调度队列必须为空。
      fixture.scheduler.purge();
      assertTrue(fixture.scheduler.getQueue().isEmpty());
    } finally {
      fixture.close();
    }
  }

  /**
   * beginSubmit 已推进为 SUBMITTING 且外部提交已开始或完成后，若 submit 或 confirmSubmitted 抛出未证明未提交的异常， 必须收敛为
   * UNKNOWN，绝不能降级为可重提的 FAILED。
   */
  @Test
  void postBeginSubmitAmbiguousFailureConvergesToUnknownInsteadOfFailed() throws Exception {
    // 1. 外部提交已完成后 confirmSubmitted 抛异常 -> UNKNOWN
    Fixture confirmFailure = new Fixture(CanvasFunctionSubmitState.PENDING);
    when(confirmFailure.workStore.renew(any(), any())).thenReturn(true);
    when(confirmFailure.transactions.beginSubmit(any(), eq(confirmFailure.claim.leaseToken())))
        .thenReturn(confirmFailure.frozenSubmitting);
    when(confirmFailure.transactions.confirmSubmitted(
            any(), any(), eq(confirmFailure.claim.leaseToken())))
        .thenThrow(new IllegalStateException("transient database failure"));
    try {
      confirmFailure.worker.run(confirmFailure.claim);
      verify(confirmFailure.submission).submit();
      verify(confirmFailure.transactions)
          .markUnknown(
              confirmFailure.claim.nodeId(),
              confirmFailure.claim.requestId(),
              confirmFailure.claim.leaseToken(),
              "external submission outcome is unknown; manual verification required");
      verify(confirmFailure.transactions, never()).failIfRunning(any(), any(), any(), any());
    } finally {
      confirmFailure.close();
    }

    // 2. 外部提交期间抛普通异常（未证明未提交）-> UNKNOWN
    Fixture submitFailure = new Fixture(CanvasFunctionSubmitState.PENDING);
    when(submitFailure.workStore.renew(any(), any())).thenReturn(true);
    when(submitFailure.transactions.beginSubmit(any(), eq(submitFailure.claim.leaseToken())))
        .thenReturn(submitFailure.frozenSubmitting);
    doThrow(new IllegalStateException("response lost after remote submit"))
        .when(submitFailure.submission)
        .submit();
    try {
      submitFailure.worker.run(submitFailure.claim);
      verify(submitFailure.transactions)
          .markUnknown(
              submitFailure.claim.nodeId(),
              submitFailure.claim.requestId(),
              submitFailure.claim.leaseToken(),
              "external submission outcome is unknown; manual verification required");
      verify(submitFailure.transactions, never()).failIfRunning(any(), any(), any(), any());
    } finally {
      submitFailure.close();
    }

    // 3. beginSubmit 本身失败（外部提交尚未开始）-> 仍可安全收敛为 FAILED
    Fixture preSubmitFailure = new Fixture(CanvasFunctionSubmitState.PENDING);
    when(preSubmitFailure.workStore.renew(any(), any())).thenReturn(true);
    when(preSubmitFailure.transactions.beginSubmit(any(), eq(preSubmitFailure.claim.leaseToken())))
        .thenThrow(new IllegalStateException("pre-submit database failure"));
    try {
      preSubmitFailure.worker.run(preSubmitFailure.claim);
      verify(preSubmitFailure.submission, never()).submit();
      verify(preSubmitFailure.transactions)
          .failIfRunning(
              preSubmitFailure.claim.nodeId(),
              preSubmitFailure.claim.requestId(),
              preSubmitFailure.claim.leaseToken(),
              "Function execution failed");
      verify(preSubmitFailure.transactions, never()).markUnknown(any(), any(), any(), any());
    } finally {
      preSubmitFailure.close();
    }
  }

  /** 提交或查询时确认不会有结果的，统一走带租约围栏的失败写回，并公开原因。 */
  @ParameterizedTest
  @EnumSource(
      value = CanvasFunctionSubmitState.class,
      names = {"PENDING", "SUBMITTED"})
  void confirmedFailureUsesFencedFailureTransition(CanvasFunctionSubmitState submitState) {
    try (Fixture fixture = new Fixture(submitState)) {
      when(fixture.workStore.renew(any(), any())).thenReturn(true);
      String reason = "Seedance generation was not created: JIMENG_PREPARE_FAILED";
      if (submitState == CanvasFunctionSubmitState.PENDING) {
        when(fixture.transactions.beginSubmit(any(), eq(fixture.claim.leaseToken())))
            .thenReturn(fixture.frozenSubmitting);
        doThrow(new CanvasFunctionFailedException(reason)).when(fixture.submission).submit();
      } else {
        doThrow(new CanvasFunctionFailedException(reason))
            .when(fixture.adapter)
            .execute(any(), any());
      }

      fixture.worker.run(fixture.claim);

      verify(fixture.transactions)
          .failIfRunning(
              fixture.claim.nodeId(),
              fixture.claim.requestId(),
              fixture.claim.leaseToken(),
              reason);
      verify(fixture.transactions, never()).markUnknown(any(), any(), any(), any());
      verify(fixture.transactions, never()).confirmSubmitted(any(), any(), any());
      verify(fixture.transactions, never()).completeSuccess(any(), any(), any());
      if (submitState == CanvasFunctionSubmitState.SUBMITTED) {
        verify(fixture.adapter, never()).prepare(any(), any());
        verify(fixture.submission, never()).submit();
      }
    }
  }

  /** markUnknown 与 failIfRunning 在租约竞争下抛 CanvasFunctionInternalCancellation 时必须被 Worker 安全吸收。 */
  @Test
  void terminalWritebackLeaseContentionDoesNotPropagateInternalCancellation() throws Exception {
    Fixture unknownContention = new Fixture(CanvasFunctionSubmitState.SUBMITTED);
    when(unknownContention.workStore.renew(any(), any())).thenReturn(true);
    doThrow(new CanvasFunctionUnknownException("ambiguous poll"))
        .when(unknownContention.adapter)
        .execute(any(), any());
    when(unknownContention.transactions.markUnknown(any(), any(), any(), any()))
        .thenThrow(new CanvasFunctionInternalCancellation("lease lost during markUnknown"));
    try {
      unknownContention.worker.run(unknownContention.claim);
      verify(unknownContention.transactions)
          .markUnknown(
              unknownContention.claim.nodeId(),
              unknownContention.claim.requestId(),
              unknownContention.claim.leaseToken(),
              "ambiguous poll");
    } finally {
      unknownContention.close();
    }

    Fixture failContention = new Fixture(CanvasFunctionSubmitState.PENDING);
    when(failContention.adapter.prepare(any(), any())).thenReturn(Optional.empty());
    when(failContention.workStore.renew(any(), any())).thenReturn(true);
    doThrow(new IllegalStateException("provider failed"))
        .when(failContention.adapter)
        .execute(any(), any());
    when(failContention.transactions.failIfRunning(any(), any(), any(), any()))
        .thenThrow(new CanvasFunctionInternalCancellation("lease lost during failIfRunning"));
    try {
      failContention.worker.run(failContention.claim);
      verify(failContention.transactions)
          .failIfRunning(
              failContention.claim.nodeId(),
              failContention.claim.requestId(),
              failContention.claim.leaseToken(),
              "Function execution failed");
    } finally {
      failContention.close();
    }
  }

  private static final class Fixture implements AutoCloseable {

    private final UUID targetResourceId = UUID.randomUUID();
    private final CountDownLatch renewed = new CountDownLatch(1);
    private final CountDownLatch ownershipLost = new CountDownLatch(1);
    private final PostgresqlCanvasFunctionRunRepository runRepository =
        mock(PostgresqlCanvasFunctionRunRepository.class);
    private final CanvasFunctionRunStateCodec stateCodec = mock(CanvasFunctionRunStateCodec.class);
    private final CanvasFunctionRunTransactions transactions =
        mock(CanvasFunctionRunTransactions.class);
    private final PlatformCanvasFunctionBlobAccess blobAccess =
        mock(PlatformCanvasFunctionBlobAccess.class);
    private final CanvasFunctionWorkStore workStore = mock(CanvasFunctionWorkStore.class);
    private final CanvasFunctionFrozenRun frozen;
    private final CanvasFunctionFrozenRun frozenSubmitting;
    private final CanvasFunctionFrozenRun frozenSubmitted;
    private final CanvasFunctionAdapter adapter = mock(CanvasFunctionAdapter.class);
    private final CanvasFunctionSubmission submission = mock(CanvasFunctionSubmission.class);
    private final CanvasFunctionDefinition definition;
    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
    private final ClaimedRun claim;
    private final PluginCanvasFunctionCatalogSource catalogSource;
    private final CanvasFunctionWorker worker;

    private Fixture(CanvasFunctionSubmitState submitState) {
      this(submitState, null);
    }

    @SuppressWarnings("unchecked")
    private Fixture(CanvasFunctionSubmitState submitState, String pluginId) {
      definition =
          CanvasFunctionDefinition.of(
              "test.function",
              "Test Function",
              CanvasJson.parseObject(
                  "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{}}"),
              CanvasResourceKind.IMAGE,
              new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 1, Map.of()));
      when(adapter.functions()).thenReturn(List.of(definition));
      when(adapter.enabled()).thenReturn(true);
      when(adapter.unavailableReason()).thenReturn(null);
      when(adapter.prepare(any(), any())).thenReturn(Optional.of(submission));
      catalogSource =
          new TestCanvasFunctionCatalogSource(CanvasFunctionCatalog.from(List.of(adapter)))
              .source();

      CanvasFunctionRun run =
          new CanvasFunctionRun(
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              0,
              CanvasFunctionRunStatus.RUNNING,
              1,
              "QUEUED",
              "{\"stage\":\"QUEUED\"}",
              null,
              NOW,
              NOW);
      claim =
          new ClaimedRun(
              run,
              new WorkClaim(run.nodeId(), 1L, UUID.randomUUID(), Instant.EPOCH.plusSeconds(30)));
      when(runRepository.findByNodeId(run.nodeId())).thenReturn(Optional.of(run));
      when(runRepository.ownsRunningRequest(any(), any(), any(), any())).thenReturn(true);
      when(transactions.actorEligible(any(), any())).thenReturn(true);

      CanvasFunctionBinding binding =
          pluginId == null
              ? new CanvasFunctionBinding(definition)
              : new CanvasFunctionBinding(definition, pluginId, 1, "0".repeat(64));
      frozen =
          new CanvasFunctionFrozenRun(
              UUID.randomUUID(),
              UUID.randomUUID(),
              run.nodeId(),
              "output",
              run.requestId(),
              binding,
              CanvasJson.parseObject("{}"),
              List.of(),
              List.of(
                  new CanvasFunctionFrozenOutput(
                      targetResourceId, 0, CanvasResourceKind.IMAGE, "output.png")),
              submitState,
              "QUEUED",
              submitState == CanvasFunctionSubmitState.SUBMITTED ? TASK : Map.of());

      frozenSubmitting =
          new CanvasFunctionFrozenRun(
              frozen.canvasId(),
              frozen.spaceId(),
              frozen.nodeId(),
              frozen.nodeName(),
              frozen.requestId(),
              frozen.binding(),
              frozen.args(),
              frozen.manifest(),
              frozen.outputs(),
              CanvasFunctionSubmitState.SUBMITTING,
              "SUBMITTING",
              Map.of());

      frozenSubmitted =
          new CanvasFunctionFrozenRun(
              frozen.canvasId(),
              frozen.spaceId(),
              frozen.nodeId(),
              frozen.nodeName(),
              frozen.requestId(),
              frozen.binding(),
              frozen.args(),
              frozen.manifest(),
              frozen.outputs(),
              CanvasFunctionSubmitState.SUBMITTED,
              "SUBMITTED",
              TASK);

      when(stateCodec.decode(run.stateJson())).thenReturn(frozen);

      ObjectProvider<CanvasBlobResourceMaterializer> materializers = mock(ObjectProvider.class);
      when(materializers.getIfAvailable()).thenReturn(mock(CanvasBlobResourceMaterializer.class));
      CanvasFunctionRuntimeProperties properties = new CanvasFunctionRuntimeProperties();
      properties.setLeaseDurationMillis(100);
      properties.setHeartbeatIntervalMillis(10);
      worker =
          new CanvasFunctionWorker(
              runRepository,
              catalogSource,
              stateCodec,
              transactions,
              blobAccess,
              materializers,
              workStore,
              properties,
              scheduler);
    }

    @Override
    public void close() {
      scheduler.shutdownNow();
    }
  }
}
