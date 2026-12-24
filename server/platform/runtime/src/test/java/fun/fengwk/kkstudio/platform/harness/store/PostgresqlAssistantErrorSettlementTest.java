package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 真 PostgreSQL 验证超大上游错误正文（HTTP 404 HTML）的失败结算：完整 ASSISTANT_ERROR、FAILED TURN_END、Model 行与 THREAD
 * Work 删除在同一事务内提交，线程回到 IDLE，重复 claim 不产生重复条目。
 */
class PostgresqlAssistantErrorSettlementTest {

  @Test
  void largeUpstreamErrorBodySettlesFailureAtomically() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    PostgresqlThreadProcessorTestSupport.AdmittedRoot baseline =
        PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, preparation, prep) -> null),
            "assistant error fixture");
    Instant now = Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MILLIS);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    String message =
        "HTTP 404\n\n<!DOCTYPE html>\n<html>\n<body>\n  "
            + "not found ".repeat(600)
            + "错误\n</body>\n</html>\n  ";
    ModelInvocationError error =
        new ModelInvocationError(ProviderErrorKind.INVALID_REQUEST, message);

    UUID userEntryId =
        store.transaction(
            tx -> {
              var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
              UUID id = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          id,
                          baseline.sessionId(),
                          baseline.turnStartEntryId(),
                          StoreTestSupport.userMessagePayload(),
                          T2));
              tx.threads().update(thread.advanceHead(id, T2));
              return id;
            });

    UUID modelId =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId()).orElseThrow();
              UUID id = tx.nextId();
              ModelRequestSpec request = modelRequest();
              builtin(store, tx)
                  .insertModelInvocation(
                      new ModelInvocation(
                          id,
                          baseline.threadId(),
                          baseline.turnStartEntryId(),
                          userEntryId,
                          request,
                          ModelInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          null,
                          List.of(),
                          T2,
                          T2,
                          null,
                          null));
              // 与生产一致：dispatch 已开始、上游返回 HTTP 404，invocation 终结为 FAILED(INVALID_REQUEST)。
              var model = builtin(store, tx).lockModelInvocation(id).orElseThrow();
              builtin(store, tx).updateModelInvocation(model.markRunning(T2));
              model = builtin(store, tx).lockModelInvocation(id).orElseThrow();
              builtin(store, tx).updateModelInvocation(model.fail(error, T2));
              tx.work().request(target);
              return id;
            });

    AtomicBoolean resolved = new AtomicBoolean(false);
    TurnResolver resolver =
        (threadId, rootSessionId, path, preparation, preparationJson) -> {
          resolved.set(true);
          return new TurnResolver.Rejected(
              new AssistantError("TEST_REJECTED", "must not resolve on terminal settlement"));
        };
    ThreadProcessorConfig config =
        new ThreadProcessorConfig(() -> Duration.ofSeconds(5), () -> new CompactionConfig(20_000));
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      ThreadProcessor processor =
          new ThreadProcessor(store, builtinRegistry(store, resolver), config);
      ClaimedWork claimed =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.ofSeconds(30),
                              null))
              .orElseThrow();
      assertEquals(ThreadProcessResult.COMPLETED, processor.process(claimed));

      assertFalse(resolved.get());
      assertTrue(
          store.transaction(tx -> builtin(store, tx).findModelInvocation(modelId)).isEmpty());
      assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
      EntryPath path = loadPath(store, baseline.threadId());
      TurnEndPayload end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
      assertEquals(TurnEndOutcome.FAILED, end.outcome());
      AssistantErrorPayload errorPayload =
          path.entries().stream()
              .filter(e -> e.payload() instanceof AssistantErrorPayload)
              .map(e -> (AssistantErrorPayload) e.payload())
              .findFirst()
              .orElseThrow();
      assertEquals("INVALID_REQUEST", errorPayload.error().code());
      assertEquals(message, errorPayload.error().message());

      // durable 状态经既有 snapshot 投影读到 IDLE。
      HarnessRuntime snapshotRuntime =
          new HarnessRuntime(
              store, builtinRegistry(store, resolver), () -> new CompactionConfig(20_000));
      assertEquals(
          ThreadRuntimeStatus.IDLE,
          snapshotRuntime.getThreadSnapshot(baseline.threadId()).runtimeStatus());

      // 重新请求同一 THREAD Work 再 claim：终态已收敛，重复处理不得产生重复条目。
      store.transaction(
          tx -> {
            tx.threads().lock(baseline.threadId()).orElseThrow();
            tx.work().request(target);
            return null;
          });
      ClaimedWork replayed =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.ofSeconds(30),
                              null))
              .orElseThrow();
      assertEquals(ThreadProcessResult.COMPLETED, processor.process(replayed));
      EntryPath replayedPath = loadPath(store, baseline.threadId());
      assertEquals(path.entries().size(), replayedPath.entries().size());
      assertEquals(path.head().id(), replayedPath.head().id());
      assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
      assertEquals(
          ThreadRuntimeStatus.IDLE,
          snapshotRuntime.getThreadSnapshot(baseline.threadId()).runtimeStatus());
    } finally {
      scheduler.shutdownNow();
    }
  }

  private static EntryPath loadPath(HarnessStore store, UUID threadId) {
    return store.transaction(
        tx -> tx.entries().loadPath(tx.threads().find(threadId).orElseThrow().headEntryId()));
  }
}
