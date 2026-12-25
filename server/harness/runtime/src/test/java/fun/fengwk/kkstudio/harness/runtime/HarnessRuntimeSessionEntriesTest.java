package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageEntry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Thread 快照只投影当前 head 路径，Session 全量 Entry 保留在存储中；Session 线程查询只返回用户线程。 */
class HarnessRuntimeSessionEntriesTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
  }

  @Test
  void snapshotStaysOnActivePathWhileInactiveSiblingsRemainStored() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID activeTurnStartId =
        store.transaction(
            tx -> {
              UUID id = tx.nextId();
              tx.entries()
                  .insert(turnStartEntry(id, baseline.sessionId(), baseline.rootEntryId(), T1));
              return id;
            });
    UUID inactiveTurnStartId =
        store.transaction(
            tx -> {
              UUID id = tx.nextId();
              tx.entries()
                  .insert(turnStartEntry(id, baseline.sessionId(), baseline.rootEntryId(), T1));
              return id;
            });
    UUID activeUserId =
        store.transaction(
            tx -> {
              UUID id = tx.nextId();
              tx.entries()
                  .insert(userMessageEntry(id, baseline.sessionId(), activeTurnStartId, T2));
              return id;
            });
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().update(thread.advanceHead(activeUserId, T5));
          return null;
        });

    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(
        List.of(baseline.rootEntryId(), activeTurnStartId, activeUserId),
        snapshot.entrySlice().entries().stream().map(Entry::id).toList());

    List<Entry> stored =
        store.transaction(
            tx -> tx.entries().loadPageBySession(baseline.sessionId(), null, Integer.MAX_VALUE));
    assertEquals(
        List.of(baseline.rootEntryId(), activeTurnStartId, inactiveTurnStartId, activeUserId),
        stored.stream().map(Entry::id).toList());
    assertThrows(UnsupportedOperationException.class, () -> stored.add(null));
    assertEquals(
        1L,
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow()).version());
  }

  @Test
  void sessionThreadQueryReturnsOnlyUserThreads() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    store.transaction(
        tx -> {
          UUID subagentId = tx.nextId();
          tx.threads()
              .insert(
                  new ThreadState(
                      subagentId,
                      baseline.sessionId(),
                      baseline.threadId(),
                      baseline.rootEntryId(),
                      HarnessRuntimeTestSupport.CREATION_REQUEST_HASH,
                      "subagent",
                      baseline.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      T1,
                      T1));
          return null;
        });

    assertEquals(
        List.of(baseline.threadId()),
        runtime.listThreadsBySession(baseline.sessionId()).stream().map(ThreadState::id).toList());
  }

  @Test
  void missingSessionThreadQueryIsNotFound() {
    DomainException error =
        assertThrows(DomainException.class, () -> runtime.listThreadsBySession(TestIds.id(999)));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("session", error.resource());
  }
}
