package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmission;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.ClaimedRun;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 准备、提交与取回结果各阶段的停止、移交与失败收敛：使用真实 PostgreSQL、Worker 与事务协作者。 */
@Import(CanvasFunctionRuntimeTestSupport.FoundationConfiguration.class)
class CanvasFunctionPhasesIntegrationTest extends CanvasFunctionRuntimeTestSupport {

  private static final long WAIT_SECONDS = 10;

  private CanvasFunctionCatalog originalCatalog;
  private PhasesAdapter adapter;
  @Autowired private CanvasFunctionRunStateCodec codec;

  private CanvasFunctionWorker worker;
  private ExecutorService workerExecutor;
  private ScheduledExecutorService heartbeatScheduler;
  private UUID canvasId;
  private UUID nodeId;

  @BeforeEach
  void setUpNode() {
    originalCatalog = frozenCatalog();
    adapter = new PhasesAdapter();
    catalogSource.replace(catalogOf(adapter));
    canvasId = addDocument();
    nodeId = addFunctionNode(canvasId, "preparation", configWithoutReferences());
    startRun(canvasId, nodeId, REQUEST_1);

    CanvasFunctionRuntimeConfiguration configuration = new CanvasFunctionRuntimeConfiguration();
    CanvasFunctionRuntimeProperties properties = new CanvasFunctionRuntimeProperties();
    @SuppressWarnings("unchecked")
    ObjectProvider<CanvasBlobResourceMaterializer> materializers = mock(ObjectProvider.class);
    when(materializers.getIfAvailable()).thenReturn(mock(CanvasBlobResourceMaterializer.class));
    heartbeatScheduler = configuration.canvasFunctionHeartbeatScheduler(properties);
    worker =
        new CanvasFunctionWorker(
            runRepository,
            catalogSource.source(),
            codec,
            runtimeTransactions,
            blobAccess.access(),
            materializers,
            workStore,
            properties,
            heartbeatScheduler);
    workerExecutor = Executors.newSingleThreadExecutor();
  }

  @AfterEach
  void tearDownNode() {
    workerExecutor.shutdownNow();
    heartbeatScheduler.shutdownNow();
    catalogSource.replace(originalCatalog);
  }

  @Test
  void cancelDuringPreparationCancelsReleasesPinsAndStopsPromptTask() throws Exception {
    adapter.blockingPrepare = true;
    ClaimedRun claim = claimNext();
    Future<?> running = workerExecutor.submit(() -> worker.run(claim));
    assertTrue(adapter.prepareStarted.await(WAIT_SECONDS, TimeUnit.SECONDS));

    CanvasFunctionRun cancelled =
        transactions.execute(
            status -> runtimeTransactions.cancel(canvasId, nodeId, REQUEST_1, PRINCIPAL));

    assertEquals(CanvasFunctionRunStatus.CANCELLED, cancelled.status());
    assertEquals(CanvasFunctionSubmitState.PENDING, decode(cancelled).submitState());
    assertTrue(pinRepository.findByRun(canvasId, nodeId, claim.requestId()).isEmpty());
    verify(promptTasks).stop(new PluginPromptTaskOrigin(nodeId, claim.requestId()));

    adapter.releasePrepare.countDown();
    running.get(WAIT_SECONDS, TimeUnit.SECONDS);
    assertEquals(CanvasFunctionRunStatus.CANCELLED, currentRun().status());
    assertEquals(0, adapter.externalSubmissions.get());
  }

  @Test
  void actorRevocationDuringPreparationFailsAndReleasesResources() throws Exception {
    adapter.blockingPrepare = true;
    ClaimedRun claim = claimNext();
    Future<?> running = workerExecutor.submit(() -> worker.run(claim));
    assertTrue(adapter.prepareStarted.await(WAIT_SECONDS, TimeUnit.SECONDS));

    revokeActor();
    adapter.releasePrepare.countDown();
    running.get(WAIT_SECONDS, TimeUnit.SECONDS);

    CanvasFunctionRun failed = currentRun();
    assertEquals(CanvasFunctionRunStatus.FAILED, failed.status());
    assertEquals("Function Run actor no longer has access to this Canvas", failed.error());
    assertEquals(CanvasFunctionSubmitState.PENDING, decode(failed).submitState());
    assertTrue(pinRepository.findByRun(canvasId, nodeId, claim.requestId()).isEmpty());
    verify(promptTasks).stop(new PluginPromptTaskOrigin(nodeId, claim.requestId()));
    assertEquals(0, adapter.externalSubmissions.get());
  }

