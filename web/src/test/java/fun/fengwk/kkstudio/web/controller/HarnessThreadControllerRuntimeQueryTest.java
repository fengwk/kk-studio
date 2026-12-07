package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.ThreadTreeNode;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Optional;

/** Thread 只读查询端点：执行树与手动压缩 availability。 */
class HarnessThreadControllerRuntimeQueryTest extends HarnessThreadControllerTestSupport {

  /** 执行树返回根与 SUBAGENT 后代，并排除内部 COMPACTION 节点。 */
  @Test
  void treeReturnsExecutionRootAndSubagentsWithoutCompaction() throws Exception {
    ThreadState root = HarnessRuntimeTestFixtures.idleSnapshot(id(2)).thread();
    ThreadState child = HarnessRuntimeTestFixtures.idleParentSnapshot(id(2)).thread();
    ThreadState compaction =
        new ThreadState(
            id(3),
            child.sessionId(),
            id(2),
            child.headEntryId(),
            child.creationRequestHash(),
            "compaction",
            id(2),
            false,
            ThreadKind.COMPACTION,
            child.constraints(),
            child.executionControl(),
            child.inputThroughSequence(),
            child.nextCommandSequence(),
            child.version(),
            child.createdAt(),
            child.updatedAt());
    BranchSettings settings =
        new BranchSettings(
            "demo-agent", BuiltinExecution.of(new ModelSelection("gpt-5", "default")));
    List<ThreadTreeNode> completeTree =
        List.of(
            treeNode(root),
            treeNode(child),
            new ThreadTreeNode(
                compaction, settings, ThreadRuntimeStatus.IDLE, null, new EntryPathMetrics(0, 0)));
    when(runtime.getThreadTree(id(1))).thenReturn(completeTree);
    when(runtime.getThreadTree(id(3))).thenReturn(completeTree);

    mockMvc
        .perform(get("/api/harness/threads/" + idText(1) + "/tree"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].threadId").value(idText(2)))
        .andExpect(jsonPath("$[0].kind").value("USER"))
        .andExpect(jsonPath("$[0].parentThreadId").hasJsonPath())
        .andExpect(jsonPath("$[0].parentThreadId").value(nullValue()))
        .andExpect(jsonPath("$[0].outcome").hasJsonPath())
        .andExpect(jsonPath("$[0].outcome").value(nullValue()))
        .andExpect(jsonPath("$[0].execution.driver").value("builtin"))
        .andExpect(jsonPath("$[0].execution.settings.modelName").value("gpt-5"))
        .andExpect(jsonPath("$[0].turnCount").value(0))
        .andExpect(jsonPath("$[0].toolCallCount").value(0))
        .andExpect(jsonPath("$[0].entries").doesNotExist())
        .andExpect(jsonPath("$[0].queuedCommands").doesNotExist())
        .andExpect(jsonPath("$[1].threadId").value(idText(1)))
        .andExpect(jsonPath("$[1].kind").value("SUBAGENT"))
        .andExpect(jsonPath("$[1].parentThreadId").value(idText(2)));

    mockMvc
        .perform(get("/api/harness/threads/" + idText(3) + "/tree"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("thread " + idText(3) + " does not exist"));

    verify(runtime).getThreadTree(id(1));
    verify(runtime).getThreadTree(id(3));
    verify(runtime, never()).getThreadSnapshot(any());
    verifyNoInteractions(modelRequestDebugService, interactionService);
  }

  /** 非 canonical UUID 在进入 Runtime 前拒绝；未知节点沿用快照的 404 语义。 */
  @Test
  void treeRejectsInvalidUuidAndReturnsNotFoundForMissingThread() throws Exception {
    mockMvc.perform(get("/api/harness/threads/not-a-uuid/tree")).andExpect(status().isBadRequest());
    verifyNoInteractions(runtime);
    when(runtime.getThreadTree(id(999)))
        .thenThrow(DomainException.notFound("thread", "thread " + idText(999) + " does not exist"));

    mockMvc
        .perform(get("/api/harness/threads/" + idText(999) + "/tree"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("thread " + idText(999) + " does not exist"));
  }

  /** 意图：可见但未授权的 Actor 获得禁用 advisory；不可见资源仍为 404。 */
  @Test
  void compactionAvailabilityIsActorAware() throws Exception {
    var agent = mock(TurnIdentity.AgentSnapshot.class);
    when(agent.agentId()).thenReturn(id(2));
    when(activeTurn.agent()).thenReturn(agent);
    when(activeTurn.actorId()).thenReturn(PRINCIPAL.userId());
    when(turnAuthorization.readStartGrant(PRINCIPAL.userId(), id(1), id(2)))
        .thenReturn(Optional.of(new Grant(id(3), null, "source")));
    when(runtime.manualCompactionAvailability(any(CompactThreadCommand.class)))
        .thenReturn(
            ManualCompactionAvailability.disabled(
                ManualCompactionAvailability.DisabledReason.NOTHING_TO_COMPACT));

    mockMvc
        .perform(get("/api/harness/threads/" + idText(1) + "/compaction-availability"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(false))
        .andExpect(jsonPath("$.disabledReason").value("NOTHING_TO_COMPACT"));
    verify(visibility).requireThread(PRINCIPAL, id(1));
    verify(runtime).manualCompactionAvailability(any(CompactThreadCommand.class));
    verify(runtime, never()).getThreadSnapshot(any());

    mockMvc
        .perform(get("/api/harness/threads/not-a-uuid/compaction-availability"))
        .andExpect(status().isBadRequest());

    doThrow(DomainException.notFound("thread", "thread " + idText(999) + " does not exist"))
        .when(visibility)
        .requireThread(PRINCIPAL, id(999));
    mockMvc
        .perform(get("/api/harness/threads/" + idText(999) + "/compaction-availability"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("thread " + idText(999) + " does not exist"));
  }

  @Test
  void compactionAvailabilityDisablesNonActorWithoutCallingRuntimePlan() throws Exception {
    when(activeTurn.actorId()).thenReturn(id(2));

    mockMvc
        .perform(get("/api/harness/threads/" + idText(1) + "/compaction-availability"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(false))
        .andExpect(jsonPath("$.disabledReason").value("EXECUTION_FORBIDDEN"));

    verify(runtime, never()).manualCompactionAvailability(any(CompactThreadCommand.class));
    verifyNoInteractions(turnAuthorization);
  }

  private static ThreadTreeNode treeNode(ThreadState thread) {
    return new ThreadTreeNode(
        thread,
        new BranchSettings(
            "demo-agent", BuiltinExecution.of(new ModelSelection("gpt-5", "default"))),
        ThreadRuntimeStatus.IDLE,
        null,
        new EntryPathMetrics(0, 0));
  }
}
