package fun.fengwk.kkstudio.platform.harness.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeThreadSemanticsScenarioTest;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

class HarnessRuntimeStoppedParentDispatchTest {

  @Test
  void startupScanDispatchesOnlyUnrelatedWorkAfterParentStopped() {
    new HarnessRuntimeThreadSemanticsScenarioTest()
        .assertStoppedParentAfterScan(
            store -> {
              // 独立的待领取工作证明首次 wake 确实扫描并交接，避免空跑也通过。
              var other = DispatcherTestSupport.seedThread(store);
              List<WorkTarget> dispatched = new ArrayList<>();
              try (var dispatcher =
                  new HarnessWorkDispatcher(
                      TestIds.key(26),
                      store,
                      DispatcherTestSupport.config(),
                      Runnable::run,
                      Runnable::run,
                      new DispatcherTestSupport.RecordingScheduler(),
                      Map.of(
                          WorkTargetType.THREAD, claim -> dispatched.add(claim.target()),
                          BuiltinWorkType.MODEL, claim -> dispatched.add(claim.target())))) {
                dispatcher.start();
              }
              assertEquals(
                  List.of(new WorkTarget(WorkTargetType.THREAD, other.threadId())), dispatched);
            });
  }
}