  /** 没有外部提交的本地函数保持未提交：执行中失权直接失败并释放资源，不要求核查并不存在的外部任务。 */
  @Test
  void actorRevocationWhileALocalFunctionRunsFailsAndReleasesResources() throws Exception {
    LocalAdapter local = new LocalAdapter();
    catalogSource.replace(catalogOf(local));
    ClaimedRun claim = claimNext();
    Future<?> running = workerExecutor.submit(() -> worker.run(claim));
    assertTrue(local.executing.await(WAIT_SECONDS, TimeUnit.SECONDS));

    revokeActor();
    local.finish.countDown();
    running.get(WAIT_SECONDS, TimeUnit.SECONDS);

    CanvasFunctionRun failed = currentRun();
    assertEquals(CanvasFunctionRunStatus.FAILED, failed.status());
    assertEquals("Function Run actor no longer has access to this Canvas", failed.error());
    assertEquals(CanvasFunctionSubmitState.PENDING, decode(failed).submitState());
    assertTrue(pinRepository.findByRun(canvasId, nodeId, claim.requestId()).isEmpty());
  }

  @Test
  void handoverDuringPreparationReturnsToPendingAndResumesWithCheckpoint() throws Exception {
    adapter.blockingPrepare = true;
    ClaimedRun firstClaim = claimNext();
    Future<?> firstRun = workerExecutor.submit(() -> worker.run(firstClaim));
    assertTrue(adapter.prepareStarted.await(WAIT_SECONDS, TimeUnit.SECONDS));

    worker.handover();

    CanvasFunctionRun returned = currentRun();
    assertEquals(CanvasFunctionRunStatus.READY, returned.status());
    CanvasFunctionFrozenRun pending = decode(returned);
    assertEquals(CanvasFunctionSubmitState.PENDING, pending.submitState());
    assertEquals("UPLOADED_INPUT", pending.stage());
    assertEquals("asset-1", pending.adapterState().get("uploadId"));
    firstRun.get(WAIT_SECONDS, TimeUnit.SECONDS);

    adapter.blockingPrepare = false;
    ClaimedRun secondClaim =
        workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
    worker.run(secondClaim);

    assertEquals(CanvasFunctionRunStatus.SUCCEEDED, currentRun().status());
    assertEquals(2, adapter.prepareCalls.get());
    assertEquals(1, adapter.prepareSawCheckpoint.get());
    assertEquals(1, adapter.externalSubmissions.get());
  }

  @Test
  void preparationExceptionFailsWithFixedReasonAndNeverWritesSubmitting() {
    adapter.prepareFailure = new IllegalStateException("provider upload detail");

    worker.run(claimNext());

    CanvasFunctionRun failed = currentRun();
    assertEquals(CanvasFunctionRunStatus.FAILED, failed.status());
    assertEquals("Function preparation failed; nothing was submitted", failed.error());
    assertEquals(CanvasFunctionSubmitState.PENDING, decode(failed).submitState());
    assertEquals("FAILED", failed.stage());
    assertEquals("asset-1", decode(failed).adapterState().get("uploadId"));
    assertEquals(0, adapter.externalSubmissions.get());
    assertTrue(pinRepository.findByRun(canvasId, nodeId, failed.requestId()).isEmpty());
  }

