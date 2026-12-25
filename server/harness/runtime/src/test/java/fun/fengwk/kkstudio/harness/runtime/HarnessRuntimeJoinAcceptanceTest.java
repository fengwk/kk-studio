package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.SubagentQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

class HarnessRuntimeJoinAcceptanceTest {
  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  private ThreadState root() {
    var baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    HarnessRuntimeTestSupport.submitUserTurn(
        runtime, baseline.threadId(), baseline.rootEntryId(), UUID.randomUUID(), "root input");
    return runtime.findThreadState(baseline.threadId()).orElseThrow();
  }

  private static SubagentTaskRequest newTask(UUID invocation, UUID parent, String prompt) {
    return new SubagentTaskRequest(
        invocation, parent, prompt, "assistant", 3, null, "Agent execution", null);
  }

  private static SubagentTaskStart subagentStart(
      SubagentTaskRequest request,
      UUID parentHead,
      int maxDepth,
      int maxChildren,
      int maxThreads,
      Function<ThreadState, UserMessageCommandPayload> input) {
    BranchSettings settings = HarnessRuntimeTestSupport.settings();
    return new SubagentTaskStart(
        request,
        parentHead,
        settings.agentId(),
        request.maxTurns(),
        maxDepth,
        maxChildren,
        maxThreads,
        input != null
            ? input
            : thread ->
                new UserMessageCommandPayload(
                    AgentMessage.user(request.prompt()),
                    TurnControlCommands.identity(
                        request.invocationId(), thread.id(), thread.headEntryId(), settings),
                    null,
                    null,
                    null));
  }

  private SubagentTaskStart subagentStart(SubagentTaskRequest request) {
    UUID parentHead = runtime.findThreadState(request.parentThreadId()).orElseThrow().headEntryId();
    return subagentStart(request, parentHead, 5, 5, 5, null);
  }

  private static ThreadState startNewChild(HarnessRuntime runtime, SubagentTaskStart start) {
    SubagentTaskReceipt receipt = runtime.startSubagentTask(start);
    return runtime.findThreadState(receipt.threadId()).orElseThrow();
  }

  @Test
  void pluginTaskAcceptsRootCommandAndReceiptInSameTransactionAndReplays() {
    UUID taskId = TestIds.id(10);
    ThreadState first =
        runtime.startPluginTask(
            taskId,
            HarnessRuntimeTestSupport.settings().agentId(),
            "Run plugin prompt",
            thread -> new UserMessageCommandPayload(AgentMessage.user("prompt")));
    ThreadJoin join = runtime.findJoin(taskId).orElseThrow();
    assertEquals(taskId, first.sessionId());
    assertEquals(1L, join.sourceCommandSequence());
    assertEquals(JoinDelivery.RECEIPT_ONLY, join.delivery());
    assertNull(join.parentThreadId());
    assertEquals(ThreadExecutionControl.RUNNABLE, first.executionControl());
    assertFalse(join.matched());

    ThreadState replayed =
        runtime.startPluginTask(
            taskId,
            HarnessRuntimeTestSupport.settings().agentId(),
            "Run plugin prompt",
            thread -> {
              throw new IllegalStateException("replay must not build input");
            });
    assertEquals(first, replayed);
    assertEquals(join, runtime.findJoin(taskId).orElseThrow());
  }

  @Test
  void parentAndNestedChildArePermanentAndInputFailureRollsBackEverything() {
    ThreadState root = root();
    SubagentTaskRequest firstRequest = newTask(TestIds.id(22), root.id(), "first child");
    ThreadState first = startNewChild(runtime, subagentStart(firstRequest));

    SubagentTaskRequest secondRequest = newTask(TestIds.id(25), first.id(), "nested child");
    assertThrows(
        IllegalStateException.class,
        () ->
            runtime.startSubagentTask(
                subagentStart(
                    secondRequest,
                    first.headEntryId(),
                    5,
                    5,
                    5,
                    thread -> {
                      throw new IllegalStateException("reject");
                    })));
    assertTrue(runtime.findJoin(secondRequest.invocationId()).isEmpty());
    assertTrue(runtime.findThreadState(secondRequest.childThreadId()).isEmpty());
    assertEquals(
        List.of(first.id(), root.id()),
        store.transaction(tx -> tx.threads().findAncestorChain(first.id())));

    ThreadState second = startNewChild(runtime, subagentStart(secondRequest));
    assertEquals(
        List.of(second.id(), first.id(), root.id()),
        store.transaction(tx -> tx.threads().findAncestorChain(second.id())));
  }

