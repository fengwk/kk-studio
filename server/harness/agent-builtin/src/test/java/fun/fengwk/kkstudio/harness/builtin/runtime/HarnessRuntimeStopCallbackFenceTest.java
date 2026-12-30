package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T3;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T6;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.approveTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.markRunningTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.runtime;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModelFreeToolBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModelWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedToolWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.UUID;

/** Stop 删除已 claim 的 Work，使迟到的 Model/Tool callback 立即失去 ownership。 */
class HarnessRuntimeStopCallbackFenceTest {

  @Test
  void modelClaimCannotCommitAfterStop() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    HarnessRuntimeTestSupport.ModelBaseline baseline =
        seedModel(store, ModelInvocationStatus.RUNNING);
    seedThreadWork(store, baseline.threadId());
    seedModelWork(store, baseline.modelId());
    ClaimedWork claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.between(T3, T6), null)
                    .orElseThrow());

    HarnessRuntime runtime = runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(baseline.threadId(), TestIds.key(1), 0)));

    assertTrue(store.transaction(tx -> tx.work().lockClaimed(claim)).isEmpty());
    // stopModel 关闭 turn 后 Model 行被物理删除；迟到 callback 的 claim 也因 Work 已删而 no-op。
    assertTrue(
        store
            .transaction(tx -> builtin(store, tx).findModelInvocation(baseline.modelId()))
            .isEmpty());
  }

  @Test
  void toolClaimCannotCommitAfterStop() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedModelFreeToolBaseline(store);
    approveTool(store, baseline.toolId());
    markRunningTool(store, baseline.toolId());
    seedThreadWork(store, baseline.threadId());
    seedToolWork(store, baseline.toolId());
    ClaimedWork claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.TOOL, UUID.randomUUID(), Duration.between(T3, T6), null)
                    .orElseThrow());

    HarnessRuntime runtime = runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(baseline.threadId(), TestIds.key(1), 1)));

    assertTrue(store.transaction(tx -> tx.work().lockClaimed(claim)).isEmpty());
    // stopTools 关闭 turn 后全部 Tool 行被物理删除；迟到 callback 的 claim 也因 Work 已删而 no-op。
    assertTrue(store.transaction(tx -> tx.tools().find(baseline.toolId())).isEmpty());
  }
}
