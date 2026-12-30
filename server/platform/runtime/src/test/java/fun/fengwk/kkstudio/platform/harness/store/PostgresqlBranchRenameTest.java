package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class PostgresqlBranchRenameTest {
  @Test
  void concurrentEditsFromOneOriginalAdvanceVersionOnce() throws Exception {
    var store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
    var seed = seedThreadBaseline(store);
    var before = runtime.findThreadState(seed.threadId()).orElseThrow();
    var start = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var writes =
          List.of("left", "right").stream()
              .map(
                  name ->
                      pool.submit(
                          () -> {
                            start.await(10, TimeUnit.SECONDS);
                            try {
                              assertTrue(
                                  runtime.renameBranch(
                                      seed.sessionId(), seed.threadId(), name, before.name()));
                              return name;
                            } catch (DomainException conflict) {
                              assertEquals("STALE_VERSION", conflict.reason());
                              return "stale";
                            }
                          }))
              .toList();
      var results =
          List.of(
              writes.getFirst().get(15, TimeUnit.SECONDS),
              writes.getLast().get(15, TimeUnit.SECONDS));
      var after = runtime.findThreadState(seed.threadId()).orElseThrow();
      assertTrue(results.contains("stale"));
      assertTrue(results.contains(after.name()));
      assertEquals(before.version() + 1, after.version());
      assertEquals(before.renameBranch(after.name(), after.updatedAt()), after);
    }
  }
}