  @Test
  void childQuotaRejectsWithoutOrphanAndSameInvocationReplaysOriginalReceipt() {
    ThreadState root = root();
    UUID parent = root.id();
    SubagentTaskRequest firstRequest = newTask(TestIds.id(34), parent, "first");
    SubagentTaskReceipt first = runtime.startSubagentTask(subagentStart(firstRequest));

    assertThrows(
        SubagentQuotaExceededException.class,
        () ->
            runtime.startSubagentTask(
                subagentStart(
                    newTask(TestIds.id(35), parent, "over quota"),
                    root.headEntryId(),
                    5,
                    1,
                    5,
                    null)));
    assertTrue(runtime.findJoin(TestIds.id(35)).isEmpty());

    SubagentTaskReceipt replay = runtime.startSubagentTask(subagentStart(firstRequest));
    assertEquals(first, replay);
    assertEquals(1, store.<Integer>transaction(tx -> tx.threads().listChildren(parent).size()));
  }

  @Test
  void stoppedParentMaterializesChildResultWithoutQueueingDelivery() {
    ThreadState root = root();
    UUID parentId = root.id();
    SubagentTaskRequest request = newTask(TestIds.id(42), parentId, "child work");
    ThreadState child = startNewChild(runtime, subagentStart(request));

    long parentVersion = runtime.findThreadState(parentId).orElseThrow().version();
    StopResult stopResult =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(parentId, TestIds.id(45), parentVersion)));
    assertEquals(ThreadExecutionControl.STOPPED, stopResult.thread().executionControl());
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(child.id()).orElseThrow().executionControl());

    ThreadJoin settled = runtime.findJoin(request.invocationId()).orElseThrow();
    assertTrue(settled.matched());
    assertNotNull(settled.deliveryCommandSequence());
    assertEquals(0, store.<Integer>transaction(tx -> tx.joins().countIncompleteChildren(parentId)));
    assertTrue(parentHistoryContainsNotification(parentId));
    assertTrue(store.transaction(tx -> tx.commands().listQueued(parentId)).isEmpty());
    assertTrue(
        store
            .transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, parentId)))
            .isEmpty());
  }

  private boolean parentHistoryContainsNotification(UUID threadId) {
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().find(threadId).orElseThrow();
          EntryPath path = tx.entries().loadPath(thread.headEntryId());
          for (Entry entry : path.entries()) {
            if (entry.payload() instanceof NotificationPayload) {
              return true;
            }
          }
          return false;
        });
  }

  @Test
  void parentExecutionControlUnchangedByChildCreationAndAppend() {
    ThreadState parent = root();
    ThreadState child =
        startNewChild(runtime, subagentStart(newTask(TestIds.id(62), parent.id(), "child")));

    SubagentTaskRequest appendRequest =
        new SubagentTaskRequest(
            TestIds.id(65), parent.id(), "child progress", null, null, child.id(), null, null);
    SubagentTaskReceipt appended =
        runtime
            .appendSubagentTask(subagentStart(appendRequest, parent.headEntryId(), 5, 5, 5, null))
            .orElseThrow();
    assertTrue(appended.appended());
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.findThreadState(parent.id()).orElseThrow().executionControl());
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.findThreadState(child.id()).orElseThrow().executionControl());
  }

  @Test
  void quotaCountsIncompleteChildJoinsAndDepthQuota() {
    ThreadState parent = root();
    UUID parentId = parent.id();
    UUID parentHead = parent.headEntryId();

    ThreadState child1 =
        startNewChild(
            runtime,
            subagentStart(newTask(TestIds.id(72), parentId, "c1"), parentHead, 5, 1, 5, null));
    UUID child1Id = child1.id();
    assertEquals(1, store.<Integer>transaction(tx -> tx.joins().countIncompleteChildren(parentId)));

    SubagentTaskRequest secondRequest = newTask(TestIds.id(75), parentId, "c2");
    assertThrows(
        SubagentQuotaExceededException.class,
        () -> runtime.startSubagentTask(subagentStart(secondRequest, parentHead, 5, 1, 5, null)));
    assertTrue(runtime.findThreadState(secondRequest.childThreadId()).isEmpty());
    assertTrue(runtime.findJoin(secondRequest.invocationId()).isEmpty());

    long child1Version = runtime.findThreadState(child1Id).orElseThrow().version();
    runtime.stopTurn(
        TurnControlCommands.stop(
            runtime, new StopCommand(child1Id, TestIds.id(78), child1Version)));
    assertTrue(runtime.findJoin(TestIds.id(72)).orElseThrow().matched());
    assertEquals(0, store.<Integer>transaction(tx -> tx.joins().countIncompleteChildren(parentId)));

    ThreadState child2 =
        startNewChild(runtime, subagentStart(secondRequest, parentHead, 5, 1, 5, null));
    assertEquals(2L, child2.nextCommandSequence());
    assertEquals(1, store.<Integer>transaction(tx -> tx.joins().countIncompleteChildren(parentId)));

    SubagentTaskRequest tooDeepRequest = newTask(TestIds.id(79), parentId, "deep");
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runtime.startSubagentTask(subagentStart(tooDeepRequest, parentHead, 1, 5, 5, null)));
    assertTrue(runtime.findThreadState(tooDeepRequest.childThreadId()).isEmpty());
    assertTrue(runtime.findJoin(tooDeepRequest.invocationId()).isEmpty());
  }

  @Test
  void globalSubagentConcurrencyCapReleasesOnJoinTermination() {
    ThreadState rootA = root();
    ThreadState rootB = root();
    UUID parentA = rootA.id();
    UUID parentB = rootB.id();

    SubagentTaskStart a1 =
        subagentStart(newTask(TestIds.id(2202), parentA, "a1"), rootA.headEntryId(), 5, 5, 2, null);
    ThreadState childA1 = startNewChild(runtime, a1);
    startNewChild(
        runtime,
        subagentStart(
            newTask(TestIds.id(2212), parentB, "b1"), rootB.headEntryId(), 5, 5, 2, null));
    assertEquals(2, activeSubagentJoinCount());

    ThreadState pluginRoot =
        runtime.startPluginTask(
            TestIds.id(2218),
            HarnessRuntimeTestSupport.settings().agentId(),
            "plugin",
            thread -> new UserMessageCommandPayload(AgentMessage.user("plugin")));
    assertEquals(2L, pluginRoot.nextCommandSequence());
    assertNull(runtime.findJoin(TestIds.id(2218)).orElseThrow().parentThreadId());
    assertEquals(2, activeSubagentJoinCount());

    SubagentTaskRequest a2Request = newTask(TestIds.id(2205), parentA, "a2");
    assertThrows(
        SubagentQuotaExceededException.class,
        () ->
            runtime.startSubagentTask(
                subagentStart(a2Request, rootA.headEntryId(), 5, 5, 2, null)));
    assertTrue(runtime.findThreadState(a2Request.childThreadId()).isEmpty());
    assertTrue(runtime.findJoin(a2Request.invocationId()).isEmpty());

    ThreadState replayed = startNewChild(runtime, a1);
    assertEquals(childA1, replayed);
    assertEquals(2, activeSubagentJoinCount());

    long childA1Version = runtime.findThreadState(childA1.id()).orElseThrow().version();
    runtime.stopTurn(
        TurnControlCommands.stop(
            runtime, new StopCommand(childA1.id(), TestIds.id(2215), childA1Version)));
    assertEquals(1, activeSubagentJoinCount());

    ThreadState childA3 =
        startNewChild(
            runtime,
            subagentStart(
                newTask(TestIds.id(2208), parentA, "a3"),
                runtime.findThreadState(parentA).orElseThrow().headEntryId(),
                5,
                5,
                2,
                null));
    assertEquals(2L, childA3.nextCommandSequence());
    assertEquals(2, activeSubagentJoinCount());
  }

  private int activeSubagentJoinCount() {
    return store.transaction(tx -> tx.joins().countIncompleteSubagent());
  }

  @Test
  void joinAcceptanceBoundaryRejections() {
    ThreadState root = root();
    UUID parentId = root.id();

    assertThrows(
        SubagentTaskRejectedException.class,
        () ->
            runtime.startSubagentTask(
                subagentStart(
                    newTask(TestIds.id(97), parentId, "wrong head"),
                    TestIds.id(888),
                    5,
                    5,
                    5,
                    null)));

    long parentVersion = runtime.findThreadState(parentId).orElseThrow().version();
    runtime.stopTurn(
        TurnControlCommands.stop(
            runtime, new StopCommand(parentId, TestIds.id(100), parentVersion)));
    UUID stoppedHead = runtime.findThreadState(parentId).orElseThrow().headEntryId();
    SubagentTaskRequest stoppedReq = newTask(TestIds.id(101), parentId, "late");
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runtime.startSubagentTask(subagentStart(stoppedReq, stoppedHead, 5, 5, 5, null)));
    assertTrue(runtime.findThreadState(stoppedReq.childThreadId()).isEmpty());
    assertTrue(runtime.findJoin(stoppedReq.invocationId()).isEmpty());

    UUID missingParent = TestIds.id(777);
    assertThrows(
        SubagentTaskRejectedException.class,
        () ->
            runtime.startSubagentTask(
                subagentStart(
                    newTask(TestIds.id(105), missingParent, "orphan"),
                    stoppedHead,
                    5,
                    5,
                    5,
                    null)));
    assertTrue(runtime.findJoin(TestIds.id(105)).isEmpty());
  }

  @Test
  void stoppedParentRejectsLateTaskJoinUntilResumedAndKeepsOtherChildrenStopped() {
    ThreadState root = root();
    UUID parentId = root.id();
    ThreadState olderChild =
        startNewChild(runtime, subagentStart(newTask(TestIds.id(3090), parentId, "older")));
    long parentVersion = runtime.findThreadState(parentId).orElseThrow().version();
    runtime.stopTurn(
        TurnControlCommands.stop(
            runtime, new StopCommand(parentId, TestIds.id(3102), parentVersion)));
    UUID stoppedHead = runtime.findThreadState(parentId).orElseThrow().headEntryId();

    SubagentTaskRequest rejectedRequest = newTask(TestIds.id(3103), parentId, "late");
    assertThrows(
        SubagentTaskRejectedException.class,
        () ->
            runtime.startSubagentTask(subagentStart(rejectedRequest, stoppedHead, 5, 5, 5, null)));
    assertTrue(runtime.findJoin(rejectedRequest.invocationId()).isEmpty());
    assertTrue(runtime.findThreadState(rejectedRequest.childThreadId()).isEmpty());

    HarnessRuntimeTestSupport.submitUserTurn(
        runtime, parentId, stoppedHead, TestIds.id(3106), "resume parent");
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.findThreadState(parentId).orElseThrow().executionControl());
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(olderChild.id()).orElseThrow().executionControl());

    ThreadState acceptedChild =
        startNewChild(
            runtime,
            subagentStart(
                newTask(TestIds.id(3107), parentId, "after"), stoppedHead, 5, 5, 5, null));
    assertEquals(2L, acceptedChild.nextCommandSequence());
    assertEquals(parentId, runtime.findJoin(TestIds.id(3107)).orElseThrow().parentThreadId());
  }

  @Test
  void replayLocksExistingParentChainInAscendingOrder() {
    ThreadState parent = root();
    SubagentTaskRequest request = newTask(TestIds.id(2102), parent.id(), "child");
    SubagentTaskStart start = subagentStart(request);

    SubagentTaskReceipt created = runtime.startSubagentTask(start);
    ThreadState first = runtime.findThreadState(created.threadId()).orElseThrow();
    assertEquals(2L, first.nextCommandSequence());
    SubagentTaskReceipt replayed = runtime.startSubagentTask(start);
    assertEquals(created, replayed);
    assertEquals(
        1, store.<Integer>transaction(tx -> tx.threads().listChildren(parent.id()).size()));
  }

  @Test
  void startSubagentTaskAddsInputToRunningChildInsteadOfCreatingSecondJoin() {
    ThreadState parent = root();
    ThreadState child =
        startNewChild(runtime, subagentStart(newTask(TestIds.id(902), parent.id(), "one")));
    SubagentTaskRequest resume =
        new SubagentTaskRequest(
            TestIds.id(905), parent.id(), "more work", null, null, child.id(), null, null);

    SubagentTaskReceipt appended = runtime.startSubagentTask(subagentStart(resume));
    assertTrue(appended.appended());
    assertEquals(TestIds.id(902), appended.jobId());
    assertTrue(runtime.findJoin(resume.invocationId()).isEmpty());
    assertEquals(
        1, store.<Integer>transaction(tx -> tx.joins().countIncompleteChildren(parent.id())));
    assertEquals(3L, runtime.findThreadState(child.id()).orElseThrow().nextCommandSequence());
  }

  @Test
  void appendReplayByCommandKeyPreventsDuplicateExecutionAndRejectsForeignParent() {
    ThreadState parent = root();
    ThreadState other = root();
    ThreadState child =
        startNewChild(runtime, subagentStart(newTask(TestIds.id(4954), parent.id(), "task")));
    UUID invocation = TestIds.id(4955);
    SubagentTaskRequest append =
        new SubagentTaskRequest(
            invocation, parent.id(), "more", null, null, child.id(), null, null);

    SubagentTaskReceipt first = runtime.startSubagentTask(subagentStart(append));
    assertTrue(first.appended());
    SubagentTaskReceipt replay = runtime.startSubagentTask(subagentStart(append));
    assertEquals(first, replay);
    assertEquals(3L, runtime.findThreadState(child.id()).orElseThrow().nextCommandSequence());
    assertEquals(2, store.<Integer>transaction(tx -> tx.commands().listQueued(child.id()).size()));
    assertTrue(runtime.findJoin(invocation).isEmpty());

    SubagentTaskRequest foreignParent =
        new SubagentTaskRequest(
            TestIds.id(4957), other.id(), "more", null, null, child.id(), null, null);
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runtime.appendSubagentTask(subagentStart(foreignParent)));
  }

  @Test
  void startSubagentTaskOnMissingResumeThreadCreatesNoRows() {
    ThreadState parent = root();
    UUID missingThread = TestIds.id(4900);
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            TestIds.id(4901), parent.id(), "resume", null, null, missingThread, null, null);
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runtime.startSubagentTask(subagentStart(request)));
    assertTrue(runtime.findThreadState(missingThread).isEmpty());
    assertTrue(runtime.findJoin(request.invocationId()).isEmpty());
  }
}
