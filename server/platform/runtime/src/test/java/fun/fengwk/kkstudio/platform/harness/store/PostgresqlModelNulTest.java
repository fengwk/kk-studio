package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.StreamCheckpoint;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderStreamBridge;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** 真实 PostgreSQL：流式检查点与最终模型结果都只写入替换后的只读文本。 */
class PostgresqlModelNulTest {

  private HarnessStore store;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
  }

  @Test
  void streamedNulTextAndThinkingAreReplacedBeforeCheckpointAndFinalResultPersist() {
    List<ProviderStreamEvent> events = new ArrayList<>();
    AtomicReference<ProviderCompletion> completion = new AtomicReference<>();
    ProviderStreamBridge bridge =
        new ProviderStreamBridge(
            new ProviderStreamHandler() {
              @Override
              public void onEvent(ProviderStreamEvent event) {
                events.add(event);
              }

              @Override
              public void onComplete(ProviderCompletion value) {
                completion.set(value);
              }

              @Override
              public void onError(ProviderException error) {}
            });
    bridge.emitEvent(new ProviderStreamEvent.TextDelta("a\u0000b"));
    bridge.emitEvent(new ProviderStreamEvent.ThinkingDelta("t\u0000h"));
    ProviderResponse raw =
        new ProviderResponse(
            List.of(
                new ProviderTextBlock("a\u0000b", null),
                new ProviderThinkingBlock("t\u0000h", null)),
            GenerationStopReason.COMPLETE,
            new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
            "req\u0000id",
            "tier\u0000x",
            "{}",
            List.of(),
            null);
    bridge.emitComplete(new ProviderCompletion(raw));

    String text =
        events.stream()
            .filter(ProviderStreamEvent.TextDelta.class::isInstance)
            .map(event -> ((ProviderStreamEvent.TextDelta) event).text())
            .reduce("", String::concat);
    String thinking =
        events.stream()
            .filter(ProviderStreamEvent.ThinkingDelta.class::isInstance)
            .map(event -> ((ProviderStreamEvent.ThinkingDelta) event).text())
            .reduce("", String::concat);
    StreamCheckpoint checkpoint = new StreamCheckpoint(1, 2L, text, thinking);
    ProviderResponse result = completion.get().response();

    TurnBaseline baseline = seedTurnBaseline(store);
    UUID modelId = id(1L);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      modelId,
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      succeededRequest(),
                      ModelInvocationStatus.READY,
                      0,
                      null,
                      null,
                      null,
                      null,
                      List.of(),
                      T1,
                      T1,
                      null,
                      null));
          ModelInvocation model =
              builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.markRunning(T1));
          model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.checkpoint(checkpoint, T2));
        });
    inTransaction(
        store,
        tx -> {
          ModelInvocation model =
              builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          assertEquals("a\uFFFDb", model.streamCheckpoint().text());
          assertEquals("t\uFFFDh", model.streamCheckpoint().thinking());
          builtin(store, tx).updateModelInvocation(model.succeed(result, checkpoint, T2));
        });

    ModelInvocation stored =
        store.transaction(tx -> builtin(store, tx).lockModelInvocation(modelId).orElseThrow());
    assertEquals("a\uFFFDb", stored.streamCheckpoint().text());
    assertEquals("t\uFFFDh", stored.streamCheckpoint().thinking());
    assertEquals("a\uFFFDb", stored.result().text());
    assertEquals("t\uFFFDh", stored.result().thinking());
    assertEquals("req\uFFFD" + "id", stored.result().requestId());
    assertEquals("tier\uFFFDx", stored.result().serviceTier());
    assertFalse(stored.result().text().contains("\u0000"));
    assertTrue(stored.streamCheckpoint().text().contains("\uFFFD"));
  }
}
