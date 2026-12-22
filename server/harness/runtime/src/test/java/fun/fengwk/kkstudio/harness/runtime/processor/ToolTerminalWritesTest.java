package fun.fengwk.kkstudio.harness.runtime.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** {@link ToolTerminalWrites#waitingForChild} 的锁阶梯与事务回滚测试。 */
class ToolTerminalWritesTest {

  private static final BranchSettings SETTINGS =
      new BranchSettings("agent", new ExecutionSelection("fake", "{}"));
  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final String HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  /** 测试意图：Join 已被替代且 TOOL claim 已丢失时，回滚整个事务，不得提交提前请求的 THREAD Work。 */
  @Test
  void waitingForChildRollsBackRequestedThreadWorkWhenSupersededJoinLosesToolClaim() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Fixture fixture = seedSupersededRunningTask(store, false);
    ToolTerminalWrites writes =
        new ToolTerminalWrites(store, (sessionId, toolName, result) -> result);

    boolean transitioned =
        writes.waitingForChild(fixture.claim(), fixture.parentThreadId(), fixture.toolId(), 1);

    assertFalse(transitioned);
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work().find(new WorkTarget(WorkTargetType.THREAD, fixture.parentThreadId())))
            .isEmpty());
    ToolInvocation persisted =
        store.transaction(tx -> tx.tools().find(fixture.toolId()).orElseThrow());
    assertEquals(ToolInvocationStatus.RUNNING, persisted.status());
    assertEquals(1, persisted.attempt());
    assertEquals(
        1L,
        store
            .transaction(tx -> tx.threads().find(fixture.parentThreadId()).orElseThrow())
            .version());
  }

  /** 测试意图：Join 已被替代且 TOOL claim 仍有效时，按 THREAD -> TOOL 锁顺序唤醒父线程并收敛为 TASK_SUPERSEDED。 */
  @Test
  void waitingForChildFailsSupersededTaskAndRequestsThreadWorkWhenClaimValid() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Fixture fixture = seedSupersededRunningTask(store, true);
    ToolTerminalWrites writes =
        new ToolTerminalWrites(store, (sessionId, toolName, result) -> result);

    boolean transitioned =
        writes.waitingForChild(fixture.claim(), fixture.parentThreadId(), fixture.toolId(), 1);

    assertTrue(transitioned);
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work().find(new WorkTarget(WorkTargetType.THREAD, fixture.parentThreadId())))
            .isPresent());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, fixture.toolId())))
            .isEmpty());
    ToolInvocation persisted =
        store.transaction(tx -> tx.tools().find(fixture.toolId()).orElseThrow());
    assertEquals(ToolInvocationStatus.FAILED, persisted.status());
    assertEquals("TASK_SUPERSEDED", persisted.error().kind());
  }

  private record Fixture(UUID parentThreadId, UUID toolId, ClaimedWork claim) {}

  private static Fixture seedSupersededRunningTask(InMemoryHarnessStore store, boolean validClaim) {
    store.setNow(NOW);
    Fixture seeded =
        store.transaction(
            tx -> {
              UUID sessionId = tx.nextId();
              UUID rootEntryId = tx.nextId();
              UUID turnStartEntryId = tx.nextId();
              UUID parentThreadId = tx.nextId();
              UUID toolId = tx.nextId();
              String argumentsJson =
                  "{\"title\":\"Review task\",\"subagent_type\":\"worker\",\"prompt\":\"inspect\"}";
              ToolCall call = new ToolCall("call-task-0", "task", argumentsJson);
              SubagentTaskRequest taskRequest =
                  new SubagentTaskRequest(
                      toolId,
                      parentThreadId,
                      "inspect",
                      "worker",
                      null,
                      null,
                      "Review task",
                      "call-1");
              UUID childThreadId = taskRequest.childThreadId();

              tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
              tx.entries()
                  .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), NOW));
              tx.entries()
                  .insert(
                      new Entry(
                          turnStartEntryId,
                          sessionId,
                          rootEntryId,
                          new TurnStartPayload(
                              TurnStartReason.INPUT,
                              SETTINGS,
                              parentThreadId,
                              100_000,
                              16_384,
                              null,
                              null),
                          NOW));
              ThreadState parentThread =
                  new ThreadState(
                      parentThreadId,
                      sessionId,
                      null,
                      turnStartEntryId,
                      HASH,
                      "main",
                      parentThreadId,
                      null,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      NOW,
                      NOW);
              tx.threads().insert(parentThread);
              UUID userEntryId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          userEntryId,
                          sessionId,
                          turnStartEntryId,
                          new MessagePayload(
                              new AgentMessage(
                                  AgentMessageRole.USER,
                                  List.of(new TextMessageContent("delegate"))),
                              null,
                              null),
                          NOW));
              UUID assistantEntryId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          assistantEntryId,
                          sessionId,
                          userEntryId,
                          new MessagePayload(
                              new AgentMessage(
                                  AgentMessageRole.ASSISTANT,
                                  List.of(
                                      new ToolCallMessageContent(
                                          call.id(), "task", "task", argumentsJson))),
                              new AssistantMessageMetadata(
                                  GenerationStopReason.COMPLETE,
                                  new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                              null),
                          NOW));
              tx.threads().update(parentThread.advanceHead(assistantEntryId, NOW));
              ThreadState childThread =
                  new ThreadState(
                      childThreadId,
                      sessionId,
                      parentThreadId,
                      rootEntryId,
                      HASH,
                      "worker",
                      parentThreadId,
                      null,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      2L,
                      0L,
                      NOW,
                      NOW);
              tx.threads().insert(childThread);

              ToolInvocation ready =
                  new ToolInvocation(
                      toolId,
                      parentThreadId,
                      turnStartEntryId,
                      assistantEntryId,
                      0,
                      call,
                      taskBinding(),
                      ToolInvocationStatus.READY,
                      0,
                      null,
                      null,
                      null,
                      NOW,
                      NOW);
              tx.tools().insert(List.of(ready));
              ToolInvocation preflighted = ready.markApprovalNotRequired(NOW);
              tx.tools().update(List.of(preflighted));
              tx.tools().update(List.of(preflighted.markRunning(NOW)));
              tx.work().request(new WorkTarget(WorkTargetType.TOOL, toolId));
              return new Fixture(parentThreadId, toolId, null);
            });
    store.transaction(
        tx -> {
          UUID toolId = seeded.toolId();
          UUID parentThreadId = seeded.parentThreadId();
          SubagentTaskRequest taskRequest =
              new SubagentTaskRequest(
                  toolId, parentThreadId, "inspect", "worker", null, null, "Review task", "call-1");
          UUID childThreadId = taskRequest.childThreadId();
          tx.threads().lock(childThreadId);
          CustomMessageCommandPayload sourcePayload =
              new CustomMessageCommandPayload(AgentMessage.user("inspect"));
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          childThreadId,
                          1L,
                          sourcePayload,
                          toolId,
                          ThreadCommandPayloadJsonCodec.requestHash(sourcePayload),
                          null,
                          null,
                          null,
                          NOW)));
          ThreadJoin join =
              new ThreadJoin(
                      toolId,
                      taskRequest.requestHash(),
                      parentThreadId,
                      childThreadId,
                      1L,
                      "worker",
                      null,
                      0L,
                      null,
                      null,
                      null,
                      NOW,
                      NOW,
                      JoinDelivery.SETTLE_TOOL_RESULT,
                      null,
                      "Agent task",
                      null)
                  .superseded(tx.nextId(), NOW);
          tx.joins().insert(join);
          return null;
        });
    ClaimedWork claimed =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.TOOL, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    if (!validClaim) {
      ClaimedWork staleClaim =
          new ClaimedWork(
              claimed.target(),
              claimed.claimedWakeVersion(),
              UUID.randomUUID(),
              claimed.leaseUntil());
      return new Fixture(seeded.parentThreadId(), seeded.toolId(), staleClaim);
    }
    return new Fixture(seeded.parentThreadId(), seeded.toolId(), claimed);
  }

  private static ToolBinding taskBinding() {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            "task",
            "delegate task",
            "task",
            new InputSchema("arguments", Map.of(), Set.of(), false),
            ToolSideEffect.NON_IDEMPOTENT,
            Duration.ofSeconds(30));
    return new ToolBinding(
        new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
        new ContributorBinding("core", "task"),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }
}
