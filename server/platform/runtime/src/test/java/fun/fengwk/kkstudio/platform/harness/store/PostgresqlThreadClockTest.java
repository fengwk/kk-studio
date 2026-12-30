package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

class PostgresqlThreadClockTest {

  @Test
  void cachedTimeBeforeLockCannotUndoLaterCommit() {
    var store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var id = seedThreadBaseline(store).threadId();
    var committed =
        store.transaction(
            tx -> {
              var cached = tx.now();
              // 独立事务在首次取时与加锁之间提交；固定相差一毫秒，不依赖调度耗时。
              var later =
                  CompletableFuture.supplyAsync(
                          () ->
                              store.transaction(
                                  other -> {
                                    var thread = other.threads().lock(id).orElseThrow();
                                    var next = thread.touchVersion(cached.plusMillis(1));
                                    other.threads().update(next);
                                    return next;
                                  }))
                      .join();
              var locked = tx.threads().lock(id).orElseThrow();
              assertEquals(later, locked);
              assertEquals(cached, tx.now());
              tx.threads().update(locked.touchVersion(tx.now()));
              return later;
            });
    var loaded = store.transaction(tx -> tx.threads().find(id).orElseThrow());
    assertEquals(committed.version() + 1, loaded.version());
    assertEquals(committed.updatedAt(), loaded.updatedAt());
  }
}
