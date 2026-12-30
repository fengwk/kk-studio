package fun.fengwk.kkstudio.harness.runtime;


import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assertStopped;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.targetReceipt;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** StopCommand / StopResult record 校验：每一种被拒绝的形态都精确一致；并通过真实 Stop 验证 STOPPED TURN_END 持久化幂等键。 */
class StopRecordsTest {

  private static final ThreadState THREAD =
      new ThreadState(
          id(1L),
          id(2L),
          null,
          id(3L),
          CREATION_REQUEST_HASH,
          "main",
          id(1L),
          null,
          ThreadKind.USER,
          null,
          ThreadExecutionControl.RUNNABLE,
          0,
          1,
          0,
          Instant.ofEpochMilli(1),
          Instant.ofEpochMilli(1));

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime =
        HarnessRuntimeTestSupport.runtime(
            store, Clock.fixed(Instant.ofEpochMilli(3_000), ZoneOffset.UTC));
  }

  @Test
  void stopCommandRejectsInvalidShapes() {
    assertThrows(NullPointerException.class, () -> new StopCommand(null, key(1L), 0));
    assertThrows(NullPointerException.class, () -> new StopCommand(id(1L), null, 0));
    assertThrows(IllegalArgumentException.class, () -> new StopCommand(id(1L), key(1L), -1));
  }

  @Test
  void stopResultRejectsInvalidShapes() {
    assertThrows(NullPointerException.class, () -> new StopResult(true, null, List.of()));
    assertThrows(NullPointerException.class, () -> new StopResult(false, THREAD, null));
  }

  @Test
  void stopCommitCarriesEveryLocalCancellation() {
    StopResult result =
        new StopResult(
            false,
            THREAD,
            List.of(
                new StoppedThreadReceipt(
                    THREAD.id(), key(4L), id(3L), 0, List.of(), JobCancelReason.USER, null, null)));
    // Commit 同时承载任意数量的 Driver / Tool 本地取消（父与多子混合执行），不做单类型截断。
    StopControl.Commit commit = new StopControl.Commit(result, List.of(id(1L)), List.of(id(2L)));
    assertEquals(List.of(id(1L)), commit.driverExecutionIds());
    assertEquals(List.of(id(2L)), commit.toolExecutionIds());
    assertThrows(NullPointerException.class, () -> new StopControl.Commit(null, null, List.of()));
    assertThrows(NullPointerException.class, () -> new StopControl.Commit(result, null, null));
  }

  /** stopRequestId 只由持久停止回执表达，关闭在途 Turn 的 TURN_END 不重复携带。 */
  @Test
  void stopRequestIdIsPersistedOnlyOnTheStopReceipt() {
    var baseline = HarnessRuntimeTestSupport.seedOpenTurn(store);
    UUID stopRequestId = key(8L);
    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), stopRequestId, 0)));
    assertStopped(result);
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(result.thread().headEntryId()));
    assertEquals(
        "STOP",
        path.head().payload().type().name(),
        "无输入的 open INPUT Turn 经 history cut 后以 STOP 控制边界收尾");
    assertEquals(stopRequestId, targetReceipt(result).stopRequestId());
    assertEquals(path.head().id(), targetReceipt(result).stopBoundaryEntryId());
  }
}
