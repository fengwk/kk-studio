package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.findJoin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.join.SubagentQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

/** 子代理准入路径的重放、追加、归属、额度、head、停止与事务回滚边界。 */
class SubagentTasksTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;
  private HarnessRuntimeTestSupport.Baseline parent;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    parent = HarnessRuntimeTestSupport.seedBaseline(store);
  }

  private static SubagentTaskRequest newRequest(Long invocation, Long parentId, String prompt) {
    return new SubagentTaskRequest(
        invocation,
        parentId,
        prompt,
        "agent",
        null,
        "delegated task",
        "call-1",
        TestIds.id(100_000L + (invocation)));
  }

  private static SubagentTaskRequest resumeRequest(
      Long invocation, Long parentId, String prompt, Long childId) {
    return new SubagentTaskRequest(
        invocation,
        parentId,
        prompt,
        null,
        childId,
        null,
        "call-resume",
        childId == null ? TestIds.id(100_000L + (invocation)) : null);
  }

  private SubagentTaskStart start(
      SubagentTaskRequest request, Long parentHead, int maxDepth, int maxChildren, int maxThreads) {
    return new SubagentTaskStart(
        request,
        parentHead,
        HarnessRuntimeTestSupport.settings().agentId(),
        maxDepth,
        maxChildren,
        maxThreads,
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

  private SubagentTaskStart start(SubagentTaskRequest request) {
    return start(
        request,
        runtime.findThreadState(request.parentThreadId()).orElseThrow().headEntryId(),
        5,
        5,
        5);
  }

  @Test
  void taskStartRequiresPositiveParentHeadAndAgentIds() {
    SubagentTaskRequest request = newRequest(TestIds.id(101), parent.threadId(), "task");
    SubagentTaskStart valid = start(request);
    for (long invalid : new long[] {0L, -1L}) {
      IllegalArgumentException headError =
          assertThrows(IllegalArgumentException.class, () -> start(request, invalid, 5, 5, 5));
      assertEquals("parentHeadEntryId must be positive", headError.getMessage());
      IllegalArgumentException agentError =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  new SubagentTaskStart(
                      request, valid.parentHeadEntryId(), invalid, 5, 5, 5, valid.input()));
      assertEquals("agentId must be positive", agentError.getMessage());
    }

    NullPointerException missingHead =
        assertThrows(NullPointerException.class, () -> start(request, null, 5, 5, 5));
    assertEquals("parentHeadEntryId", missingHead.getMessage());
    NullPointerException missingAgent =
        assertThrows(
            NullPointerException.class,
            () ->
                new SubagentTaskStart(
                    request, valid.parentHeadEntryId(), null, 5, 5, 5, valid.input()));
    assertEquals("agentId", missingAgent.getMessage());
  }

  @Test
  void joinReplayReturnsOriginalReceiptWithoutInputOrParentActivity() {
    Long invocation = TestIds.id(100);
    SubagentTaskRequest request = newRequest(invocation, parent.threadId(), "first");
    SubagentTaskReceipt first = runtime.startSubagentTask(start(request));
    assertFalse(first.appended());
    assertEquals(invocation, first.jobId());
    assertEquals("delegated task", first.title());

    runtime.stopRoot(parent.threadId());
    AtomicInteger calls = new AtomicInteger();
    SubagentTaskStart replayStart =
        new SubagentTaskStart(
            request,
            parent.rootEntryId(),
            HarnessRuntimeTestSupport.settings().agentId(),
            5,
            5,
            5,
            (thread, epoch) -> {
              calls.incrementAndGet();
              return new UserMessageCommandPayload(AgentMessage.user("other"));
            });

    assertEquals(first, runtime.findSubagentTask(request).orElseThrow());
    assertEquals(first, runtime.startSubagentTask(replayStart));
    assertEquals(0, calls.get());
    assertEquals(2L, runtime.findThreadState(first.threadId()).orElseThrow().nextCommandSequence());
  }

  @Test
  void appendAndCommandReplayShareOriginalJobWithoutNewJoin() {
    SubagentTaskReceipt initial =
        runtime.startSubagentTask(start(newRequest(TestIds.id(200), parent.threadId(), "initial")));
    SubagentTaskRequest appendReq =
        resumeRequest(TestIds.id(201), parent.threadId(), "more", initial.threadId());

    SubagentTaskReceipt appended = runtime.appendSubagentTask(appendReq).orElseThrow();
    assertTrue(appended.appended());
    assertEquals(initial.jobId(), appended.jobId());
    assertEquals(initial.threadId(), appended.threadId());
    assertEquals(
        3L, runtime.findThreadState(initial.threadId()).orElseThrow().nextCommandSequence());

    assertEquals(appended, runtime.findSubagentTask(appendReq).orElseThrow());
    assertEquals(appended, runtime.startSubagentTask(start(appendReq)));
    assertEquals(appended, runtime.appendSubagentTask(appendReq).orElseThrow());
    assertEquals(
        3L, runtime.findThreadState(initial.threadId()).orElseThrow().nextCommandSequence());
    assertEquals(
        1, store.<Integer>transaction(tx -> tx.joins().loadByChild(initial.threadId()).size()));
  }

  @Test
  void idleChildAppendReturnsEmptyWhileStartCreatesNewTaskOnSameThread() {
    Long childId = seedIdleSubagent(parent.threadId());
    SubagentTaskRequest appendReq =
        resumeRequest(TestIds.id(301), parent.threadId(), "next", childId);
    assertTrue(runtime.appendSubagentTask(appendReq).isEmpty());

    SubagentTaskStart create =
        new SubagentTaskStart(
            new SubagentTaskRequest(
                TestIds.id(301),
                parent.threadId(),
                "next",
                null,
                childId,
                "continued title",
                null,
                childId == null ? TestIds.id(100_000L + (TestIds.id(301))) : null),
            parent.rootEntryId(),
            HarnessRuntimeTestSupport.settings().agentId(),
            5,
            5,
            5,
            (thread, epoch) -> new UserMessageCommandPayload(AgentMessage.user("next")));
    SubagentTaskReceipt created = runtime.startSubagentTask(create);
    assertFalse(created.appended());
    assertEquals(childId, created.threadId());
    assertEquals(TestIds.id(301), created.jobId());
    assertEquals("continued title", created.title());
    assertEquals(2L, runtime.findThreadState(childId).orElseThrow().nextCommandSequence());
  }

  @Test
  void rejectsForeignParentOnAppendWithoutWriting() {
    SubagentTaskReceipt initial =
        runtime.startSubagentTask(start(newRequest(TestIds.id(400), parent.threadId(), "initial")));
    SubagentTaskRequest wrongParent =
        resumeRequest(TestIds.id(401), TestIds.id(999), "more", initial.threadId());
    assertThrows(
        SubagentTaskRejectedException.class, () -> runtime.appendSubagentTask(wrongParent));

    assertEquals(
        2L, runtime.findThreadState(initial.threadId()).orElseThrow().nextCommandSequence());
    assertTrue(findJoin(store, TestIds.id(401)).isEmpty());
  }

  @Test
  void parentHeadMismatchAndStoppedParentRejectWithoutAnyChildRows() {
    Long inv1 = TestIds.id(500);
    SubagentTaskStart wrongHead =
        start(newRequest(inv1, parent.threadId(), "task"), TestIds.id(999), 5, 5, 5);
    assertThrows(SubagentTaskRejectedException.class, () -> runtime.startSubagentTask(wrongHead));
    Long derived1 =
        new SubagentTaskRequest(
                inv1,
                parent.threadId(),
                "task",
                "agent",
                null,
                "delegated task",
                null,
                TestIds.id(100_000L + (inv1)))
            .childThreadId();
    assertTrue(runtime.findThreadState(derived1).isEmpty());
    assertTrue(findJoin(store, inv1).isEmpty());

    runtime.stopRoot(parent.threadId());
    Long inv2 = TestIds.id(501);
    SubagentTaskRequest stoppedReq = newRequest(inv2, parent.threadId(), "task");
    assertThrows(
        SubagentTaskRejectedException.class, () -> runtime.startSubagentTask(start(stoppedReq)));
    assertTrue(runtime.findThreadState(stoppedReq.childThreadId()).isEmpty());
    assertTrue(findJoin(store, inv2).isEmpty());
  }

  @Test
  void parentSingleConcurrencyGlobalConcurrencyAndDepthLimitsAreIndependent() {
    runtime.startSubagentTask(
        start(
            newRequest(TestIds.id(600), parent.threadId(), "one"), parent.rootEntryId(), 5, 1, 5));
    SubagentTaskRejectedException childQuota =
        assertThrows(
            SubagentQuotaExceededException.class,
            () ->
                runtime.startSubagentTask(
                    start(
                        newRequest(TestIds.id(601), parent.threadId(), "two"),
                        parent.rootEntryId(),
                        5,
                        1,
                        5)));
    assertEquals("parent join quota exceeded", childQuota.getMessage());

    var otherRoot = HarnessRuntimeTestSupport.seedBaseline(store);
    SubagentTaskRejectedException globalQuota =
        assertThrows(
            SubagentQuotaExceededException.class,
            () ->
                runtime.startSubagentTask(
                    start(
                        newRequest(TestIds.id(602), otherRoot.threadId(), "global"),
                        otherRoot.rootEntryId(),
                        5,
                        5,
                        1)));
    assertEquals("subagent concurrency quota exceeded", globalQuota.getMessage());

    SubagentTaskRejectedException depth =
        assertThrows(
            SubagentTaskRejectedException.class,
            () ->
                runtime.startSubagentTask(
                    start(
                        newRequest(TestIds.id(603), parent.threadId(), "deep"),
                        parent.rootEntryId(),
                        1,
                        5,
                        5)));
    assertEquals("join depth quota exceeded", depth.getMessage());
  }

  @Test
  void inputFailureRollsBackNewSessionThreadCommandAndJoin() {
    SubagentTaskRequest request = newRequest(TestIds.id(700), parent.threadId(), "rollback");
    int threadsBefore =
        store.<Integer>transaction(tx -> tx.threads().listByRoot(parent.threadId()).size());
    AtomicInteger calls = new AtomicInteger();
    SubagentTaskStart failing =
        new SubagentTaskStart(
            request,
            parent.rootEntryId(),
            HarnessRuntimeTestSupport.settings().agentId(),
            5,
            5,
            5,
            (thread, epoch) -> {
              calls.incrementAndGet();
              assertEquals(1L, thread.nextCommandSequence());
              throw new IllegalStateException("preflight boom");
            });
    assertThrows(IllegalStateException.class, () -> runtime.startSubagentTask(failing));
    assertEquals(1, calls.get());
    assertTrue(runtime.findThreadState(request.childThreadId()).isEmpty());
    assertTrue(findJoin(store, request.invocationId()).isEmpty());
    assertEquals(
        threadsBefore,
        store.<Integer>transaction(tx -> tx.threads().listByRoot(parent.threadId()).size()));
  }

  private Long seedIdleSubagent(Long parentId) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(new Session(sessionId, "child-session", T0));
          tx.entries()
              .insert(
                  new Entry(
                      rootEntryId,
                      sessionId,
                      null,
                      new RootPayload(HarnessRuntimeTestSupport.settings()),
                      T0));
          tx.threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      parentId,
                      rootEntryId,
                      null,
                      "idle-child",
                      parent.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return threadId;
        });
  }
}
