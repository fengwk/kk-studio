package fun.fengwk.kkstudio.platform.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.ToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWaitPage;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteraction;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteractionPage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess.VisibleThread;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Placement;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 根归属一致性：查询按可见 Thread 事实投影来源与真实根，提交按 Runtime 解析同一后代来源的真实根。 */
class InteractionRootAttributionConsistencyTest {

  private static final UUID ZERO_UUID = new UUID(0L, 0L);

  private static UUID id(long value) {
    return new UUID(0L, value);
  }

  private static final StudioPrincipal ACTOR =
      new StudioPrincipal(new UUID(0, 1), "tester", StudioRole.ADMIN);
  private ResourceAccess access;
  private EnvironmentService environmentService;
  private ObjectProvider<HarnessRuntime> runtimes;
  private HarnessRuntime runtime;
  private HarnessPlacementQuery placementQuery;
  private InteractionQueryService queryService;
  private InteractionService interactionService;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    environmentService = mock(EnvironmentService.class);
    runtimes = mock(ObjectProvider.class);
    runtime = mock(HarnessRuntime.class);

    when(runtimes.getIfAvailable()).thenReturn(runtime);
    when(runtime.listEnvironmentWaitCandidates(any(), any(), anyInt()))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(), false));
    access = mock(ResourceAccess.class);
    placementQuery = mock(HarnessPlacementQuery.class);
    queryService =
        new InteractionQueryService(access, environmentService, runtimes, placementQuery);
    interactionService = new InteractionService(runtimes, access);
  }

  /** 测试意图：查询只做一次可见 Thread 批量解析；提交独立验证同一后代来源的真实根。 */
  @Test
  void queryAndSubmitAttributeSameDescendantToRoot() {
    UUID childThreadId = id(100);
    UUID rootThreadId = id(101);
    UUID rootSessionId = id(400);
    UUID workspaceId = id(200);

    when(runtime.findRootThreadId(childThreadId)).thenReturn(Optional.of(rootThreadId));
    when(access.visibleThreads(ACTOR, List.of(childThreadId)))
        .thenReturn(
            Map.of(
                childThreadId,
                new VisibleThread(
                    new ThreadRoot(childThreadId, rootThreadId, rootSessionId, ThreadKind.USER),
                    new Placement(workspaceId, "workspace", true))));

    // 查询：来源与真实根及根 Session 由同一次可见性查询返回。
    PendingInteraction row =
        new PendingInteraction(
            id(900),
            childThreadId,
            id(401),
            ToolInvocationStatus.WAITING_INPUT,
            "call",
            "ask_user",
            "{}",
            null,
            Instant.parse("2026-03-01T10:00:00Z"));
    when(runtime.listPendingInteractions(
            Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(List.of(row), false));

    InteractionPageDTO page = queryService.listInteractions(ACTOR, null, null, 10);

    assertEquals(1, page.getItems().size());
    InteractionDTO.Input dto = assertInstanceOf(InteractionDTO.Input.class, page.getItems().get(0));
    assertEquals(childThreadId.toString(), dto.threadId());
    assertEquals(rootThreadId.toString(), dto.rootThreadId());
    assertEquals(workspaceId.toString(), dto.source().getId());
    assertEquals("WORKSPACE", dto.source().getKind());
    assertEquals("workspace", dto.source().getTitle());

    // 提交：同一后代来源也按相同 Runtime 事实解析真实根。
    ToolInputSubmissionCommand command =
        new ToolInputSubmissionCommand(
            childThreadId, id(102), id(103), "alice", false, List.of(List.of("ans")));
    when(runtime.submitToolInput(any(ToolInputSubmissionCommand.class)))
        .thenReturn(mock(ToolInputAcceptance.class));

    interactionService.submitInput(ACTOR, command);

    // 查询仅批量解析一次可见性；写入在同一后代的真实根上实施权限围栏。
    verify(access, times(1)).visibleThreads(ACTOR, List.of(childThreadId));
    verify(access).lockThread(ACTOR, childThreadId);
    verify(runtime, times(1)).findRootThreadId(childThreadId);
  }

  /** 无产品归属时独立任务使用 agent 名；缺失 agent 名时使用根名称。 */
  @Test
  void standaloneTaskFallsBackToRootName() {
    UUID root = id(1);
    UUID session = id(2);
    stubSingleRoot(root, session, ThreadKind.PLUGIN_TASK);
    ThreadState thread = mock(ThreadState.class);
    when(thread.kind()).thenReturn(ThreadKind.PLUGIN_TASK);
    when(thread.name()).thenReturn("root name");
    BranchSettings settings = mock(BranchSettings.class);
    EntryCurrentState entry = mock(EntryCurrentState.class);
    when(entry.baseSettings()).thenReturn(settings);
    ThreadSnapshot snapshot = mock(ThreadSnapshot.class);
    when(snapshot.thread()).thenReturn(thread);
    when(snapshot.entryState()).thenReturn(entry);
    when(runtime.getThreadSnapshot(root)).thenReturn(snapshot);

    InteractionDTO dto = queryService.listInteractions(ACTOR, null, null, 10).getItems().get(0);
    assertEquals("AGENT_TASK", dto.source().getKind());
    assertEquals(root.toString(), dto.source().getId());
    assertEquals("root name", dto.source().getTitle());
    assertNull(dto.source().getLink());
    verify(access, times(1)).visibleThreads(ACTOR, List.of(root));
  }

  private void stubSingleRoot(UUID root, UUID session, ThreadKind kind) {
    when(access.visibleThreads(ACTOR, List.of(root)))
        .thenReturn(
            Map.of(root, new VisibleThread(new ThreadRoot(root, root, session, kind), null)));
    PendingInteraction row =
        new PendingInteraction(
            id(9),
            root,
            session,
            ToolInvocationStatus.WAITING_INPUT,
            "call",
            "ask",
            "{}",
            null,
            Instant.parse("2026-03-01T10:00:00Z"));
    when(runtime.listPendingInteractions(
            Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(List.of(row), false));
  }
}
