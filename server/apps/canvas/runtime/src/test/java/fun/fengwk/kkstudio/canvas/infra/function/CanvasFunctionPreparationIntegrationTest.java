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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 准备阶段的可取消、可失权停止、可移交与失败收敛：使用真实 PostgreSQL、Worker 与事务协作者。 */
@Import(CanvasFunctionRuntimeTestSupport.FoundationConfiguration.class)
class CanvasFunctionPreparationIntegrationTest extends CanvasFunctionRuntimeTestSupport {

  private static final long WAIT_SECONDS = 10;

  private CanvasFunctionCatalog originalCatalog;
  private PreparationAdapter adapter;
  @Autowired private CanvasFunctionRunStateCodec codec;

  private CanvasFunctionWorker worker;
  private ExecutorService workerExecutor;
  private ScheduledExecutorService heartbeatScheduler;
  private UUID canvasId;
  private UUID nodeId;

  @BeforeEach
  void setUpNode() {
    originalCatalog = frozenCatalog();
    adapter = new PreparationAdapter();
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

  private ClaimedRun claimNext() {
    return workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
  }

  private CanvasFunctionRun currentRun() {
    return runRepository.findByNodeId(nodeId).orElseThrow();
  }

  private final class PreparationAdapter implements CanvasFunctionAdapter {
    private volatile boolean blockingPrepare;
    private volatile RuntimeException prepareFailure;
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
    public CanvasFunctionSubmission prepare(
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
      return () -> {
        externalSubmissions.incrementAndGet();
        return Map.of("jobId", "job-1");
      };
    }

    @Override
    public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      materializeTarget(canvasId, nodeId, run.requestId(), run.output(0));
      return run.outputResourceIds();
    }
  }
}
