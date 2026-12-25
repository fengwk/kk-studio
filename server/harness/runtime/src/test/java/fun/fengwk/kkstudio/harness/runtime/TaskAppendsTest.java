package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.TaskAppendReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;

/** 子任务追加入口 TaskAppends 的重放、归属与准入边界。 */
class TaskAppendsTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;
  private HarnessRuntimeTestSupport.Baseline parent;
  private ThreadState child;
  private UUID childInvocation;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    parent = seedBaseline(store);
    childInvocation = TestIds.id(1001);
    SpawnTestSupport.Ticket ticket =
        SpawnTestSupport.Ticket.task(
            childInvocation,
            parent.threadId(),
            parent.rootEntryId(),
            SpawnTestSupport.HASH,
            "agent",
            null,
            5,
            5,
            5);
    ThreadState created =
        SpawnTestSupport.acceptAndJoin(
            runtime,
            SpawnTestSupport.child(101, 102, parent.threadId()),
            StoreTestSupport.branchSettings(),
            ticket,
            AcceptancePreflight.IDENTITY);
    child = runtime.findThreadState(created.id()).orElseThrow();
  }

  private static SubagentTaskRequest append(
      UUID invocationId, UUID parentId, String prompt, Integer maxTurns, UUID resumeThreadId) {
    return new SubagentTaskRequest(
        invocationId,
        parentId,
        prompt,
        "agent",
        maxTurns,
        resumeThreadId,
        "append-task",
        "append-call");
  }

  @Test
  void nullResumeThreadReturnsEmpty() {
    SubagentTaskRequest request =
        append(TestIds.id(2001), parent.threadId(), "new task", null, null);
    assertTrue(runtime.appendSubagentTask(request).isEmpty());
    assertTrue(runtime.findSubagentTaskAppend(request).isEmpty());
  }

  @Test
  void rejectsParentMismatchBeforeAppending() {
    UUID wrongParent = TestIds.id(2002);
    SubagentTaskRequest request = append(TestIds.id(2003), wrongParent, "more", null, child.id());
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> runtime.appendSubagentTask(request));
    assertEquals("subagent thread does not belong to this parent", error.getMessage());
  }

  @Test
  void exactReplayReturnsSameJobAndChangedPromptIsRejected() {
    SubagentTaskRequest request =
        append(TestIds.id(2004), parent.threadId(), "more work", null, child.id());
    TaskAppendReceipt first = runtime.appendSubagentTask(request).orElseThrow();
    assertEquals(childInvocation, first.jobId());
    assertEquals(child.id(), first.threadId());

    assertEquals(first, runtime.findSubagentTaskAppend(request).orElseThrow());
    assertEquals(first, runtime.appendSubagentTask(request).orElseThrow());
    assertEquals(3L, runtime.findThreadState(child.id()).orElseThrow().nextCommandSequence());

    SubagentTaskRequest changed =
        append(TestIds.id(2004), parent.threadId(), "changed work", null, child.id());
    IllegalArgumentException conflict =
        assertThrows(IllegalArgumentException.class, () -> runtime.findSubagentTaskAppend(changed));
    assertEquals(
        "task invocation was already accepted for a different append", conflict.getMessage());

    assertTrue(
        runtime
            .findSubagentTaskAppend(
                append(TestIds.id(2005), parent.threadId(), "unseen", null, child.id()))
            .isEmpty());
  }

  @Test
  void rejectsStoppedParentBeforeAppending() {
    runtime.stopRoot(parent.threadId());
    SubagentTaskRequest request =
        append(TestIds.id(2006), parent.threadId(), "late", null, child.id());
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> runtime.appendSubagentTask(request));
    assertEquals("parent execution is stopped; cannot append to its subagent", error.getMessage());
  }

  @Test
  void returnsEmptyWhenChildHasNoIncompleteJoin() {
    UUID childNoJoin = UUID.randomUUID();
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  new ThreadState(
                      childNoJoin,
                      parent.sessionId(),
                      parent.threadId(),
                      parent.rootEntryId(),
                      SpawnTestSupport.HASH,
                      "joinless-child",
                      parent.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return null;
        });
    assertTrue(
        runtime
            .appendSubagentTask(
                append(TestIds.id(2007), parent.threadId(), "more", null, childNoJoin))
            .isEmpty());
  }

  @Test
  void rejectsMaxTurnsAndStoppedChild() {
    IllegalArgumentException maxTurns =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runtime.appendSubagentTask(
                    append(TestIds.id(2008), parent.threadId(), "more", 3, child.id())));
    assertEquals(
        "max_turns does not apply when appending to a running task", maxTurns.getMessage());

    store.transaction(
        tx -> {
          ThreadState current = tx.threads().lock(child.id()).orElseThrow();
          tx.threads()
              .update(
                  new ThreadState(
                      current.id(),
                      current.sessionId(),
                      current.parentThreadId(),
                      current.headEntryId(),
                      current.creationRequestHash(),
                      current.name(),
                      current.rootThreadId(),
                      current.yoloEnabledBy(),
                      current.kind(),
                      current.constraints(),
                      ThreadExecutionControl.STOPPED,
                      current.inputThroughSequence(),
                      current.nextCommandSequence(),
                      current.version() + 1,
                      current.createdAt(),
                      T0.plusSeconds(1)));
          return null;
        });
    IllegalArgumentException stopped =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runtime.appendSubagentTask(
                    append(TestIds.id(2009), parent.threadId(), "more", null, child.id())));
    assertEquals(
        "subagent execution is stopped or its identity is inactive; wait for convergence before continuing",
        stopped.getMessage());
  }
}
