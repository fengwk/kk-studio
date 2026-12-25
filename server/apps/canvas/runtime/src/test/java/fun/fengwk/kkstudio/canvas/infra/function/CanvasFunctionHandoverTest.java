package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.context.ContextSnapshotFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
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
import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 停机移交使用生产装配与真实 PostgreSQL：外部任务在本节点停机后由接手的节点继续查询，不重复提交，也不记为失败。 */
@Import(CanvasFunctionRuntimeTestSupport.FoundationConfiguration.class)
class CanvasFunctionHandoverTest extends CanvasFunctionRuntimeTestSupport {

  private static final long WAIT_SECONDS = 10;

  @Autowired private CanvasFunctionRunStateCodec codec;

  private final ExternalJobAdapter adapter = new ExternalJobAdapter();
  private final List<ExecutorService> executors = new ArrayList<>();
  private CanvasFunctionCatalog sharedCatalog;
  private UUID canvasId;
  private UUID nodeId;

  @BeforeEach
  void startRun() {
    sharedCatalog = frozenCatalog();
    catalogSource.replace(catalogOf(adapter));
    canvasId = addDocument();
    nodeId = addFunctionNode(canvasId, "output", configWithoutReferences());
    startRun(canvasId, nodeId, REQUEST_1);
  }

  @AfterEach
  void restoreSharedState() {
    executors.forEach(ExecutorService::shutdownNow);
    catalogSource.replace(sharedCatalog);
  }

  /** 查询外部任务期间停机：任务立即可由其他节点领取，恢复后直接查询原任务并完成。 */
  @Test
  void queryingRunContinuesOnTheNextNodeWithoutResubmitting() throws Exception {
    adapter.jobFinished = new CountDownLatch(1);
    Node stopping = new Node();
    stopping.lifecycle.start();
    assertTrue(adapter.querying.await(WAIT_SECONDS, TimeUnit.SECONDS));

    stopping.lifecycle.stop();

    assertTrue(stopping.workers.isTerminated());
    CanvasFunctionRun returned = run();
    assertEquals(CanvasFunctionRunStatus.READY, returned.status());
    assertNull(returned.error());
    CanvasFunctionFrozenRun frozen = decode(returned);
    assertEquals(CanvasFunctionSubmitState.SUBMITTED, frozen.submitState());
    assertEquals(Map.of("jobId", "job-1"), frozen.adapterState());

    adapter.jobFinished.countDown();
    completeOnNextNode();
  }

  /** 提交外部任务期间停机：等提交确认后再移交，不会变成需要人工核查的 UNKNOWN。 */
  @Test
  void submissionInProgressIsConfirmedBeforeHandover() throws Exception {
    adapter.submissionAccepted = new CountDownLatch(1);
    adapter.jobFinished = new CountDownLatch(1);
    Node stopping = new Node();
    stopping.lifecycle.start();
    assertTrue(adapter.submitting.await(WAIT_SECONDS, TimeUnit.SECONDS));

    Thread stop = Thread.ofPlatform().start(stopping.lifecycle::stop);
    assertFalse(stop.join(Duration.ofMillis(200)), "stop must wait for the submission");
    assertEquals(CanvasFunctionSubmitState.SUBMITTING, decode(run()).submitState());
    adapter.submissionAccepted.countDown();
    assertTrue(stop.join(Duration.ofSeconds(WAIT_SECONDS)));

    assertFalse(adapter.submissionInterrupted);
    CanvasFunctionRun returned = run();
    assertEquals(CanvasFunctionRunStatus.READY, returned.status());
    assertEquals(CanvasFunctionSubmitState.SUBMITTED, decode(returned).submitState());

    adapter.jobFinished.countDown();
    completeOnNextNode();
  }

  private void completeOnNextNode() throws Exception {
    Node next = new Node();
    ClaimedRun claim = workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
    next.worker.run(claim);
    assertEquals(CanvasFunctionRunStatus.SUCCEEDED, run().status());
    assertEquals(1, adapter.submissions.get());
  }

  private CanvasFunctionRun run() {
    return runRepository.findByNodeId(nodeId).orElseThrow();
  }

  private <T extends ExecutorService> T track(T executor) {
    executors.add(executor);
    return executor;
  }

  /** 一个节点的画布函数运行时，组件全部来自生产装配。 */
  private final class Node {
    private final CanvasFunctionWorker worker;
    private final ExecutorService workers;
    private final SmartLifecycle lifecycle;

    @SuppressWarnings("unchecked")
    private Node() {
      var configuration = new CanvasFunctionRuntimeConfiguration();
      var properties = new CanvasFunctionRuntimeProperties();
      ObjectProvider<CanvasBlobResourceMaterializer> materializers = mock(ObjectProvider.class);
      when(materializers.getIfAvailable()).thenReturn(mock(CanvasBlobResourceMaterializer.class));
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
              track(configuration.canvasFunctionHeartbeatScheduler(properties)));
      workers =
          track(
              configuration.canvasFunctionWorkerExecutor(
                  properties, ContextSnapshotFactory.builder().build()));
      var dispatcher =
          configuration.canvasFunctionDispatcher(
              workStore,
              properties,
              track(configuration.canvasFunctionDrainExecutor()),
              workers,
              track(configuration.canvasFunctionPollScheduler()),
              worker);
      lifecycle =
          configuration.canvasFunctionDispatcherLifecycle(
              dispatcher, workers, worker, mock(NotificationBus.class));
    }
  }

  /** 与真实适配器一样把中断转为普通异常；提交与查询可以分别阻塞在测试控制的外部事件上。 */
  private final class ExternalJobAdapter implements CanvasFunctionAdapter {
    private final AtomicInteger submissions = new AtomicInteger();
    private final CountDownLatch submitting = new CountDownLatch(1);
    private final CountDownLatch querying = new CountDownLatch(1);
    private volatile CountDownLatch submissionAccepted = new CountDownLatch(0);
    private volatile CountDownLatch jobFinished = new CountDownLatch(0);
    private volatile boolean submissionInterrupted;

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
      return Optional.of(
          () -> {
            submissions.incrementAndGet();
            submitting.countDown();
            try {
              await(submissionAccepted);
            } catch (IllegalStateException interrupted) {
              submissionInterrupted = true;
              throw interrupted;
            }
            return Map.of("jobId", "job-1");
          });
    }

    @Override
    public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      assertEquals(Map.of("jobId", "job-1"), run.adapterState());
      querying.countDown();
      await(jobFinished);
      materializeTarget(canvasId, nodeId, run.requestId(), run.output(0));
      return run.outputResourceIds();
    }

    private void await(CountDownLatch event) {
      try {
        event.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("external call was interrupted", interrupted);
      }
    }
  }
}
