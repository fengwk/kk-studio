package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;

import java.util.List;
import java.util.UUID;

/** InMemory Stop 回执边界所有者、唯一绑定与点查约束（与 PostgreSQL 实现同一语义）。 */
class InMemoryStopReceiptStoreTest {

  @Test
  void rejectsForeignOwnedStopBoundaryAndDuplicateBoundaryBinding() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = StoreTestSupport.seedThreadBaseline(store);
    Long otherThreadId = store.nextId();

    Long foreignBoundary =
        store.transaction(
            tx -> {
              var threadA = tx.threads().lock(baseline.threadId()).orElseThrow();
              ThreadState template =
                  StoreTestSupport.thread(
                      otherThreadId, threadA.sessionId(), baseline.rootEntryId());
              tx.threads()
                  .insert(
                      new ThreadState(
                          template.id(),
                          template.sessionId(),
                          threadA.id(),
                          template.headEntryId(),
                          null,
                          "other-thread-same-session",
                          threadA.id(),
                          null,
                          ThreadKind.SUBAGENT,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0L,
                          1L,
                          0L,
                          template.createdAt(),
                          template.updatedAt()));
              Long stopId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          stopId,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          new StopPayload(TurnEndReason.USER_STOP, otherThreadId),
                          template.createdAt()));
              return stopId;
            });

    UUID requestId = UUID.randomUUID();
    IllegalArgumentException ownerError =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(baseline.threadId());
                      tx.stops()
                          .insertReceipts(
                              baseline.threadId(),
                              requestId,
                              List.of(
                                  new StoppedThreadReceipt(
                                      baseline.threadId(),
                                      requestId,
                                      foreignBoundary,
                                      0,
                                      List.of(),
                                      JobCancelReason.USER,
                                      null,
                                      null)));
                      return null;
                    }));
    assertEquals("stop boundary owner must match receipt thread", ownerError.getMessage());

    // 同一所有者 Thread 自己的 STOP 边界可绑定一次；第二条回执（不同 stopRequestId）绑定同一边界被拒绝。
    Long ownBoundary =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              Long stopId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          stopId,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          new StopPayload(TurnEndReason.USER_STOP, baseline.threadId()),
                          StoreTestSupport.T1));
              tx.stops()
                  .insertReceipts(
                      baseline.threadId(),
                      requestId,
                      List.of(
                          new StoppedThreadReceipt(
                              baseline.threadId(),
                              requestId,
                              stopId,
                              0,
                              List.of(),
                              JobCancelReason.USER,
                              baseline.threadId(),
                              TestIds.id(9001))));
              return stopId;
            });

    assertTrue(
        store
            .transaction(tx -> tx.stops().findByBoundary(baseline.threadId(), ownBoundary))
            .isPresent());
    assertEquals(
        requestId,
        store
            .transaction(tx -> tx.stops().findByBoundary(baseline.threadId(), ownBoundary))
            .orElseThrow()
            .stopRequestId());
    assertFalse(
        store.transaction(tx -> tx.stops().findByBoundary(otherThreadId, ownBoundary)).isPresent());

    UUID secondRequest = UUID.randomUUID();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  tx.stops()
                      .insertReceipts(
                          baseline.threadId(),
                          secondRequest,
                          List.of(
                              new StoppedThreadReceipt(
                                  baseline.threadId(),
                                  secondRequest,
                                  ownBoundary,
                                  0,
                                  List.of(),
                                  JobCancelReason.USER,
                                  null,
                                  null)));
                  return null;
                }));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StoppedThreadReceipt(
                baseline.threadId(),
                UUID.randomUUID(),
                null,
                0,
                List.of(),
                JobCancelReason.USER,
                baseline.threadId(),
                null));
  }
}
