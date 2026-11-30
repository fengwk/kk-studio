package fun.fengwk.kkstudio.platform.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWaitPage;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteraction;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteractionPage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionSourceDTO;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.EnvironmentWorkFreshness;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess.VisibleThread;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Placement;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 待处理交互统一查询用例 {@link InteractionQueryService} 的单元测试。 */
class InteractionQueryServiceTest {

  private static final UUID ZERO_UUID = new UUID(0L, 0L);
  private static final UUID WORKSPACE = id(9000);
  private static final StudioPrincipal ACTOR =
      new StudioPrincipal(id(1), "tester", StudioRole.ADMIN);

  private static UUID id(long value) {
    return new UUID(0L, value);
  }

  private static PendingInteraction waiting(
      UUID invocation, UUID source, UUID session, Instant createdAt) {
    return new PendingInteraction(
        invocation,
        source,
        session,
        ToolInvocationStatus.WAITING_INPUT,
        "call",
        "ask_user",
        "{}",
        null,
        createdAt);
  }

  private static PendingInteraction approval(
      UUID invocation, UUID source, UUID session, Instant at) {
    return new PendingInteraction(
        invocation,
        source,
        session,
        ToolInvocationStatus.WAITING_APPROVAL,
        "approve-call",
        "edit",
        "{\"path\":\"/a/b\"}",
        "{\"allowed\":false}",
        at);
  }

  private static InteractionDTO.Input input(InteractionDTO item) {
    return assertInstanceOf(InteractionDTO.Input.class, item);
  }

  private static InteractionDTO.Approval approval(InteractionDTO item) {
    return assertInstanceOf(InteractionDTO.Approval.class, item);
  }

  private static InteractionDTO.EnvironmentWait environmentWait(InteractionDTO item) {
    return assertInstanceOf(InteractionDTO.EnvironmentWait.class, item);
  }