  /** 取不回结果不代表外部任务失败：保留任务身份，恢复后继续取回，不重新提交。 */
  @Test
  void unreadableResultKeepsTheExternalTaskForResume() {
    adapter.resultFailure = new IllegalStateException("connection reset by provider");

    worker.run(claimNext());

    CanvasFunctionRun unknown = currentRun();
    assertEquals(CanvasFunctionRunStatus.UNKNOWN, unknown.status());
    assertEquals(
        "external task result could not be retrieved; resume to query the original task",
        unknown.error());
    assertEquals(Map.of("jobId", "job-1"), decode(unknown).adapterState());

    adapter.resultFailure = null;
    transactions.execute(
        status ->
            runtimeTransactions.resolve(
                canvasId,
                nodeId,
                REQUEST_1,
                CanvasFunctionUnknownResolution.RESUME,
                "the task is still visible",
                PRINCIPAL));
    worker.run(claimNext());

    assertEquals(CanvasFunctionRunStatus.SUCCEEDED, currentRun().status());
    assertEquals(1, adapter.externalSubmissions.get());
  }

  /** 停用后立即恢复账号：授权代次已推进，停用前启动的 Run 不再有效。 */
  private void revokeActor() {
    assertEquals(
        1,
        jdbc.update(
            "update studio_user set disabled_at = statement_timestamp(),"
                + " authorization_epoch = nextval('studio_authorization_epoch')"
                + " where id = ? and disabled_at is null",
            ACTOR_USER_ID));
    assertEquals(
        1,
        jdbc.update(
            "update studio_user set disabled_at = null, reenabled_at = statement_timestamp()"
                + " where id = ? and disabled_at is not null",
            ACTOR_USER_ID));
  }

  private ClaimedRun claimNext() {
    return workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
  }

  private CanvasFunctionRun currentRun() {
    return runRepository.findByNodeId(nodeId).orElseThrow();
  }

  /** 只在本地计算的函数：不覆盖默认的准备步骤。 */
  private final class LocalAdapter implements CanvasFunctionAdapter {
    private final CountDownLatch executing = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);

    @Override
    public List<CanvasFunctionDefinition> functions() {
      return List.of(DEFINITION);
    }

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public String unavailableReason() {
      return null;
    }

    @Override
    public void preflight(CanvasFunctionFrozenRun run) {}

    @Override
    public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      materializeTarget(canvasId, nodeId, run.requestId(), run.output(0));
      executing.countDown();
      try {
        assertTrue(finish.await(WAIT_SECONDS, TimeUnit.SECONDS));
      } catch (InterruptedException interrupted) {
        throw new IllegalStateException(interrupted);
      }
      return run.outputResourceIds();
    }
  }

  private final class PhasesAdapter implements CanvasFunctionAdapter {
    private volatile boolean blockingPrepare;
    private volatile RuntimeException prepareFailure;
    private volatile RuntimeException resultFailure;
    private final CountDownLatch prepareStarted = new CountDownLatch(1);
    private final CountDownLatch releasePrepare = new CountDownLatch(1);
    private final AtomicInteger prepareCalls = new AtomicInteger();
    private final AtomicInteger prepareSawCheckpoint = new AtomicInteger();
    private final AtomicInteger externalSubmissions = new AtomicInteger();

    @Override
    public List<CanvasFunctionDefinition> functions() {
      return List.of(DEFINITION);
    }

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public String unavailableReason() {
      return null;
    }

    @Override
    public void preflight(CanvasFunctionFrozenRun run) {}

    @Override
    public Optional<CanvasFunctionSubmission> prepare(
        CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      prepareCalls.incrementAndGet();
      if ("UPLOADED_INPUT".equals(run.stage())) {
        prepareSawCheckpoint.incrementAndGet();
      } else {
        context.checkpoint("UPLOADED_INPUT", Map.of("uploadId", "asset-1"));
      }
      prepareStarted.countDown();
      if (blockingPrepare) {
        try {
          releasePrepare.await();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("preparation interrupted", interrupted);
        }
      }
      if (prepareFailure != null) {
        throw prepareFailure;
      }
      return Optional.of(
          () -> {
            externalSubmissions.incrementAndGet();
            return Map.of("jobId", "job-1");
          });
    }

    @Override
    public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      if (resultFailure != null) {
        throw resultFailure;
      }
      materializeTarget(canvasId, nodeId, run.requestId(), run.output(0));
      return run.outputResourceIds();
    }
  }
}
