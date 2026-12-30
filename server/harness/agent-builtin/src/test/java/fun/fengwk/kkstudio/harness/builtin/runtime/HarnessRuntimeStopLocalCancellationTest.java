package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.approveTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.assertStopped;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.markRunningTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModelWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedToolBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedToolWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.succeedTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.targetReceipt;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * Stop 进程内的本地取消：invocation id 仅在 durable 事务提交后才下发，terminal sibling 被排除， 每次失败都相互隔离，replay/idle
 * 调用绝不会取消某个执行。
 */
class HarnessRuntimeStopLocalCancellationTest {

  @Test
  void modelExecutionIsCancelledOnlyAfterTheDurableCommit() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    HarnessRuntimeTestSupport.ModelBaseline baseline =
        seedModel(store, ModelInvocationStatus.READY);
    seedThreadWork(store, baseline.threadId());
    seedModelWork(store, baseline.modelId());
    List<Long> modelCalls = new ArrayList<>();
    List<Long> toolCalls = new ArrayList<>();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(
            store,
            Clock.fixed(T5, ZoneOffset.UTC),
            invocationId -> {
              modelCalls.add(invocationId);
              // 本地取消回调在 Stop 事务提交后执行：Model 行已被 stopModel 物理删除。
              assertTrue(
                  store
                      .transaction(tx -> builtin(store, tx).findModelInvocation(invocationId))
                      .isEmpty());
              assertFalse(
                  store
                      .transaction(
                          tx -> tx.work().find(new WorkTarget(BuiltinWorkType.MODEL, invocationId)))
                      .isPresent());
            },
            toolCalls::add);

    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.key(1), 0)));

    assertStopped(result);
    assertEquals(List.of(baseline.modelId()), modelCalls);
    assertTrue(toolCalls.isEmpty());
  }

  @Test
  void toolCancellationIncludesOnlyOriginallyNonTerminalSiblings() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    HarnessRuntimeTestSupport.MultiToolBaseline baseline = seedToolBaseline(store, 3);
    List<Long> ids = baseline.toolIds();
    approveTool(store, ids.get(1));
    markRunningTool(store, ids.get(1));
    approveTool(store, ids.get(2));
    markRunningTool(store, ids.get(2));
    succeedTool(store, ids.get(2));
    seedThreadWork(store, baseline.threadId());
    for (Long id : ids) {
      seedToolWork(store, id);
    }
    List<Long> modelCalls = new ArrayList<>();
    List<Long> toolCalls = new ArrayList<>();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(
            store,
            Clock.fixed(T5, ZoneOffset.UTC),
            modelCalls::add,
            invocationId -> {
              toolCalls.add(invocationId);
              // 本地取消回调在 Stop 事务提交后执行：stopTools 已删除全部 child Tool 行。
              assertTrue(store.transaction(tx -> tx.tools().find(invocationId)).isEmpty());
              assertFalse(
                  store
                      .transaction(
                          tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, invocationId)))
                      .isPresent());
            });

    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(baseline.threadId(), TestIds.key(1), 1)));

    // 工具批次的 Model 已成功挂接：Stop 也不会下发任何模型本地取消。
    assertTrue(modelCalls.isEmpty());
    assertEquals(List.of(ids.get(0), ids.get(1)), toolCalls);
    // 已 terminal 的 SUCCEEDED sibling 不在取消列表中；其 ToolResult Entry 仍然存在并标记 SUCCEEDED。
    ThreadState thread =
        store.transaction(tx -> tx.threads().lock(baseline.threadId()).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(thread.headEntryId()));
    List<Entry> toolResults =
        path.entries().stream()
            .filter(
                e ->
                    e.payload() instanceof MessagePayload
                        && ((MessagePayload) e.payload()).toolResultMetadata() != null)
            .toList();
    assertEquals(baseline.toolIds().size(), toolResults.size());
    // callIndex 2 的 sibling 已 terminal（SUCCEEDED）：它的 ToolResult Entry 仍标记 SUCCEEDED。
    Entry succeededEntry =
        toolResults.stream()
            .filter(e -> ((MessagePayload) e.payload()).toolResultMetadata().callIndex() == 2)
            .findFirst()
            .orElseThrow();
    assertEquals(
        ToolResultStatus.SUCCEEDED,
        ((MessagePayload) succeededEntry.payload()).toolResultMetadata().status());
    assertFalse(((MessagePayload) succeededEntry.payload()).toolResultMetadata().synthetic());
  }

  @Test
  void cancellationFailuresAreIsolatedFromTheCommittedStopAndFromEachOther() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    HarnessRuntimeTestSupport.MultiToolBaseline baseline = seedToolBaseline(store, 2);
    List<Long> calls = new ArrayList<>();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(
            store,
            Clock.fixed(T5, ZoneOffset.UTC),
            ignored -> {},
            invocationId -> {
              calls.add(invocationId);
              throw new IllegalStateException("local cancellation failed");
            });

    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.key(1), 1)));

    assertStopped(result);
    assertEquals(baseline.toolIds(), calls);
    // 本地取消失败仅记日志：durable Stop 仍然删除全部 child Tool 行并 append CANCELLED ToolResult Entries。
    for (Long id : baseline.toolIds()) {
      assertTrue(store.transaction(tx -> tx.tools().find(id)).isEmpty());
    }
    ThreadState thread =
        store.transaction(tx -> tx.threads().lock(baseline.threadId()).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(thread.headEntryId()));
    List<ToolResultStatus> statuses =
        path.entries().stream()
            .filter(
                e ->
                    e.payload() instanceof MessagePayload
                        && ((MessagePayload) e.payload()).toolResultMetadata() != null)
            .map(e -> ((MessagePayload) e.payload()).toolResultMetadata().status())
            .toList();
    assertEquals(baseline.toolIds().size(), statuses.size());
    assertTrue(statuses.stream().allMatch(s -> s == ToolResultStatus.CANCELLED));
  }

  @Test
  void replayAndIdleStopsDoNotRepeatLocalCancellation() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    HarnessRuntimeTestSupport.ModelBaseline active = seedModel(store, ModelInvocationStatus.READY);
    List<Long> calls = new ArrayList<>();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(
            store, Clock.fixed(T5, ZoneOffset.UTC), calls::add, ignored -> {});
    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(active.threadId(), TestIds.key(1), 0)));
    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(active.threadId(), TestIds.key(1), 0)));
    assertEquals(List.of(active.modelId()), calls);

    HarnessRuntimeTestSupport.Baseline idle = seedBaseline(store);
    runtime.stopRoot(idle.threadId());
    assertEquals(List.of(active.modelId()), calls);
  }

  /** Stop 收敛审批中的 sibling，并在推进 head 后通知 Driver。 */
  @Test
  void stopCancelsWaitingApprovalToolSiblingAndAdvancesHead() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    FakeAgentDriver fakeDriver = new FakeAgentDriver("fake-driver");
    BranchSettings fakeSettings =
        new BranchSettings(id(104), new ExecutionSelection(fakeDriver.id(), "{}"));
    HarnessRuntimeTestSupport.MultiToolBaseline baseline = seedToolBaseline(store, 2, fakeSettings);
    assertNull(baseline.modelId());
    assertTrue(
        store
            .transaction(
                tx ->
                    builtin(store, tx)
                        .findModelInvocationByTurn(
                            baseline.threadId(), baseline.turnStartEntryId()))
            .isEmpty());
    List<Long> ids = baseline.toolIds();
    Long waitingToolId = ids.get(0);
    Long readyToolId = ids.get(1);
    setWaitingApproval(store, waitingToolId);

    seedThreadWork(store, baseline.threadId());
    seedToolWork(store, waitingToolId);
    seedToolWork(store, readyToolId);

    List<Long> cancelledTools = new ArrayList<>();
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(
                List.of(
                    fakeDriver,
                    HarnessRuntimeTestSupport.driver(
                        store, HarnessRuntimeTestSupport.UNUSED_RESOLVER))),
            HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER,
            invocationId -> {},
            cancelledTools::add,
            ignored -> {});

    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.key(1), 1)));
    assertStopped(result);

    // 两个兄弟工具均被取消并物化；本地取消回调按调用顺序执行。
    assertEquals(ids, cancelledTools);
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(thread.headEntryId()));
    for (Long toolId : ids) {
      assertTrue(store.transaction(tx -> tx.tools().find(toolId)).isEmpty());
      List<MessagePayload> results =
          path.entries().stream()
              .map(Entry::payload)
              .filter(MessagePayload.class::isInstance)
              .map(MessagePayload.class::cast)
              .filter(
                  payload ->
                      payload.toolResultMetadata() != null
                          && toolId.equals(payload.toolResultMetadata().invocationId()))
              .toList();
      assertEquals(1, results.size());
      assertEquals(ToolResultStatus.CANCELLED, results.getFirst().toolResultMetadata().status());
    }

    assertEquals(result.thread().headEntryId(), targetReceipt(result).stopBoundaryEntryId());
  }
}
