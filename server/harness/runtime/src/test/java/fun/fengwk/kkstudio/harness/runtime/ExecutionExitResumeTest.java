package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;

/** STOPPED 且退出尚未收敛的子 Thread 拒绝恢复；退出确认后可恢复，已有 Join 重放优先于停止检查。 */
class ExecutionExitResumeTest {

  @Test
  void stoppedThreadRejectsResumeUntilItsExecutionIsConfirmed() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    Long childId = seedChild(store, baseline);
    setStopped(store, childId);
    registerUnconfirmed(store, childId, TestIds.id(2));

    SubagentTaskRequest request = resume(childId, baseline.threadId(), TestIds.id(30), "resume");
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runtime.startSubagentTask(start(request, runtime)));

    store.transaction(
        tx -> {
          tx.threads().lock(childId);
          ExecutionExitFact stored = tx.exits().find(TestIds.id(2)).orElseThrow();
          tx.exits().confirm(stored, ExecutionExitState.STUDIO_EXITED, T0.plusMillis(1));
          return null;
        });
    SubagentTaskReceipt receipt = runtime.startSubagentTask(start(request, runtime));
    assertEquals(childId, receipt.threadId());
    ThreadState accepted = runtime.findThreadState(childId).orElseThrow();
    assertEquals(2L, accepted.nextCommandSequence());
    assertEquals(ThreadExecutionControl.RUNNABLE, accepted.executionControl());
  }

  @Test
  void stoppedUnconvergedThreadRejectsWithoutWritingCommand() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    Long childId = seedChild(store, baseline);
    setStopped(store, childId);
    registerUnconfirmed(store, childId, TestIds.id(2));

    SubagentTaskRequest request =
        resume(childId, baseline.threadId(), TestIds.id(31), "custom steer");
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runtime.startSubagentTask(start(request, runtime)));
    assertEquals(0, store.<Integer>transaction(tx -> tx.commands().listQueued(childId).size()));
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(childId).orElseThrow().executionControl());
  }

  @Test
  void joinReplayTakesPrecedenceOverExitConvergenceCheckAndKeepsStopped() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    Long childId = seedChild(store, baseline);
    SubagentTaskRequest request =
        resume(childId, baseline.threadId(), TestIds.id(32), "custom steer");
    SubagentTaskReceipt accepted = runtime.startSubagentTask(start(request, runtime));
    assertEquals(2L, runtime.findThreadState(childId).orElseThrow().nextCommandSequence());

    setStopped(store, childId);
    registerUnconfirmed(store, childId, TestIds.id(21));
    ThreadState stopped = runtime.findThreadState(childId).orElseThrow();

    assertEquals(accepted, runtime.startSubagentTask(start(request, runtime)));
    assertEquals(stopped, runtime.findThreadState(childId).orElseThrow());
    var queued = store.transaction(tx -> tx.commands().listQueued(childId));
    assertEquals(1, queued.size());
    assertEquals(
        CommandKeyKind.SUBAGENT_INPUT.forInvocation(request.invocationId()),
        queued.getFirst().idempotencyKey());
  }

  private static SubagentTaskRequest resume(
      Long childId, Long parentId, Long invocationId, String prompt) {
    return new SubagentTaskRequest(
        invocationId,
        parentId,
        prompt,
        null,
        null,
        childId,
        "Child resume",
        null,
        childId == null ? TestIds.id(100_000L + (invocationId)) : null);
  }

  private static SubagentTaskStart start(SubagentTaskRequest request, HarnessRuntime runtime) {
    Long parentHead = runtime.findThreadState(request.parentThreadId()).orElseThrow().headEntryId();
    return new SubagentTaskStart(
        request,
        parentHead,
        HarnessRuntimeTestSupport.settings().agentId(),
        null,
        5,
        5,
        5,
        (thread, epoch) -> new UserMessageCommandPayload(AgentMessage.user(request.prompt())));
  }

  private static Long seedChild(
      InMemoryHarnessStore store, HarnessRuntimeTestSupport.Baseline parent) {
    return store.transaction(
        tx -> {
          Long sessionId = parent.sessionId();
          Long childId = TestIds.id(25001L);
          tx.threads()
              .insert(
                  new ThreadState(
                      childId,
                      sessionId,
                      parent.threadId(),
                      parent.rootEntryId(),
                      null,
                      "child",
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
          return childId;
        });
  }

  private static void setStopped(InMemoryHarnessStore store, Long childId) {
    store.transaction(
        tx -> {
          ThreadState current = tx.threads().lock(childId).orElseThrow();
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
                      current.maxOutputTokens(),
                      ThreadExecutionControl.STOPPED,
                      current.inputThroughSequence(),
                      current.nextCommandSequence(),
                      current.version() + 1,
                      current.createdAt(),
                      T0.plusMillis(1)));
          return null;
        });
  }

  private static void registerUnconfirmed(
      InMemoryHarnessStore store, Long threadId, Long executionId) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits()
              .register(
                  ExecutionExitFixtures.fact(
                      executionId,
                      threadId,
                      TestIds.id(3),
                      1,
                      UUID.randomUUID(),
                      ExecutionExitKind.TOOL,
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      T0,
                      null,
                      null));
          return null;
        });
  }
}