  private ResourceAccess access;
  private EnvironmentService environmentService;
  private HarnessPlacementQuery placements;
  private ObjectProvider<HarnessRuntime> runtimes;
  private HarnessRuntime runtime;
  private InteractionQueryService service;
  private final Map<UUID, VisibleThread> visibleThreads = new HashMap<>();

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    access = mock(ResourceAccess.class);
    environmentService = mock(EnvironmentService.class);
    placements = mock(HarnessPlacementQuery.class);
    runtimes = mock(ObjectProvider.class);
    runtime = mock(HarnessRuntime.class);
    when(runtimes.getIfAvailable()).thenReturn(runtime);
    when(runtime.listPendingInteractions(any(), any(), anyInt()))
        .thenReturn(new PendingInteractionPage(List.of(), false));
    when(runtime.listEnvironmentWaitCandidates(any(), any(), anyInt()))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(), false));
    when(placements.environmentWorkFreshness(
            nullable(UUID.class), nullable(EnvironmentWorkFreshness.class), anyInt()))
        .thenReturn(List.of());
    when(access.visibleThreads(eq(ACTOR), anyCollection()))
        .thenAnswer(
            invocation -> {
              @SuppressWarnings("unchecked")
              List<UUID> sourceIds = List.copyOf(invocation.getArgument(1));
              Map<UUID, VisibleThread> result = new HashMap<>();
              for (UUID sourceId : sourceIds) {
                if (visibleThreads.containsKey(sourceId)) {
                  result.put(sourceId, visibleThreads.get(sourceId));
                }
              }
              return result;
            });
    service = new InteractionQueryService(access, environmentService, runtimes, placements);
  }

  private void visibleWorkspace(UUID source, UUID root, UUID session) {
    visible(source, root, session, ThreadKind.USER, new Placement(WORKSPACE, "workspace", true));
  }

  private void visiblePlugin(UUID source, UUID root, UUID session) {
    visible(source, root, session, ThreadKind.PLUGIN_TASK, null);
  }

  private void visible(UUID source, UUID root, UUID session, ThreadKind kind, Placement placement) {
    visibleThreads.put(
        source, new VisibleThread(new ThreadRoot(source, root, session, kind), placement));
  }

  private void manualPage(List<PendingInteraction> rows, boolean hasMore) {
    when(runtime.listPendingInteractions(
            Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(rows, hasMore));
  }

  private static final String ENVIRONMENT_ID = "33333333-3333-3333-3333-333333333333";

  private static PendingEnvironmentWait environmentWait(
      UUID root, Instant at, UUID invocation, int count) {
    return new PendingEnvironmentWait(
        root, EnvironmentId.parse(ENVIRONMENT_ID), at, invocation, count);
  }

  /**
   * A single batched authority lookup maps child sources to durable roots; invisible IDs are
   * omitted.
   */
  @Test
  void batchesAuthorityForSourcesAndPreservesDescendantCoordinates() {
    UUID root = id(10);
    UUID rootSession = id(11);
    UUID child = id(12);
    UUID childSession = id(13);
    UUID hidden = id(14);
    Instant at = Instant.parse("2026-03-01T10:00:00Z");
    PendingInteraction childRow = waiting(id(15), child, childSession, at);
    PendingInteraction hiddenRow = waiting(id(16), hidden, id(17), at.plusSeconds(1));
    visibleWorkspace(child, root, rootSession);
    manualPage(List.of(childRow, hiddenRow), false);

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 10);

    assertEquals(1, page.getItems().size());
    InteractionDTO.Input dto = input(page.getItems().getFirst());
    assertEquals(child.toString(), dto.threadId());
    assertEquals(childSession.toString(), dto.sessionId());
    assertEquals(root.toString(), dto.rootThreadId());
    assertInstanceOf(InteractionSourceDTO.class, dto.source());
    assertEquals(1, page.getTotal());
    verify(access).visibleThreads(ACTOR, List.of(child, hidden));
    verify(runtime, never()).getThreadSnapshot(any(UUID.class));
  }

  /**
   * The complete count scans both streams in fixed 200-row pages, independently of the result
   * limit.
   */
  @Test
  void scansAndCountsEachPendingStreamInCountPages() {
    UUID firstSource = id(20);
    UUID secondSource = id(21);
    UUID thirdSource = id(22);
    UUID session = id(23);
    Instant at = Instant.parse("2026-03-01T10:00:00Z");
    PendingInteraction first = waiting(id(24), firstSource, session, at);
    PendingInteraction second = waiting(id(25), secondSource, session, at.plusSeconds(1));
    PendingInteraction third = waiting(id(26), thirdSource, session, at.plusSeconds(2));
    visibleWorkspace(firstSource, firstSource, session);
    visibleWorkspace(secondSource, secondSource, session);
    visibleWorkspace(thirdSource, thirdSource, session);
    manualPage(List.of(first, second), true);
    when(runtime.listPendingInteractions(
            at.plusSeconds(1), id(25), InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(List.of(third), false));

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 1);

    assertEquals(1, page.getItems().size());
    assertEquals(3, page.getTotal());
    verify(runtime)
        .listPendingInteractions(Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE);
    verify(runtime)
        .listPendingInteractions(
            at.plusSeconds(1), id(25), InteractionQueryService.COUNT_PAGE_SIZE);
    verify(runtime)
        .listEnvironmentWaitCandidates(
            Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE);
  }

  /** An invisible tail cannot justify a cursor or supply its key. */
  @Test
  void hiddenTailDoesNotCreateCursorAndCursorJumpsToLastVisibleKey() {
    UUID firstSource = id(30);
    UUID hiddenSource = id(31);
    UUID laterSource = id(32);
    UUID session = id(33);
    Instant firstAt = Instant.parse("2026-03-01T10:00:00Z");
    Instant hiddenAt = firstAt.plusSeconds(1);
    Instant laterAt = firstAt.plusSeconds(2);
    PendingInteraction first = waiting(id(34), firstSource, session, firstAt);
    PendingInteraction hidden = waiting(id(35), hiddenSource, session, hiddenAt);
    PendingInteraction later = waiting(id(36), laterSource, session, laterAt);
    visibleWorkspace(firstSource, firstSource, session);
    visibleWorkspace(laterSource, laterSource, session);
    manualPage(List.of(first, hidden, later), false);

    InteractionPageDTO firstPage = service.listInteractions(ACTOR, null, null, 1);

    assertEquals(firstAt.toEpochMilli() + ":" + id(34), firstPage.getNextCursor());
    assertEquals(2, firstPage.getTotal());

    InteractionPageDTO secondPage =
        service.listInteractions(ACTOR, null, firstPage.getNextCursor(), 1);
    assertEquals(1, secondPage.getItems().size());
    assertEquals(id(36).toString(), input(secondPage.getItems().getFirst()).toolInvocationId());
    assertNull(secondPage.getNextCursor());

    visibleThreads.remove(laterSource);
    InteractionPageDTO hiddenTail = service.listInteractions(ACTOR, null, null, 1);
    assertNull(hiddenTail.getNextCursor());
  }

  /**
   * Explicit roots must be authorized before canonicality is reported; neither error scans
   * candidates.
   */
  @Test
  void explicitRootRequiresVisibilityBeforeCanonicalRootValidation() {
    UUID missing = id(40);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class, () -> service.listInteractions(ACTOR, missing, null, 10))
            .code());
    verify(access).visibleThreads(eq(ACTOR), eq(List.of(missing)));

    UUID child = id(41);
    UUID root = id(42);
    visibleWorkspace(child, root, id(43));
    assertEquals(
        DomainErrorCode.VALIDATION,
        assertThrows(DomainException.class, () -> service.listInteractions(ACTOR, child, null, 10))
            .code());
    verify(runtime, never()).listPendingInteractions(any(), any(), anyInt());
    verify(runtime, never()).listEnvironmentWaitCandidates(any(), any(), anyInt());
  }

  /** An authorized root filter applies to both streams and excludes other visible roots. */
  @Test
  void explicitRootLimitsItemsTotalAndFreshness() {
    UUID root = id(44);
    UUID child = id(45);
    UUID otherRoot = id(46);
    UUID session = id(47);
    Instant at = Instant.EPOCH.plusSeconds(1);
    visibleWorkspace(root, root, session);
    visibleWorkspace(child, root, session);
    visibleWorkspace(otherRoot, otherRoot, id(48));
    manualPage(
        List.of(waiting(id(80), child, session, at), waiting(id(81), otherRoot, id(48), at)),
        false);
    var otherWait = environmentWait(otherRoot, at, id(82), 3);
    when(runtime.listEnvironmentWaitCandidates(
            Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(otherWait), false));
    when(placements.environmentWorkFreshness(root, null, InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(List.of(new EnvironmentWorkFreshness(root, id(83), at.plusSeconds(5))));

    var page = service.listInteractions(ACTOR, root, null, 1);
    assertEquals(1, page.getTotal());
    assertEquals(root.toString(), input(page.getItems().getFirst()).rootThreadId());
    assertEquals(at.plusSeconds(5), page.getFreshnessAt());
    assertNull(page.getNextCursor());
    verify(environmentService, never()).findReadyLeaseUntil(otherWait.environmentId());
  }

  /** Approval payload and same-file queue projection remain intact under the new source DTO. */
  @Test
  void approvalRetainsApprovalDetailsAndWorkspaceCue() {
    UUID source = id(50);
    UUID session = id(51);
    UUID invocation = id(52);
    Instant at = Instant.parse("2026-03-01T10:00:00Z");
    PendingInteraction row = approval(invocation, source, session, at);
    visibleWorkspace(source, source, session);
    when(runtime.countQueuedSameFileMutationsAfter(invocation)).thenReturn(2);
    manualPage(List.of(row), false);

    InteractionDTO.Approval dto =
        approval(service.listInteractions(ACTOR, null, null, 5).getItems().getFirst());

    assertEquals(JsonValues.readTree("{\"allowed\":false}"), dto.approval());
    assertEquals("{\"path\":\"/a/b\"}", dto.argumentsJson());
    assertEquals(2, dto.queuedSameFileCount());
    assertInstanceOf(InteractionSourceDTO.class, dto.source());
    assertEquals("WORKSPACE", dto.source().getKind());
    assertEquals("/workspaces/" + WORKSPACE, dto.source().getLink());
  }

  /**
   * Manual and environment waits share one ordered result and both contribute to the exact total.
   */
  @Test
  void mergesEnvironmentWaitAndManualInteractionBySharedKey() {
    UUID root = id(55);
    UUID session = id(56);
    Instant environmentAt = Instant.parse("2026-03-01T10:00:00Z");
    Instant manualAt = environmentAt.plusSeconds(1);
    PendingEnvironmentWait waiting = environmentWait(root, environmentAt, id(57), 3);
    PendingInteraction manual = waiting(id(58), root, session, manualAt);
    visibleWorkspace(root, root, session);
    when(environmentService.requireName(EnvironmentId.parse(ENVIRONMENT_ID))).thenReturn("dev");
    when(runtime.listEnvironmentWaitCandidates(
            Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(waiting), false));
    manualPage(List.of(manual), false);

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 1);

    assertEquals(2, page.getTotal());
    assertEquals(environmentAt, page.getItems().getFirst().createdAt());
    assertEquals(3, environmentWait(page.getItems().getFirst()).waitingCount());
    assertEquals(InteractionCursor.encode(environmentAt, id(57)), page.getNextCursor());
    var next = service.listInteractions(ACTOR, null, page.getNextCursor(), 1);
    assertEquals(2, next.getTotal());
    assertEquals(id(58).toString(), input(next.getItems().getFirst()).toolInvocationId());
    assertNull(next.getNextCursor());
  }

  /**
   * READY candidates are not displayed, and freshness is scoped to visible canonical roots only.
   */
  @Test
  void readyEnvironmentCandidatesAndHiddenFreshnessDoNotLeak() {
    UUID visibleRoot = id(60);
    UUID visibleSession = id(61);
    UUID hiddenRoot = id(62);
    Instant now = Instant.parse("2026-03-01T10:00:00Z");
    PendingEnvironmentWait readyCandidate = environmentWait(visibleRoot, now, id(63), 1);
    visibleWorkspace(visibleRoot, visibleRoot, visibleSession);
    when(runtime.listEnvironmentWaitCandidates(
            Instant.EPOCH, ZERO_UUID, InteractionQueryService.COUNT_PAGE_SIZE))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(readyCandidate), false));
    when(environmentService.findReadyLeaseUntil(EnvironmentId.parse(ENVIRONMENT_ID)))
        .thenReturn(Optional.of(now.plusSeconds(30)));
    when(placements.environmentWorkFreshness(
            nullable(UUID.class), nullable(EnvironmentWorkFreshness.class), anyInt()))
        .thenReturn(
            List.of(
                new EnvironmentWorkFreshness(
                    visibleRoot, readyCandidate.environmentId().value(), null),
                new EnvironmentWorkFreshness(visibleRoot, id(64), now.plusSeconds(40)),
                new EnvironmentWorkFreshness(hiddenRoot, id(65), now.plusSeconds(1))));

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 5);

    assertEquals(0, page.getItems().size());
    assertEquals(0, page.getTotal());
    assertEquals(now.plusSeconds(30), page.getFreshnessAt());
    verify(environmentService).findReadyLeaseUntil(EnvironmentId.parse(ENVIRONMENT_ID));
    verify(environmentService, never()).findReadyLeaseUntil(EnvironmentId.of(id(65)));
  }

  /**
   * A plugin task is visible only through its explicit cue and title; ordinary roots need no
   * snapshots.
   */
  @Test
  void visiblePluginTaskUsesPluginTitleWithoutWorkspacePlacement() {
    UUID root = id(70);
    UUID session = id(71);
    PendingInteraction row = waiting(id(72), root, session, Instant.EPOCH.plusSeconds(1));
    visiblePlugin(root, root, session);
    EntryCurrentState entryState = mock(EntryCurrentState.class);
    when(entryState.baseSettings())
        .thenReturn(
            new BranchSettings(
                "worker", BuiltinExecution.of(ModelSelection.model("m", "v1")), null));
    ThreadSnapshot snapshot = mock(ThreadSnapshot.class);
    when(snapshot.entryState()).thenReturn(entryState);
    when(runtime.getThreadSnapshot(root)).thenReturn(snapshot);
    manualPage(List.of(row), false);

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 5);

    assertEquals(1, page.getItems().size());
    InteractionSourceDTO source = input(page.getItems().getFirst()).source();
    assertEquals("worker", source.getTitle());
    assertEquals("AGENT_TASK", source.getKind());
    assertEquals(root.toString(), source.getId());
    assertNull(source.getLink());
    verify(runtime).getThreadSnapshot(root);
    verifyNoInteractions(environmentService);
  }

  /** Cursor and request validation fail before runtime access. */
  @Test
  void rejectsMalformedCursorAndInvalidLimit() {
    for (String cursor : List.of("nope", "12:not-a-uuid", "-1:" + id(1))) {
      assertEquals(
          DomainErrorCode.VALIDATION,
          assertThrows(
                  DomainException.class, () -> service.listInteractions(ACTOR, null, cursor, 10))
              .code());
    }
    for (int limit : new int[] {0, -1, InteractionQueryService.MAX_LIMIT + 1}) {
      assertEquals(
          DomainErrorCode.VALIDATION,
          assertThrows(
                  DomainException.class, () -> service.listInteractions(ACTOR, null, null, limit))
              .code());
    }
    verifyNoInteractions(runtime);
  }
}
