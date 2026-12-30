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
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWaitPage;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteraction;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteractionPage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.EnvironmentWorkFreshness;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility.VisibleThread;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalInteractionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessInteractionTargets;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

/** 待处理交互统一查询用例 {@link InteractionQueryService} 的单元测试。 */
class InteractionQueryServiceTest {

  private static final Long SPACE = id(9000);
  private static final StudioPrincipal ACTOR = new StudioPrincipal(id(1), StudioRole.ADMIN);

  private static Long id(long value) {
    return (value);
  }

  private static PendingInteraction waiting(
      Long invocation, Long source, Long session, Instant createdAt) {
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
      Long invocation, Long source, Long session, Instant at) {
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

  private HarnessVisibility access;
  private EnvironmentService environmentService;
  private HarnessPlacementQuery placements;

  private HarnessRuntime runtime;
  private InteractionQueryService service;
  private final Map<Long, VisibleThread> visibleThreads = new HashMap<>();

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    access = mock(HarnessVisibility.class);
    environmentService = mock(EnvironmentService.class);
    placements = mock(HarnessPlacementQuery.class);

    runtime = mock(HarnessRuntime.class);

    when(runtime.listPendingInteractions(any(), any(), anyInt()))
        .thenReturn(new PendingInteractionPage(List.of(), false));
    when(runtime.listEnvironmentWaitCandidates(any(), any(), anyInt()))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(), false));
    when(placements.environmentWorkFreshness(
            nullable(Long.class), nullable(EnvironmentWorkFreshness.class), anyInt()))
        .thenReturn(List.of());
    when(access.visibleThreads(eq(ACTOR), anyCollection()))
        .thenAnswer(
            invocation -> {
              @SuppressWarnings("unchecked")
              List<Long> sourceIds = List.copyOf(invocation.getArgument(1));
              Map<Long, VisibleThread> result = new HashMap<>();
              for (Long sourceId : sourceIds) {
                if (visibleThreads.containsKey(sourceId)) {
                  result.put(sourceId, visibleThreads.get(sourceId));
                }
              }
              return result;
            });
    service =
        new InteractionQueryService(
            access,
            environmentService,
            runtime,
            placements,
            mock(LocalPendingInteractionQuery.class));
  }

  private void visibleWorkspace(Long source, Long root, Long session) {
    visibleThreads.put(
        source,
        new VisibleThread(
            new ThreadRoot(source, root, session, ThreadKind.USER),
            new Placement(SPACE, id(501), "/workspace")));
  }

  private void manualPage(List<PendingInteraction> rows, boolean hasMore) {
    when(runtime.listPendingInteractions(null, null, InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(rows, hasMore));
  }

  @Test
  void executionPagesOnlyCurrentActionableTargetsAndRechecksAccess() {
    var actor = new StudioPrincipal(1L, StudioRole.USER);
    var source = new Execution(2L, 1L, 9L, 9L, 11L, SPACE, 4L, "/workspace", 5L);
    var lookup = mock(ExecutionLookup.class);
    when(lookup.find(6L)).thenReturn(Optional.of(source));
    visibleWorkspace(10L, 10L, 3L);
    when(access.visibleThreads(eq(actor), anyCollection())).thenReturn(visibleThreads);
    var turn = mock(TurnIdentity.class, RETURNS_DEEP_STUBS);
    when(turn.actorId()).thenReturn(1L);
    when(turn.spaceId()).thenReturn(SPACE);
    when(turn.agent().agentId()).thenReturn(7L);
    when(turn.controlId()).thenReturn(8L);
    when(runtime.findActiveThreadTurn(10L)).thenReturn(Optional.of(turn));
    var spaces = mock(SpaceAccess.class);
    var targets = mock(HarnessInteractionTargets.class);
    var at = Instant.ofEpochMilli(1234);
    var rows = IntStream.rangeClosed(1, 103).mapToObj(i -> waiting(id(i), 10L, 3L, at)).toList();
    manualPage(rows, false);
    when(runtime.listPendingInteractions(at, 101L, InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(rows.subList(101, 103), false));
    var expected =
        rows.stream()
            .map(PendingInteraction::invocationId)
            .filter(i -> i != 50 && i != 102)
            .toList();
    for (var id : expected) {
      when(targets.invocation(10L, id))
          .thenReturn(new HarnessInteractionTargets.Target(10L, id, null, turn));
    }
    var executions =
        new ExecutionInteractionService(
            targets,
            runtime,
            lookup,
            spaces,
            mock(HarnessTurnAuthorization.class),
            service,
            mock(InteractionService.class),
            mock(LocalPendingInteractionQuery.class),
            mock(LocalInteractionService.class),
            mock(PlatformTransactionManager.class));
    var op =
        new ExecutionThreadInteractionOperations()
            .threadInteractions(executions, new ObjectMapper());
    var first =
        JsonValues.readTree(
            op.execute(new ExecutionRequest(source, 6L, List.of("10"), null, null, () -> true))
                .getResultJson());
    assertEquals(
        expected.subList(0, 100),
        first
            .path("items")
            .valueStream()
            .map(row -> Long.valueOf(row.path("interactionId").asString()))
            .toList());
    assertEquals(true, first.path("hasMore").asBoolean());
    assertEquals("1234:101", first.path("nextCursor").asString());
    var next =
        new ExecutionRequest(
            source,
            6L,
            List.of("10", "--cursor", first.path("nextCursor").asString()),
            null,
            null,
            () -> true);
    var last = JsonValues.readTree(op.execute(next).getResultJson());
    assertEquals(
        List.of("103"),
        last.path("items").valueStream().map(row -> row.path("interactionId").asString()).toList());
    assertEquals(false, last.path("hasMore").asBoolean());
    assertEquals(false, last.has("nextCursor"));
    var current =
        new ExecutionRequest(source, 6L, List.of("--cursor", "1234:101"), null, null, () -> true);
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, op.execute(current).getErrorCode());
    when(spaces.revoked(turn)).thenReturn(true);
    assertEquals(
        JsonValues.readTree("[]"),
        JsonValues.readTree(op.execute(next).getResultJson()).path("items"));
    when(lookup.find(6L)).thenReturn(Optional.empty());
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, op.execute(next).getErrorCode());
  }

  private static final String ENVIRONMENT_ID = "333333333333333333";

  private static PendingEnvironmentWait environmentWait(
      Long root, Instant at, Long invocation, int count) {
    return new PendingEnvironmentWait(
        root, EnvironmentId.parse(ENVIRONMENT_ID), at, invocation, count);
  }

  /**
   * A single batched authority lookup maps child sources to durable roots; invisible IDs are
   * omitted.
   */
  @Test
  void batchesAuthorityForSourcesAndPreservesDescendantCoordinates() {
    Long root = id(10);
    Long rootSession = id(11);
    Long child = id(12);
    Long childSession = id(13);
    Long hidden = id(14);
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
    assertEquals(SPACE.toString(), dto.spaceId());
    verify(access).visibleThreads(ACTOR, List.of(child, hidden));
    verify(runtime, never()).getThreadHistory(any(Long.class));
  }

  /** 一页结果只需每个来源的 limit + 1 条可见项，不继续读取后续来源页。 */
  @Test
  void stopsReadingSourceAfterLimitPlusOneVisibleItems() {
    Long source = id(19);
    Long session = id(23);
    Instant at = Instant.parse("2026-03-01T10:00:00Z");
    visibleWorkspace(source, source, session);
    List<PendingInteraction> rows =
        IntStream.range(0, InteractionQueryService.SOURCE_PAGE_SIZE)
            .mapToObj(i -> waiting(id(1000 + i), source, session, at.plusSeconds(i)))
            .toList();
    manualPage(rows, true);

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 1);

    assertEquals(1, page.getItems().size());
    assertEquals(InteractionCursor.encode(at, id(1000)), page.getNextCursor());
    verify(runtime, times(1))
        .listPendingInteractions(any(), any(), eq(InteractionQueryService.SOURCE_PAGE_SIZE));
  }

  /** 后续页直接从请求游标读取并按游标之后的顺序返回。 */
  @Test
  void readsFollowingPagesFromRequestedCursor() {
    Long firstSource = id(20);
    Long secondSource = id(21);
    Long thirdSource = id(22);
    Long session = id(23);
    Instant at = Instant.parse("2026-03-01T10:00:00Z");
    PendingInteraction first = waiting(id(24), firstSource, session, at);
    PendingInteraction second = waiting(id(25), secondSource, session, at.plusSeconds(1));
    PendingInteraction third = waiting(id(26), thirdSource, session, at.plusSeconds(2));
    visibleWorkspace(firstSource, firstSource, session);
    visibleWorkspace(secondSource, secondSource, session);
    visibleWorkspace(thirdSource, thirdSource, session);
    manualPage(List.of(first, second), false);
    when(runtime.listPendingInteractions(at, id(24), InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(List.of(second, third), false));
    when(runtime.listPendingInteractions(
            at.plusSeconds(1), id(25), InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(List.of(third), false));

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 1);
    InteractionPageDTO secondPage = service.listInteractions(ACTOR, null, page.getNextCursor(), 1);
    InteractionPageDTO thirdPage =
        service.listInteractions(ACTOR, null, secondPage.getNextCursor(), 1);

    assertEquals(id(24).toString(), input(page.getItems().getFirst()).toolInvocationId());
    assertEquals(id(25).toString(), input(secondPage.getItems().getFirst()).toolInvocationId());
    assertEquals(id(26).toString(), input(thirdPage.getItems().getFirst()).toolInvocationId());
    assertNull(thirdPage.getNextCursor());
  }

  /** An invisible tail cannot justify a cursor or supply its key. */
  @Test
  void hiddenTailDoesNotCreateCursorAndCursorJumpsToLastVisibleKey() {
    Long firstSource = id(30);
    Long hiddenSource = id(31);
    Long laterSource = id(32);
    Long session = id(33);
    Instant firstAt = Instant.parse("2026-03-01T10:00:00Z");
    Instant hiddenAt = firstAt.plusSeconds(1);
    Instant laterAt = firstAt.plusSeconds(2);
    PendingInteraction first = waiting(id(34), firstSource, session, firstAt);
    PendingInteraction hidden = waiting(id(35), hiddenSource, session, hiddenAt);
    PendingInteraction later = waiting(id(36), laterSource, session, laterAt);
    visibleWorkspace(firstSource, firstSource, session);
    visibleWorkspace(laterSource, laterSource, session);
    manualPage(List.of(first, hidden, later), false);
    when(runtime.listPendingInteractions(firstAt, id(34), InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(List.of(hidden, later), false));

    InteractionPageDTO firstPage = service.listInteractions(ACTOR, null, null, 1);

    assertEquals(firstAt.toEpochMilli() + ":" + id(34), firstPage.getNextCursor());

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
    Long missing = id(40);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class, () -> service.listInteractions(ACTOR, missing, null, 10))
            .code());
    verify(access).visibleThreads(eq(ACTOR), eq(List.of(missing)));

    Long child = id(41);
    Long root = id(42);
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
  void explicitRootLimitsItemsAndFreshness() {
    Long root = id(44);
    Long child = id(45);
    Long otherRoot = id(46);
    Long session = id(47);
    Instant at = Instant.EPOCH.plusSeconds(1);
    visibleWorkspace(root, root, session);
    visibleWorkspace(child, root, session);
    visibleWorkspace(otherRoot, otherRoot, id(48));
    manualPage(
        List.of(waiting(id(80), child, session, at), waiting(id(81), otherRoot, id(48), at)),
        false);
    var otherWait = environmentWait(otherRoot, at, id(82), 3);
    when(runtime.listEnvironmentWaitCandidates(
            null, null, InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(otherWait), false));
    when(placements.environmentWorkFreshness(root, null, InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(List.of(new EnvironmentWorkFreshness(root, id(83), at.plusSeconds(5))));

    var page = service.listInteractions(ACTOR, root, null, 1);
    assertEquals(root.toString(), input(page.getItems().getFirst()).rootThreadId());
    assertEquals(at.plusSeconds(5), page.getFreshnessAt());
    assertNull(page.getNextCursor());
    verify(environmentService, never()).findReadyLeaseUntil(otherWait.environmentId());
  }

  /** Approval payload and same-file queue projection remain intact under the new source DTO. */
  @Test
  void approvalRetainsApprovalDetailsAndWorkspaceCue() {
    Long source = id(50);
    Long session = id(51);
    Long invocation = id(52);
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
    assertEquals(SPACE.toString(), dto.spaceId());
  }

  /** Manual and environment waits share one ordered cursor sequence. */
  @Test
  void mergesEnvironmentWaitAndManualInteractionBySharedKey() {
    Long root = id(55);
    Long session = id(56);
    Instant environmentAt = Instant.parse("2026-03-01T10:00:00Z");
    Instant manualAt = environmentAt.plusSeconds(1);
    PendingEnvironmentWait waiting = environmentWait(root, environmentAt, id(57), 3);
    PendingInteraction manual = waiting(id(58), root, session, manualAt);
    visibleWorkspace(root, root, session);
    when(environmentService.requireName(EnvironmentId.parse(ENVIRONMENT_ID))).thenReturn("dev");
    when(runtime.listEnvironmentWaitCandidates(
            null, null, InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(waiting), false));
    manualPage(List.of(manual), false);
    when(runtime.listPendingInteractions(
            environmentAt, id(57), InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingInteractionPage(List.of(manual), false));

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 1);

    assertEquals(environmentAt, page.getItems().getFirst().createdAt());
    assertEquals(3, environmentWait(page.getItems().getFirst()).waitingCount());
    assertEquals(InteractionCursor.encode(environmentAt, id(57)), page.getNextCursor());
    var next = service.listInteractions(ACTOR, null, page.getNextCursor(), 1);
    assertEquals(id(58).toString(), input(next.getItems().getFirst()).toolInvocationId());
    assertNull(next.getNextCursor());
  }

  /**
   * READY candidates are not displayed, and freshness is scoped to visible canonical roots only.
   */
  @Test
  void readyEnvironmentCandidatesAndHiddenFreshnessDoNotLeak() {
    Long visibleRoot = id(60);
    Long visibleSession = id(61);
    Long hiddenRoot = id(62);
    Instant now = Instant.parse("2026-03-01T10:00:00Z");
    PendingEnvironmentWait readyCandidate = environmentWait(visibleRoot, now, id(63), 1);
    visibleWorkspace(visibleRoot, visibleRoot, visibleSession);
    when(runtime.listEnvironmentWaitCandidates(
            null, null, InteractionQueryService.SOURCE_PAGE_SIZE))
        .thenReturn(new PendingEnvironmentWaitPage(List.of(readyCandidate), false));
    when(environmentService.findReadyLeaseUntil(EnvironmentId.parse(ENVIRONMENT_ID)))
        .thenReturn(Optional.of(now.plusSeconds(30)));
    when(placements.environmentWorkFreshness(
            nullable(Long.class), nullable(EnvironmentWorkFreshness.class), anyInt()))
        .thenReturn(
            List.of(
                new EnvironmentWorkFreshness(
                    visibleRoot, readyCandidate.environmentId().value(), null),
                new EnvironmentWorkFreshness(visibleRoot, id(64), now.plusSeconds(40)),
                new EnvironmentWorkFreshness(hiddenRoot, id(65), now.plusSeconds(1))));

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 5);

    assertEquals(0, page.getItems().size());
    assertEquals(now.plusSeconds(30), page.getFreshnessAt());
    verify(environmentService).findReadyLeaseUntil(EnvironmentId.parse(ENVIRONMENT_ID));
    verify(environmentService, never()).findReadyLeaseUntil(EnvironmentId.of(id(65)));
  }

  @Test
  void excludesPendingInputFromInaccessibleSession() {
    Long root = id(70);
    Long session = id(71);
    Long child = id(72);
    PendingInteraction row = waiting(id(73), child, session, Instant.EPOCH.plusSeconds(1));
    manualPage(List.of(waiting(id(74), root, id(75), Instant.EPOCH), row), false);

    InteractionPageDTO page = service.listInteractions(ACTOR, null, null, 5);

    assertEquals(0, page.getItems().size());
    verify(access).visibleThreads(ACTOR, List.of(root, child));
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
