package fun.fengwk.kkstudio.platform.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWaitPage;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteraction;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteractionPage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility.VisibleThread;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingQuestionQuery;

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
  private HarnessTurnAuthorization turnAuthorization;
  private HarnessVisibility visibility;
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
    turnAuthorization = mock(HarnessTurnAuthorization.class);
    visibility = mock(HarnessVisibility.class);
    placementQuery = mock(HarnessPlacementQuery.class);
    queryService =
        new InteractionQueryService(
            visibility,
            environmentService,
            runtimes,
            placementQuery,
            mock(LocalPendingQuestionQuery.class));
    interactionService =
        new InteractionService(runtimes, turnAuthorization, mock(PlatformTransactionManager.class));
  }

  /** 测试意图：查询只做一次可见 Thread 批量解析；提交独立验证同一后代来源的真实根。 */
  @Test
  void queryAndSubmitAttributeSameDescendantToRoot() {
    UUID childThreadId = id(100);
    UUID rootThreadId = id(101);
    UUID rootSessionId = id(400);
    UUID workspaceId = id(200);

    when(runtime.findRootThreadId(childThreadId)).thenReturn(Optional.of(rootThreadId));
    when(visibility.visibleThreads(ACTOR, List.of(childThreadId)))
        .thenReturn(
            Map.of(
                childThreadId,
                new VisibleThread(
                    new ThreadRoot(childThreadId, rootThreadId, rootSessionId, ThreadKind.USER),
                    new Placement(workspaceId, null, null))));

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
    assertEquals("CHAT_SPACE", dto.source().getKind());
    assertEquals("Chat space", dto.source().getTitle());

    // 提交：同一后代来源也按相同 Runtime 事实解析真实根。
    TurnIdentity turn = mock(TurnIdentity.class);
    when(turn.turnId()).thenReturn(id(103));
    when(runtime.findActiveTurn(childThreadId)).thenReturn(Optional.of(turn));
    TurnToolInputSubmissionCommand command =
        new TurnToolInputSubmissionCommand(
            childThreadId,
            ACTOR.userId(),
            id(103),
            id(102),
            id(104),
            "spoofed",
            false,
            List.of(List.of("ans")));
    when(runtime.submitTurnToolInput(any(TurnToolInputSubmissionCommand.class)))
        .thenReturn(mock(ToolInputAcceptance.class));

    interactionService.submitInput(ACTOR, command);

    // 查询仍通过可见性投影；写入另行锁定根 Session 的 Chat Space 授权。
    verify(visibility, times(1)).visibleThreads(ACTOR, List.of(childThreadId));
    verify(turnAuthorization).lockActive(ACTOR.userId(), rootThreadId, turn);
    verify(runtime, times(1)).findRootThreadId(childThreadId);
  }

  /** Interaction queries expose only roots placed in a visible Chat Space. */
  @Test
  void visiblePluginTaskIsAttributedToItsSpacePlacement() {
    UUID root = id(1);
    UUID session = id(2);
    stubSingleRoot(root, session, ThreadKind.PLUGIN_TASK);
    InteractionDTO dto = queryService.listInteractions(ACTOR, null, null, 10).getItems().get(0);
    assertEquals("CHAT_SPACE", dto.source().getKind());
    assertEquals(id(500).toString(), dto.source().getId());
    assertEquals("Chat space", dto.source().getTitle());
    assertEquals("/spaces/" + id(500), dto.source().getLink());
    verify(visibility, times(1)).visibleThreads(ACTOR, List.of(root));
  }

  private void stubSingleRoot(UUID root, UUID session, ThreadKind kind) {
    when(visibility.visibleThreads(ACTOR, List.of(root)))
        .thenReturn(
            Map.of(
                root,
                new VisibleThread(
                    new ThreadRoot(root, root, session, kind),
                    new Placement(id(500), null, null))));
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
