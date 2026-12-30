package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.rootEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class PostgresqlEntryBulkTest {

  @ParameterizedTest
  @ValueSource(ints = {1000, 2000, 4000})
  void forkCachesOnlyRootAndHeadAndDeletesAllBranchesInOneStatement(int size) {
    PostgresqlHarnessStoreFixture.reset();
    AtomicInteger inserts = new AtomicInteger();
    AtomicInteger deletes = new AtomicInteger();
    var counted =
        PostgresqlEntryPathCteCounter.countingDataSource(
            PostgresqlHarnessStoreFixture.dataSource(),
            inserts,
            sql -> sql.contains("insert into harness_entry"));
    HarnessStore store =
        PostgresqlHarnessStoreFixture.create(
            PostgresqlEntryPathCteCounter.countingDataSource(
                counted, deletes, sql -> sql.contains("delete from harness_entry")));
    var other = seedThreadBaseline(store);
    Long sessionId = nextFixtureId();
    Long root = nextFixtureId();
    List<Entry> chain = turns(sessionId, root, size);
    Long head = chain.getLast().id();
    Long chainThread = chainOwner(chain);
    store.transaction(
        tx -> {
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(root, sessionId));
          tx.threads()
              .insert(StoreTestSupport.siblingRoot(chainThread, sessionId, root, "chain-thread"));
          inserts.set(0);
          tx.entries().insertForkEntries(root, chain);
          assertEquals((size + 255) / 256, inserts.get());
          var cache = ((PostgresqlHarnessTransaction) tx).entryPathCache();
          assertEquals(
              size + 2, cache.values().stream().mapToInt(path -> path.entries().size()).sum());
          assertEquals(head, cache.get(head).head().id());
          tx.entries()
              .insert(
                  new Entry(
                      tx.nextId(), sessionId, root, resolvedTurnStartPayload(chainThread), T1));
          return null;
        });
    store.transaction(
        tx -> {
          assertEquals(
              new EntryPathMetrics(65, 64), tx.entries().loadPathMetrics(chain.get(256).id()));
          assertEquals(
              new EntryPathMetrics(size / 4, size / 4), tx.entries().loadPathMetrics(head));
          ((PostgresqlHarnessTransaction) tx)
              .updateJdbc("delete from harness_thread where id = ?", chainThread);
          assertEquals(size + 2, tx.entries().delete(sessionId));
          assertEquals(1, deletes.get());
          return null;
        });
    assertTrue(store.transaction(tx -> tx.entries().find(head)).isEmpty());
    assertTrue(store.transaction(tx -> tx.entries().find(other.rootEntryId())).isPresent());
  }

  @Test
  void rejectsInvalidTailBeforeWritingAndRollsBackLateBatchConflict() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var target = seedThreadBaseline(store);
    var other = seedThreadBaseline(store);
    var chain = turns(target.sessionId(), target.rootEntryId(), 256);
    chain.add(
        new Entry(
            other.rootEntryId(),
            target.sessionId(),
            chain.getLast().id(),
            userMessagePayload(),
            T1));
    store.transaction(
        tx -> {
          assertThrows(
              IllegalArgumentException.class,
              () -> tx.entries().insertForkEntries(target.rootEntryId(), chain));
          assertTrue(tx.entries().find(chain.getFirst().id()).isEmpty());
          return null;
        });
    chain.set(
        256,
        new Entry(
            other.rootEntryId(),
            target.sessionId(),
            chain.get(255).id(),
            resolvedTurnStartPayload(target.threadId()),
            T1));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.entries().insertForkEntries(target.rootEntryId(), chain);
                  return null;
                }));
    assertTrue(store.transaction(tx -> tx.entries().find(chain.getFirst().id())).isEmpty());
  }

  @Test
  void referencedRootPreventsDeletionAndRollsBackEarlierChanges() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var target = seedThreadBaseline(store);
    var chain = turns(target.sessionId(), target.rootEntryId(), 4);
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  StoreTestSupport.siblingRoot(
                      chainOwner(chain), target.sessionId(), target.rootEntryId(), "chain-thread"));
          tx.entries().insertForkEntries(target.rootEntryId(), chain);
          return null;
        });
    Long marker = nextFixtureId();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.sessions().insert(session(marker));
                  return tx.entries().delete(target.sessionId());
                }));
    assertTrue(store.transaction(tx -> tx.sessions().find(marker)).isEmpty());
    assertEquals(
        5, store.transaction(tx -> tx.entries().loadPath(chain.getLast().id())).entries().size());
  }

  private static Long chainOwner(List<Entry> chain) {
    return ((TurnStartPayload) chain.getFirst().payload()).ownerThreadId();
  }

  private static List<Entry> turns(Long sessionId, Long parent, int size) {
    List<Entry> entries = new ArrayList<>();
    Long thread = nextFixtureId();
    while (entries.size() < size) {
      Long start = nextFixtureId();
      Long user = nextFixtureId();
      Long assistant = nextFixtureId();
      Long end = nextFixtureId();
      entries.add(new Entry(start, sessionId, parent, resolvedTurnStartPayload(thread), T1));
      entries.add(new Entry(user, sessionId, start, userMessagePayload(), T1));
      entries.add(new Entry(assistant, sessionId, user, assistantPayload("call"), T1));
      entries.add(
          new Entry(
              end,
              sessionId,
              assistant,
              new TurnEndPayload(start, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
              T1));
      parent = end;
    }
    return entries;
  }
}
