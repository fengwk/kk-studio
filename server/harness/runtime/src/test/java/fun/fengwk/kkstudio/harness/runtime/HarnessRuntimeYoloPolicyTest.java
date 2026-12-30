package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;

/** Thread YOLO 开关的作用域与委派子 Thread 的关系。 */
class HarnessRuntimeYoloPolicyTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime =
        HarnessRuntimeTestSupport.runtime(
            store, Clock.fixed(HarnessRuntimeTestSupport.T0, ZoneOffset.UTC));
  }

  /** 子 Session 创建在树锁内派生真实执行根：子与孙都指向执行根，不跟随中间节点，也不携带自身开关。 */
  @Test
  void childSessionCreationInheritsTheExecutionRoot() {
    HarnessRuntimeTestSupport.Baseline root = HarnessRuntimeTestSupport.seedBaseline(store);

    ThreadState child =
        startChild(root.threadId(), root.rootEntryId(), TestIds.id(1001), "child work");
    assertEquals(root.threadId(), child.rootThreadId());
    assertFalse(child.yoloEnabled());

    ThreadState grandChild =
        startChild(child.id(), child.headEntryId(), TestIds.id(1002), "grandchild work");
    assertEquals(root.threadId(), grandChild.rootThreadId());
    assertEquals(child.id(), grandChild.parentThreadId());
  }

  /** Real same-session branch is an independent root with YOLO disabled. */
  @Test
  void executionBranchCreatesAnIndependentRootWithYoloDisabled() {
    HarnessRuntimeTestSupport.ContinuationBaseline root =
        HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    var receipt =
        HarnessRuntimeTestSupport.createBranch(
            runtime, root.threadId(), root.turnEndEntryId(), TestIds.id(203), "branch");
    ThreadState branch = runtime.findThreadState(receipt.threadId()).orElseThrow();

    assertFalse(branch.yoloEnabled());
    assertEquals(branch.id(), branch.rootThreadId());
    assertNull(branch.parentThreadId());
  }

  /** 重放已有子任务不受根 YOLO 开关变化影响：直接返回原回执，子 Thread version 不变。 */
  @Test
  void childCreationReplaySurvivesRootToggle() {
    HarnessRuntimeTestSupport.Baseline root = HarnessRuntimeTestSupport.seedBaseline(store);
    var frozen =
        TurnControlCommands.identity(
            TestIds.id(705),
            root.threadId(),
            root.rootEntryId(),
            HarnessRuntimeTestSupport.settings());
    var admitted =
        runtime.submitTurn(
            new TurnCommand.Start(
                root.threadId(),
                TestIds.id(700),
                TestIds.key(706),
                root.rootEntryId(),
                null,
                AgentMessage.user("delegate"),
                frozen.agent(),
                frozen.placement(),
                TestIds.id(999L)),
            AcceptancePreflight.IDENTITY);
    Long invocation = TestIds.id(3001);
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            invocation,
            root.threadId(),
            "child work",
            "assistant",
            3,
            null,
            "child",
            null,
            TestIds.id(100_000L + (invocation)));

    SubagentTaskReceipt first = runtime.startSubagentTask(start(request, root.rootEntryId()));
    ThreadState created = thread(first.threadId());
    long childVersion = created.version();

    long rootVersionBefore = thread(root.threadId()).version();
    runtime.setTurnYolo(root.threadId(), admitted.controlId(), TestIds.id(700), true);
    assertEquals(rootVersionBefore + 1, thread(root.threadId()).version());

    SubagentTaskReceipt replay = runtime.startSubagentTask(start(request, root.rootEntryId()));
    assertEquals(first, replay);
    assertEquals(childVersion, thread(first.threadId()).version());
  }

  private ThreadState startChild(
      Long parentThreadId, Long parentHead, Long invocation, String prompt) {
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            invocation,
            parentThreadId,
            prompt,
            "assistant",
            3,
            null,
            "child",
            null,
            TestIds.id(100_000L + (invocation)));
    SubagentTaskReceipt receipt = runtime.startSubagentTask(start(request, parentHead));
    return thread(receipt.threadId());
  }

  private static SubagentTaskStart start(SubagentTaskRequest request, Long parentHead) {
    return new SubagentTaskStart(
        request,
        parentHead,
        HarnessRuntimeTestSupport.settings().agentId(),
        3,
        5,
        5,
        5,
        (thread, epoch) ->
            new UserMessageCommandPayload(
                AgentMessage.user(request.prompt()),
                TurnControlCommands.identity(
                    request.invocationId(),
                    thread.id(),
                    thread.headEntryId(),
                    HarnessRuntimeTestSupport.settings()),
                null,
                null));
  }

  private ThreadState thread(Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
  }
}
