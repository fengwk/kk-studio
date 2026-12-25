package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.RunningToolCall;
import fun.fengwk.kkstudio.harness.api.join.SubagentQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

/** 平台侧 task Runner 的职责：窄查询校验调用与子 Thread Agent、解析目标角色、调用 Runtime 原子准入并直接传播拒绝。 */
class SubagentTaskRunnerTest {

  private static final String AGENT = "alpha";
  private static final UUID OWNER_ID = UUID.randomUUID();
  private static final UUID TARGET_AGENT_ID = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final SubagentTurnAdmission admission = mock(SubagentTurnAdmission.class);
  private final UUID parentThreadId = UUID.randomUUID();
  private final UUID rootThreadId = UUID.randomUUID();
  private final UUID invocationId = UUID.randomUUID();
  private final UUID parentHeadEntryId = UUID.randomUUID();
  private final UUID rootSessionId = UUID.randomUUID();
  private final UUID parentActorId = UUID.randomUUID();
  private final UUID parentSpaceId = UUID.randomUUID();
  private final UUID parentAgentId = UUID.randomUUID();
  private final TurnIdentity.Placement parentPlacement =
      new TurnIdentity.Placement(UUID.randomUUID(), new UUID(0L, 998L), "/parent/workspace");
  private TurnIdentity parentIdentity;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    parentIdentity =
        new TurnIdentity(
            UUID.randomUUID(),
            parentActorId,
            parentSpaceId,
            new TurnIdentity.AgentRef(parentAgentId, OWNER_ID, "builtin"),
            parentPlacement,
            List.of(),
            UUID.randomUUID(),
            5L);
    when(runtime.findSubagentTask(any())).thenReturn(Optional.empty());
    when(runtime.findRunningToolCall(invocationId))
        .thenReturn(
            Optional.of(
                new RunningToolCall(
                    parentThreadId, rootThreadId, parentHeadEntryId, parentIdentity)));
    when(runtime.findThreadSessionId(rootThreadId)).thenReturn(Optional.of(rootSessionId));
    lenient().when(admission.currentAgent(TARGET_AGENT_ID, OWNER_ID)).thenReturn(childRuntime());

