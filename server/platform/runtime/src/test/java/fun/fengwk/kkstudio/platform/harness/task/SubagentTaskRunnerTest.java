package fun.fengwk.kkstudio.platform.harness.task;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

/** 平台侧 task Runner 的职责：窄查询校验调用与子 Thread Agent、解析目标角色、调用 Runtime 原子准入并直接传播拒绝。 */
class SubagentTaskRunnerTest {

  private static final String AGENT = "alpha";
  private static final Long OWNER_ID = nextTestId();
  private static final Long TARGET_AGENT_ID = nextTestId();
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final SubagentTurnAdmission admission = mock(SubagentTurnAdmission.class);
  private final TurnPreparation preparation = mock(TurnPreparation.class);
  private final Long parentThreadId = nextTestId();
  private final Long rootThreadId = nextTestId();
  private final Long invocationId = nextTestId();
  private final Long newChildThreadId = nextTestId();
  private final Long parentHeadEntryId = nextTestId();
  private final Long rootSessionId = nextTestId();
  private final Long parentActorId = nextTestId();
  private final Long parentSpaceId = nextTestId();
  private final Long parentAgentId = nextTestId();
  private final TurnIdentity.Placement parentPlacement =
      new TurnIdentity.Placement(nextTestId(), Long.valueOf(998L), "/parent/workspace");
  private TurnIdentity parentIdentity;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    parentIdentity =
        new TurnIdentity(
            nextTestId(),
            parentActorId,
            parentSpaceId,
            new TurnIdentity.AgentRef(parentAgentId, OWNER_ID, "builtin"),
            parentPlacement,
            List.of(),
            5L);
    when(runtime.findSubagentTask(any())).thenReturn(Optional.empty());
    when(runtime.findRunningToolCall(invocationId))
        .thenReturn(
            Optional.of(new RunningToolCall(rootThreadId, parentHeadEntryId, parentIdentity)));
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
    return new SubagentTaskRunner(
        () -> runtime, admission, preparation, () -> config, () -> nextTestId());
  }

  private static SubagentConfig config() {
    return new SubagentConfig(3, 4, 0);
  }

  private SubagentTaskRequest taskRequest(Long resumeThreadId, String type, String title) {
    return new SubagentTaskRequest(
        invocationId,
        parentThreadId,
        "do the work",
        type,
        resumeThreadId,
        title,
        "call-1",
        resumeThreadId == null ? newChildThreadId : null);
  }

  private void stubTarget(List<String> allowed, Long environment) {
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(parentRuntime(parentAgentId, allowed, environment));
    stubSelection(childRuntime());
  }

  private void stubSelection(AgentRuntime child) {
    when(admission.withSelection(any(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Function<TurnPreparation.Selection, Object> action = invocation.getArgument(4);
              return action.apply(
                  new TurnPreparation.Selection(
                      TurnPreparation.Purpose.MESSAGE,
                      parentActorId,
                      invocation.getArgument(3),
                      parentSpaceId,
                      parentPlacement,
                      child,
                      null,
                      null));
            });
    when(preparation.prepare(any()))
        .thenAnswer(
            invocation ->
                new TurnPreparation.Prepared(
                    invocation.getArgument(0), null, null, null, null, null));
  }

  @Test
  void findSubagentTaskReplayReturnsImmediatelyWithoutFurtherReads() {
    SubagentTaskRequest request = taskRequest(null, AGENT, "Review task");
    SubagentTaskReceipt existing =
        new SubagentTaskReceipt(request.childThreadId(), invocationId, "Review task", false);
    when(runtime.findSubagentTask(request)).thenReturn(Optional.of(existing));

    assertEquals(existing, runner(config()).accept(request));
    verify(runtime, never()).findRunningToolCall(any());
    verify(preparation, never()).prepare(any());
  }

  @Test
  void endedToolCallRejectsBeforeTargetResolution() {
    stubTarget(List.of(AGENT), null);
    when(runtime.findRunningToolCall(invocationId)).thenReturn(Optional.empty());
    assertThrows(
        SubagentTaskRejectedException.class,
        () -> runner(config()).accept(taskRequest(null, AGENT, "Review task")));

    verify(preparation, never()).prepare(any());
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
            () -> runner(config()).accept(taskRequest(null, AGENT, "Review task")));
    assertEquals("parent Agent is no longer available", rejected.getMessage());
    assertSame(missing, rejected.getCause());
  }

  @Test
  void resumeSelectsBeforeAppendAndReturnsAppendWithoutPrepare() {
    Long childId = nextTestId();
    SubagentTaskRequest request = taskRequest(childId, null, null);
    stubTarget(List.of(AGENT), null);
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));
    SubagentTaskReceipt appended = new SubagentTaskReceipt(childId, nextTestId(), "existing", true);
    when(runtime.appendSubagentTask(any())).thenReturn(Optional.of(appended));

    assertEquals(appended, runner(config()).accept(request));

    InOrder order = inOrder(admission, runtime);
    order.verify(admission).withSelection(any(), any(), any(), any(), any());
    order.verify(runtime).appendSubagentTask(any());
    verify(preparation, never()).prepare(any());
    verify(runtime, never()).startSubagentTask(any());

    verify(runtime).appendSubagentTask(request);
  }

  @Test
  void invalidResumeThreadUsesDedicatedMessage() {
    Long childId = nextTestId();
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId)).thenReturn(Optional.empty());
    SubagentTaskRejectedException rejected =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(childId, null, null)));
    assertEquals(SubagentTaskRunner.INVALID_RESUME_THREAD_MESSAGE, rejected.getMessage());
    verify(runtime, never()).appendSubagentTask(any());
  }

  @Test
  void resumeRoleMismatchAndRoleChangeKeepExistingMessages() {
    Long childId = nextTestId();
    stubTarget(List.of(AGENT), null);
    Long otherAgent = nextTestId();
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(otherAgent));
    SubagentTaskRejectedException notAllowed =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(childId, null, null)));
    assertEquals(
        "subagent thread agent is not allowed; available: " + AGENT, notAllowed.getMessage());

    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));
    SubagentTaskRejectedException changeRole =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(childId, "other-role", null)));
    assertEquals(
        "subagent_type \"other-role\" is not allowed; available: " + AGENT,
        changeRole.getMessage());
  }

  @Test
  void roleChangeToAllowedOtherSubagentIsRejected() {
    Long childId = nextTestId();
    Long otherId = nextTestId();
    AgentRuntime.SubagentRuntime other =
        new AgentRuntime.SubagentRuntime(otherId, "beta", "beta", null);
    Agent agent =
        Agent.builder()
            .id(parentAgentId)
            .ownerUserId(OWNER_ID)
            .name("p")
            .config(new AgentConfig.Builtin(null, null, null, List.of()))
            .build();
    List<AgentRuntime.SubagentRuntime> subs =
        List.of(new AgentRuntime.SubagentRuntime(TARGET_AGENT_ID, AGENT, AGENT, null), other);
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(new AgentRuntime(agent, null, null, subs, null));
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));

    SubagentTaskRejectedException rejected =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(childId, "beta", null)));
    assertEquals("cannot change the role of an existing subagent thread", rejected.getMessage());
  }

  @Test
  void targetEnvironmentAndAllowListMessagesArePreserved() {
    Long envId = nextTestId();
    AgentRuntime.SubagentRuntime remote =
        new AgentRuntime.SubagentRuntime(nextTestId(), "remote", "remote", envId);
    Agent parent =
        Agent.builder()
            .id(parentAgentId)
            .ownerUserId(OWNER_ID)
            .name("p")
            .config(new AgentConfig.Builtin(null, null, null, List.of()))
            .build();
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(
            new AgentRuntime(
                parent,
                null,
                null,
                List.of(
                    new AgentRuntime.SubagentRuntime(TARGET_AGENT_ID, AGENT, AGENT, null), remote),
                null));
    when(runtime.findSubagentBranchAgentId(any(), any())).thenReturn(Optional.empty());

    SubagentTaskRejectedException otherEnvironment =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, "remote", "t")));
    assertTrue(
        otherEnvironment.getMessage().contains("belongs to another environment"),
        otherEnvironment.getMessage());

    SubagentTaskRejectedException unknown =
        assertThrows(
            SubagentTaskRejectedException.class,
            () -> runner(config()).accept(taskRequest(null, "missing", "t")));
    assertEquals(
        "subagent_type \"missing\" is not allowed; available: " + AGENT, unknown.getMessage());
  }

  @Test
  void resumeAppendMissPreparesAndStartsNewTaskOnChildWithPassedThreadHead() {
    Long childId = nextTestId();
    SubagentTaskRequest request = taskRequest(childId, null, "continued");
    stubTarget(List.of(AGENT), null);
    when(runtime.findSubagentBranchAgentId(childId, parentThreadId))
        .thenReturn(Optional.of(TARGET_AGENT_ID));
    when(runtime.appendSubagentTask(any())).thenReturn(Optional.empty());

    SubagentTaskReceipt accepted = runner(config()).accept(request);
    assertEquals(childId, accepted.threadId());

    InOrder order = inOrder(admission, runtime, preparation);
    order.verify(admission).withSelection(any(), any(), any(), any(), any());
    order.verify(runtime).appendSubagentTask(request);
    order.verify(preparation).prepare(any());
    order.verify(admission).commit(any(), any(), any(), any());
    verify(admission).withSelection(any(), any(), any(), any(), any());
    ArgumentCaptor<SubagentTaskStart> captor = ArgumentCaptor.forClass(SubagentTaskStart.class);
    verify(runtime).startSubagentTask(captor.capture());
    SubagentTaskStart start = captor.getValue();
    assertEquals(request, start.request());
    assertEquals(parentHeadEntryId, start.parentHeadEntryId());
    assertEquals(TARGET_AGENT_ID, start.agentId());
    assertEquals(3, start.maxDepth());
    assertEquals(4, start.maxConcurrentChildren());
    assertEquals(Integer.MAX_VALUE, start.maxConcurrentThreads());

    ThreadState locked = threadState(childId, nextTestId(), nextTestId());
    UserMessageCommandPayload payload = start.input().apply(locked, 9L);
    assertEquals(parentActorId, payload.identity().actorId());
    assertEquals(9L, payload.identity().authorizationEpoch());
    assertEquals(List.of(parentAgentId), payload.identity().delegationPath());
    assertEquals("{}", payload.preparationJson());
    assertEquals(TARGET_AGENT_ID, payload.settings().agentId());
  }

  @Test
  void localSubagentUsesTheSameTaskContract() {
    AgentRuntime local = childRuntime(parentPlacement.environmentId());
    String frozen = "{\"localSkillsPrompt\":\"review\"}";
    stubSelection(local);
    when(admission.currentAgent(parentAgentId, OWNER_ID))
        .thenReturn(parentRuntime(parentAgentId, List.of(AGENT), parentPlacement.environmentId()));
    doAnswer(
            invocation -> {
              TurnPreparation.Prepared prepared = invocation.getArgument(2);
              assertSame(local, prepared.selection().agent());
              BiFunction<AgentRuntime, String, Object> accept = invocation.getArgument(3);
              return accept.apply(local, frozen);
            })
        .when(admission)
        .commit(any(), any(), any(), any());

    runner(config()).accept(taskRequest(null, AGENT, "Review"));
    ArgumentCaptor<SubagentTaskStart> captor = ArgumentCaptor.forClass(SubagentTaskStart.class);
    verify(runtime).startSubagentTask(captor.capture());
    SubagentTaskStart start = captor.getValue();
    assertEquals(TARGET_AGENT_ID, start.agentId());
    var payload =
        start.input().apply(threadState(newChildThreadId, parentThreadId, nextTestId()), 9L);
    assertEquals(
        new TurnIdentity.AgentRef(TARGET_AGENT_ID, OWNER_ID, "local"), payload.identity().agent());
    assertEquals(parentPlacement, payload.identity().placement());
    assertEquals(TARGET_AGENT_ID, payload.settings().agentId());
    assertEquals(frozen, payload.preparationJson());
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
            () -> runner(config()).accept(taskRequest(null, AGENT, "Review"))));
    verify(runtime, times(1)).startSubagentTask(any());
    verify(runtime, times(1)).findSubagentTask(any());

    DomainException domain = DomainException.conflict("TURN_HEAD_CHANGED", "head moved");
    doThrow(domain).when(runtime).startSubagentTask(any());
    assertSame(
        domain,
        assertThrows(
            DomainException.class,
            () -> runner(config()).accept(taskRequest(null, AGENT, "Review"))));
  }

  private static ThreadState threadState(Long id, Long parentId, Long headId) {
    return new ThreadState(
        id,
        nextTestId(),
        parentId,
        headId,
        null,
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
      Long agentId, List<String> allowedSubagents, Long environmentId) {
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
              AGENT.equals(name) ? TARGET_AGENT_ID : nextTestId(), name, name, null));
    }
    Agent agent =
        Agent.builder()
            .id(agentId)
            .ownerUserId(OWNER_ID)
            .name("parent")
            .config(new AgentConfig.Builtin(null, null, null, List.of()))
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, List.copyOf(subagents), null);
  }

  private static AgentRuntime childRuntime() {
    return childRuntime(null);
  }

  private static AgentRuntime childRuntime(Long environmentId) {
    Agent agent =
        Agent.builder()
            .id(TARGET_AGENT_ID)
            .ownerUserId(OWNER_ID)
            .name(AGENT)
            .config(
                environmentId != null
                    ? new AgentConfig.Local(environmentId, "claude", null, null, null, List.of())
                    : new AgentConfig.Builtin(null, null, null, List.of()))
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, List.of(), null);
  }
}