    doAnswer(
            invocation -> {
              BiFunction<AgentRuntime, String, Object> accept = invocation.getArgument(3);
              return accept.apply(childRuntime(), "{}");
            })
        .when(admission)
        .commit(any(), any(), any(), any());
    lenient()
        .when(runtime.startSubagentTask(any()))
        .thenAnswer(
            invocation -> {
              SubagentTaskStart start = invocation.getArgument(0);
              return new SubagentTaskReceipt(
                  start.request().childThreadId(),
                  start.request().invocationId(),
                  start.request().title() == null ? "continued" : start.request().title(),
                  false);
            });
  }

  private SubagentTaskRunner runner(SubagentConfig config) {
    return new SubagentTaskRunner(() -> runtime, admission, () -> config);
  }

  private static SubagentConfig config() {
    return new SubagentConfig(3, 4, 0, 10);
  }

  private SubagentTaskRequest taskRequest(
      Integer maxTurns, UUID resumeThreadId, String type, String title) {
    return new SubagentTaskRequest(
        invocationId,
        parentThreadId,
        "do the work",
        type,
        maxTurns,
        resumeThreadId,
        title,
        "call-1");
  }

  private void stubTarget(List<String> allowed, UUID environment) {
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(parentRuntime(parentAgentId, allowed, environment));
    when(admission.prepare(any(), any(), any(), any(), any()))
        .thenAnswer(
            invocation ->
                new SubagentTurnAdmission.Prepared(
                    new SubagentTurnAdmission.Selection(
                        null, childRuntime(), invocation.getArgument(4)),
                    null));
  }

  @Test
  void findSubagentTaskReplayReturnsImmediatelyWithoutFurtherReads() {
    SubagentTaskRequest request = taskRequest(null, null, AGENT, "Review task");
    SubagentTaskReceipt existing =
        new SubagentTaskReceipt(request.childThreadId(), invocationId, "Review task", false);
    when(runtime.findSubagentTask(request)).thenReturn(Optional.of(existing));

    assertEquals(existing, runner(config()).accept(request));
    verify(runtime, never()).findRunningToolCall(any());
    verify(admission, never()).prepare(any(), any(), any(), any(), any());
  }

  @Test
  void endedToolCallOrMismatchedParentRejectsBeforeTargetResolution() {
    stubTarget(List.of(AGENT), null);
    when(runtime.findRunningToolCall(invocationId)).thenReturn(Optional.empty());
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runner(config()).accept(taskRequest(null, null, AGENT, "Review task")));

    UUID otherThread = UUID.randomUUID();
    when(runtime.findRunningToolCall(invocationId))
        .thenReturn(
            Optional.of(
                new RunningToolCall(otherThread, rootThreadId, parentHeadEntryId, parentIdentity)));
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runner(config()).accept(taskRequest(null, null, AGENT, "Review task")));
    verify(admission, never()).prepare(any(), any(), any(), any(), any());
    verify(runtime, never()).startSubagentTask(any());
  }

  @Test
  void missingParentAgentBecomesTypedTaskFailure() {
    stubTarget(List.of(AGENT), null);
    DomainException missing = DomainException.notFound("agent", "gone");
    doThrow(missing).when(admission).currentAgent(parentAgentId, OWNER_ID);
    SubagentTaskRejectedException rejected =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, null, AGENT, "Review task")));
    assertEquals("parent Agent is no longer available", rejected.getMessage());
    assertSame(missing, rejected.getCause());
  }

  @Test
  void resumeValidatesBeforeAppendAndReturnsAppendWithoutPrepare() {
    UUID childId = UUID.randomUUID();
    SubagentTaskRequest request = taskRequest(null, childId, null, null);
    stubTarget(List.of(AGENT), null);
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));
    SubagentTaskReceipt appended =
        new SubagentTaskReceipt(childId, UUID.randomUUID(), "existing", true);
    when(runtime.appendSubagentTask(any())).thenReturn(Optional.of(appended));

    assertEquals(appended, runner(config()).accept(request));

    InOrder order = inOrder(admission, runtime);
    order.verify(admission).validate(any(), any(), any(), any(), any());
    order.verify(runtime).appendSubagentTask(any());
    verify(admission, never()).prepare(any(), any(), any(), any(), any());
    verify(runtime, never()).startSubagentTask(any());

    ArgumentCaptor<SubagentTaskStart> captor = ArgumentCaptor.forClass(SubagentTaskStart.class);
    verify(runtime).appendSubagentTask(captor.capture());
    ThreadState childState = threadState(childId, UUID.randomUUID(), UUID.randomUUID());
    UserMessageCommandPayload payload = captor.getValue().input().apply(childState);
    assertEquals(
        "do the work", ((TextMessageContent) payload.message().contents().getFirst()).text());
  }

  @Test
  void invalidResumeThreadUsesDedicatedMessage() {
    UUID childId = UUID.randomUUID();
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId)).thenReturn(Optional.empty());
    SubagentTaskRejectedException rejected =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, childId, null, null)));
    assertEquals(SubagentTaskRunner.INVALID_RESUME_THREAD_MESSAGE, rejected.getMessage());
    verify(runtime, never()).appendSubagentTask(any());
  }

  @Test
  void resumeRoleMismatchAndRoleChangeKeepExistingMessages() {
    UUID childId = UUID.randomUUID();
    stubTarget(List.of(AGENT), null);
    UUID otherAgent = UUID.randomUUID();
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(otherAgent));
    SubagentTaskRejectedException notAllowed =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, childId, null, null)));
    assertEquals(
        "subagent thread agent is not allowed; available: " + AGENT, notAllowed.getMessage());

    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));
    SubagentTaskRejectedException changeRole =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, childId, "other-role", null)));
    assertEquals(
        "subagent_type \"other-role\" is not allowed; available: " + AGENT,
        changeRole.getMessage());
  }

  @Test
  void roleChangeToAllowedOtherSubagentIsRejected() {
    UUID childId = UUID.randomUUID();
    UUID otherId = UUID.randomUUID();
    AgentRuntime.SubagentRuntime other =
        new AgentRuntime.SubagentRuntime(otherId, "beta", "beta", null);
    Agent agent =
        Agent.builder().id(parentAgentId).ownerUserId(OWNER_ID).name("p").driver("builtin").build();
    List<AgentRuntime.SubagentRuntime> subs =
        List.of(new AgentRuntime.SubagentRuntime(TARGET_AGENT_ID, AGENT, AGENT, null), other);
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(new AgentRuntime(agent, OWNER_ID, null, null, subs, null));
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));

    SubagentTaskRejectedException rejected =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, childId, "beta", null)));
    assertEquals("cannot change the role of an existing subagent thread", rejected.getMessage());
  }

  @Test
  void targetEnvironmentAndAllowListMessagesArePreserved() {
    UUID envId = UUID.randomUUID();
    AgentRuntime.SubagentRuntime remote =
        new AgentRuntime.SubagentRuntime(UUID.randomUUID(), "remote", "remote", envId);
    Agent parent =
        Agent.builder().id(parentAgentId).ownerUserId(OWNER_ID).name("p").driver("builtin").build();
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(
            new AgentRuntime(
                parent,
                OWNER_ID,
                null,
                null,
                List.of(
                    new AgentRuntime.SubagentRuntime(TARGET_AGENT_ID, AGENT, AGENT, null), remote),
                null));
    when(runtime.findSubagentBranchAgentId(any(), any())).thenReturn(Optional.empty());

    SubagentTaskRejectedException otherEnvironment =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, null, "remote", "t")));
    assertTrue(
        otherEnvironment.getMessage().contains("belongs to another environment"),
        otherEnvironment.getMessage());

    SubagentTaskRejectedException unknown =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, null, "missing", "t")));
    assertEquals(
        "subagent_type \"missing\" is not allowed; available: " + AGENT, unknown.getMessage());
  }

  @Test
  void resumeAppendMissPreparesAndStartsNewTaskOnChildWithPassedThreadHead() {
    UUID childId = UUID.randomUUID();
    SubagentTaskRequest request = taskRequest(6, childId, null, "continued");
    stubTarget(List.of(AGENT), null);
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));
    when(runtime.appendSubagentTask(any())).thenReturn(Optional.empty());

    SubagentTaskReceipt accepted = runner(config()).accept(request);
    assertEquals(childId, accepted.threadId());

    ArgumentCaptor<SubagentTaskStart> captor = ArgumentCaptor.forClass(SubagentTaskStart.class);
    verify(runtime).startSubagentTask(captor.capture());
    SubagentTaskStart start = captor.getValue();
    assertEquals(request, start.request());
    assertEquals(parentHeadEntryId, start.parentHeadEntryId());
    assertEquals(TARGET_AGENT_ID, start.agentId());
    assertEquals(6, start.maxTurns());
    assertEquals(3, start.maxDepth());
    assertEquals(4, start.maxConcurrentChildren());
    assertEquals(Integer.MAX_VALUE, start.maxConcurrentThreads());

    ThreadState locked = threadState(childId, UUID.randomUUID(), UUID.randomUUID());
    UserMessageCommandPayload payload = start.input().apply(locked);
    assertEquals(locked.headEntryId(), payload.identity().acceptedHeadEntryId());
    assertEquals(parentActorId, payload.identity().actorId());
    assertEquals(5L, payload.identity().authorizationEpoch());
    assertEquals(List.of(parentAgentId), payload.identity().delegationPath());
    assertEquals("{}", payload.preparationJson());
    assertEquals(TARGET_AGENT_ID, payload.settings().agentId());
  }

  @Test
  void localSubagentBudgetRulesArePreserved() {
    when(admission.currentAgent(TARGET_AGENT_ID, OWNER_ID)).thenReturn(childRuntime("local"));
    when(admission.prepare(any(), any(), any(), any(), any()))
        .thenAnswer(
            invocation ->
                new SubagentTurnAdmission.Prepared(
                    new SubagentTurnAdmission.Selection(
                        null, childRuntime("local"), invocation.getArgument(4)),
                    null));
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(parentRuntime(parentAgentId, List.of(AGENT), null));

    SubagentTaskRejectedException localExplicit =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(5, null, AGENT, "Review")));
    assertTrue(localExplicit.getMessage().contains("max_turns does not apply to Local subagents"));
    verify(runtime, never()).startSubagentTask(any());

    runner(config()).accept(taskRequest(null, null, AGENT, "Review"));
    ArgumentCaptor<SubagentTaskStart> captor = ArgumentCaptor.forClass(SubagentTaskStart.class);
    verify(runtime).startSubagentTask(captor.capture());
    assertNull(captor.getValue().maxTurns());
  }

  @Test
  void runtimeRejectionsPropagateUnchangedWithoutRetryOrSecondReplay() {
    stubTarget(List.of(AGENT), null);
    SubagentQuotaExceededException quota =
        new SubagentQuotaExceededException("subagent concurrency quota exceeded");
    doThrow(quota).when(runtime).startSubagentTask(any());

    assertSame(
        quota,
        assertThrows(
            SubagentQuotaExceededException.class,
            () -> runner(config()).accept(taskRequest(null, null, AGENT, "Review"))));
    verify(runtime, times(1)).startSubagentTask(any());
    verify(runtime, times(1)).findSubagentTask(any());

    DomainException domain = DomainException.conflict("TURN_HEAD_CHANGED", "head moved");
    doThrow(domain).when(runtime).startSubagentTask(any());
    assertSame(
        domain,
        assertThrows(
            DomainException.class,
            () -> runner(config()).accept(taskRequest(null, null, AGENT, "Review"))));
  }

  @Test
  void runtimeUnavailableFailsWithTypedMessage() {
    SubagentTaskRunner offline =
        new SubagentTaskRunner(() -> null, admission, SubagentTaskRunnerTest::config);
    SubagentTaskRejectedException error =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> offline.accept(taskRequest(null, null, AGENT, "Review")));
    assertEquals("HarnessRuntime is not available", error.getMessage());
    assertFalse(error.getMessage().isBlank());
  }

  private static ThreadState threadState(UUID id, UUID parentId, UUID headId) {
    return new ThreadState(
        id,
        UUID.randomUUID(),
        parentId,
        headId,
        "0".repeat(64),
        "child",
        parentId,
        null,
        ThreadKind.SUBAGENT,
        null,
        ThreadExecutionControl.RUNNABLE,
        0L,
        1L,
        0L,
        NOW,
        NOW);
  }

  private static AgentRuntime parentRuntime(
      UUID agentId, List<String> allowedSubagents, UUID environmentId) {
    List<AgentRuntime.SubagentRuntime> subagents = new ArrayList<>();
    if (environmentId != null) {
      subagents.add(new AgentRuntime.SubagentRuntime(TARGET_AGENT_ID, AGENT, AGENT, environmentId));
    }
    for (String name : allowedSubagents) {
      if (environmentId != null && AGENT.equals(name)) {
        continue;
      }
      subagents.add(
          new AgentRuntime.SubagentRuntime(
              AGENT.equals(name) ? TARGET_AGENT_ID : UUID.randomUUID(), name, name, null));
    }
    Agent agent =
        Agent.builder()
            .id(agentId)
            .ownerUserId(OWNER_ID)
            .name("parent")
            .driver("builtin")
            .version(1L)
            .build();
    return new AgentRuntime(agent, OWNER_ID, null, null, List.copyOf(subagents), null);
  }

  private static AgentRuntime childRuntime() {
    return childRuntime("builtin");
  }

  private static AgentRuntime childRuntime(String driver) {
    Agent agent =
        Agent.builder()
            .id(TARGET_AGENT_ID)
            .ownerUserId(OWNER_ID)
            .name(AGENT)
            .driver(driver)
            .defaultModelId(null)
            .version(1L)
            .build();
    return new AgentRuntime(agent, OWNER_ID, null, null, List.of(), null);
  }
}
