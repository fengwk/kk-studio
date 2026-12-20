package fun.fengwk.kkstudio.ide.view;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewState;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketTestAccess;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewSummary;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.orchestration.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/** 意图：C3 控制服务只以权威完整快照授权；显式实例/epoch 围栏、旧 revision 不回退、结构化 reason 与 OPEN 结果未知时的对账都必须保持精确。 */
class IdeViewServiceTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final UUID BROWSER_SESSION =
      UUID.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa");
  private static final UUID EVENT_NODE = UUID.fromString("bbbbbbbb-cccc-dddd-eeee-ffffffffffff");
  private static final UUID CONNECTION = UUID.fromString("12345678-1234-1234-1234-123456789abc");
  private static final UUID CLAIM = UUID.fromString("87654321-4321-4321-4321-cba987654321");
  private static final UUID USER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final UUID CHAT_SPACE_ID = UUID.fromString("88888888-8888-4888-8888-888888888888");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(USER_ID, "test", StudioRole.USER);
  private static final UUID ATTACHMENT_ID = UUID.fromString("abcdefab-cdef-4abc-8def-abcdefabcdef");
  private static final UUID ATTACHMENT_SESSION_ID =
      UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
  private static final String DAEMON_INSTANCE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
  private static final String REPLACEMENT_INSTANCE = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
  private static final String OLD_INSTANCE = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
  private static final String NEW_INSTANCE = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";

  private FakeTransport transport;
  private FakeBrowserUse browserUse;
  private IdeBootstrapTicketService tickets;
  private IdeViewSnapshotStore snapshots;
  private SpaceAccess chatSpaceAccess;
  private SessionBlobRefManager sessionBlobRefManager;
  private StorageBlobRepository blobRepository;
  private SessionBlobAccess sessionBlobAccess;
  private StorageBlobContentService blobContentService;
  private IdeDataGrantService ideDataGrants;
  private IdeViewService service;

  @BeforeEach
  void setUp() {
    transport = new FakeTransport();
    browserUse = new FakeBrowserUse();
    tickets = new IdeBootstrapTicketService();
    snapshots = new IdeViewSnapshotStore(transport);
    chatSpaceAccess = mock(SpaceAccess.class);
    when(chatSpaceAccess.canUseEnv(any(), any(), isNull())).thenReturn(true);
    when(chatSpaceAccess.visiblePlacement(any(), eq(ItemKind.SESSION), any()))
        .thenReturn(Optional.of(new Placement(UUID.randomUUID(), ENV.value(), null)));
    sessionBlobRefManager = mock(SessionBlobRefManager.class);
    blobRepository = mock(StorageBlobRepository.class);
    sessionBlobAccess =
        new SessionBlobAccess(chatSpaceAccess, sessionBlobRefManager, blobRepository);
    blobContentService = mock(StorageBlobContentService.class);
    ideDataGrants = mock(IdeDataGrantService.class);
    when(ideDataGrants.issue(any(), any(), any(), any(), anyLong(), anyString()))
        .thenReturn(new IdeDataGrantService.Target("daemon-public-key", null));
    service =
        new IdeViewService(
            transport,
            tickets,
            browserUse,
            snapshots,
            Duration.ofMillis(150),
            chatSpaceAccess,
            sessionBlobAccess,
            blobContentService,
            ideDataGrants);
  }

  @Test
  void requiresGrantService() {
    assertThrows(
        NullPointerException.class,
        () ->
            new IdeViewService(
                transport,
                tickets,
                browserUse,
                snapshots,
                Duration.ofSeconds(1),
                chatSpaceAccess,
                sessionBlobAccess,
                blobContentService,
                null));
  }

  @Test
  void admissionAndBothOffersShareOneStripeButNeitherAwaitHoldsIt() throws Exception {
    var connection = new ConnectionIdentity(EVENT_NODE, CONNECTION);
    var method =
        IdeViewService.class.getDeclaredMethod(
            "bindingOfferLock", EnvironmentId.class, ConnectionIdentity.class);
    method.setAccessible(true);
    var stripe = assertInstanceOf(ReentrantLock.class, method.invoke(service, ENV, connection));
    browserUse.onAdmission = () -> assertTrue(stripe.isHeldByCurrentThread());
    transport.onOffer = () -> assertTrue(stripe.isHeldByCurrentThread());
    Function<IdeResult, CompletableFuture<IdeResult>> unlockedReply =
        result ->
            new CompletableFuture<>() {
              @Override
              public IdeResult get(long timeout, TimeUnit unit) {
                assertFalse(stripe.isHeldByCurrentThread());
                return result;
              }
            };
    transport.pendingReply = unlockedReply.apply(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    transport.pendingReply = unlockedReply.apply(snapshot(6L));
    service.releaseConnection(ENV, connection);
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.RELEASE_CONNECTION), actions());
  }

  @Test
  void openViewRejectsEnvironmentWithoutPersonalUseAuthorizationBeforeNetworkAccess() {
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), null)).thenReturn(false);

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("RESOURCE_NOT_FOUND", error.reason());
    assertTrue(transport.commands.isEmpty());
    assertTrue(browserUse.admissions.isEmpty());
  }

  @Test
  void scopedOpenCarriesSpaceIntoBootstrapAndActions() {
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(true);
    transport.replies.add(openSnapshot(5L, 7L));
    EnvironmentIdeOpenViewDTO request =
        new EnvironmentIdeOpenViewDTO.Create(
            BROWSER_SESSION.toString(),
            EVENT_NODE.toString(),
            CONNECTION.toString(),
            CLAIM.toString(),
            "4",
            null,
            CHAT_SPACE_ID.toString());

    EnvironmentIdeViewDTO opened = openView(VIEW.toString(), request, PRINCIPAL);
    assertEquals("daemon-public-key", opened.getDaemonPublicKey());
    assertNull(opened.getP2p());
    verify(ideDataGrants)
        .issue(
            eq(new DaemonConnectionIdentity(ENV, DAEMON_INSTANCE)),
            eq(USER_ID),
            eq(UUID.nameUUIDFromBytes(HexFormat.of().parseHex("a".repeat(64)))),
            eq(VIEW),
            eq(7L),
            eq("A".repeat(43)));
    String ticketValue = opened.getEntryUrl().substring(opened.getEntryUrl().indexOf("token=") + 6);
    assertEquals(CHAT_SPACE_ID, tickets.consume(ticketValue).orElseThrow().chatSpaceId());
    IdeCommand openCommand = transport.commands.getFirst();
    assertEquals(IdeAction.OPEN_VIEW, openCommand.getAction());
    assertTrue(openCommand.hasChatSpaceId());
    assertEquals(CHAT_SPACE_ID.toString(), openCommand.getChatSpaceId());
    assertEquals(CHAT_SPACE_ID, snapshot().find(VIEW).orElseThrow().chatSpaceId());

    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    change.setDirectory("/next");
    transport.replies.add(snapshot(6L, summary(7L, CLAIM, "/daemon/next")));

    service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL);

    verify(chatSpaceAccess, times(4)).canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID);
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.CHANGE_DIRECTORY), actions());
  }

  @Test
  void resumeRejectsChangingTheChatSpaceContext() {
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(true);
    transport.replies.add(openSnapshot(5L, 7L));
    EnvironmentIdeOpenViewDTO request =
        new EnvironmentIdeOpenViewDTO.Create(
            BROWSER_SESSION.toString(),
            EVENT_NODE.toString(),
            CONNECTION.toString(),
            CLAIM.toString(),
            "4",
            null,
            CHAT_SPACE_ID.toString());
    openView(VIEW.toString(), request, PRINCIPAL);

    EnvironmentIdeOpenViewDTO changedScopeResume =
        new EnvironmentIdeOpenViewDTO.Resume(
            BROWSER_SESSION.toString(),
            EVENT_NODE.toString(),
            CONNECTION.toString(),
            CLAIM.toString(),
            "5",
            DAEMON_INSTANCE,
            "7",
            null);

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), changedScopeResume, PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void openViewDoesNotReturnBeforeTheIdeGrantIsAcknowledged() throws Exception {
    transport.replies.add(openSnapshot(5L, 7L));
    CompletableFuture<Void> grantAcknowledged = new CompletableFuture<>();
    CountDownLatch grantIssueStarted = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              grantIssueStarted.countDown();
              grantAcknowledged.join();
              return new IdeDataGrantService.Target("daemon-public-key", null);
            })
        .when(ideDataGrants)
        .issue(any(), any(), any(), any(), anyLong(), anyString());

    var executor = Executors.newSingleThreadExecutor();
    try {
      var response =
          executor.submit(() -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));
      assertTrue(grantIssueStarted.await(2, TimeUnit.SECONDS));
      assertFalse(response.isDone(), "open response must wait for the grant acknowledgement");
      grantAcknowledged.complete(null);
      assertEquals("daemon-public-key", response.get(2, TimeUnit.SECONDS).getDaemonPublicKey());
    } finally {
      grantAcknowledged.complete(null);
      executor.shutdownNow();
    }
  }

  @Test
  void firstCreateOpensWithoutPreflightListAndRejectsAnotherUserForTheSameView() {
    transport.replies.add(openSnapshot(5L, 7L));

    openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
    assertEquals(1, browserUse.admissions.size());

    assertThrows(
        DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
    assertEquals(2, browserUse.admissions.size());

    StudioPrincipal otherPrincipal =
        new StudioPrincipal(UUID.randomUUID(), "other", StudioRole.USER);
    assertThrows(
        DomainException.class,
        () -> openView(VIEW.toString(), createRequest(null), otherPrincipal));
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
    assertEquals(3, browserUse.admissions.size());
  }

  /** FIRST 只许可最初固定的 READY 实例；许可等待期间换代不能向新进程发送。 */
  @Test
  void firstAdmissionCannotOpenAfterReadyInstanceChanges() {
    browserUse.onAdmission =
        () -> transport.replaceCurrent(new DaemonConnectionIdentity(ENV, REPLACEMENT_INSTANCE));

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    assertEquals(1, browserUse.admissions.size());
    assertTrue(transport.commands.isEmpty());
  }

  @Test
  void openViewUsesExplicitInstanceAndCompleteSnapshot() {
    transport.replies.add(openSnapshot(5L, 7L));

    EnvironmentIdeViewDTO dto = openView(VIEW.toString(), createRequest("/client/dir"), PRINCIPAL);

    assertEquals(VIEW.toString(), dto.getViewId());
    assertEquals(BROWSER_SESSION.toString(), dto.getBrowserSessionId());
    assertEquals(DAEMON_INSTANCE, dto.getDaemonInstanceId());
    assertEquals(7L, dto.getBindingEpoch());
    assertEquals("/daemon/ws", dto.getWorkspacePath());
    assertTrue(dto.getEntryUrl().contains("?token="));
    assertFalse(dto.isRequiresResume());
    assertNotNull(dto.getEntryExpiresAt());
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));

    IdeCommand command = transport.commands.get(0);
    assertEquals(IdeAction.OPEN_VIEW, command.getAction());
    assertEquals(BROWSER_SESSION.toString(), command.getBrowserSessionId());
    assertEquals(0L, command.getExpectedBindingEpoch());
    assertEquals(DAEMON_INSTANCE, command.getExpectedDaemonInstanceId());
    IdeOpenAdmission.Request admission = browserUse.admissions.getFirst();
    assertEquals(EVENT_NODE, admission.identity().eventNodeId());
    assertEquals(CONNECTION, admission.identity().connectionId());
    assertEquals(BROWSER_SESSION, admission.browserSessionId());
    assertEquals(VIEW, admission.viewId());
    assertEquals(CLAIM, admission.claimId());
    assertEquals(4L, admission.intentRevision());
    assertInstanceOf(IdeOpenIntent.Create.class, admission.intent());
  }

  @Test
  void zeroRootOpenOmitsDirectoryAndKeepsWorkspaceBinding() {
    transport.replies.add(snapshot(5L, zeroRootSummary(7L, CLAIM)));

    EnvironmentIdeViewDTO dto = openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    assertNull(dto.getDirectory(), "a zero-root view must not report a directory");
    assertEquals("/daemon/ws", dto.getWorkspacePath());
    assertEquals(7L, dto.getBindingEpoch());
    assertTrue(dto.getEntryUrl().contains("?token="), "a zero-root claim still issues its entry");
    IdeCommand command = transport.commands.get(0);
    assertEquals(IdeAction.OPEN_VIEW, command.getAction());
    assertFalse(command.hasDirectory(), "no directory means zero roots, never a HOME fallback");
    assertNull(snapshot().find(VIEW).orElseThrow().directory());
  }

  @Test
  void resumeSurfacesDaemonActiveBindingConflictWithoutPublishingANewEpoch() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    transport.replies.add(
        IdeResult.newBuilder()
            .setOk(false)
            .setCode("VIEW_IN_USE")
            .setMessage("current IDE binding is still active")
            .build());

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> openView(VIEW.toString(), resumeRequest(DAEMON_INSTANCE, "7"), PRINCIPAL));

    assertEquals("VIEW_IN_USE", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.OPEN_VIEW), actions());
    assertEquals(7L, snapshot().find(VIEW).orElseThrow().bindingEpoch());
  }

  @Test
  void resumeReadsAuthoritativeViewOnceWhenItIsNotCached() {
    browserUse.authenticatedOwner = USER_ID;
    transport.replies.add(snapshot(5L, summary(7L, CLAIM)));
    transport.replies.add(snapshot(6L, summary(8L, CLAIM)));

    EnvironmentIdeViewDTO dto =
        openView(VIEW.toString(), resumeRequest(DAEMON_INSTANCE, "7"), PRINCIPAL);

    assertEquals(List.of(IdeAction.LIST_VIEWS, IdeAction.OPEN_VIEW), actions());
    assertEquals(1, browserUse.admissions.size());
    assertEquals(8L, dto.getBindingEpoch());
    assertFalse(dto.isRequiresResume());
    assertNotNull(dto.getEntryUrl());
  }

  @Test
  void replayReadsExactBindingWithoutSendingOpenAgain() {
    browserUse.admissionDecision = IdeOpenAdmission.Decision.REPLAY;
    browserUse.authenticatedOwner = USER_ID;
    transport.replies.add(snapshot(5L, summary(7L, CLAIM)));

    EnvironmentIdeViewDTO dto = openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    assertEquals(List.of(IdeAction.LIST_VIEWS), actions());
    assertEquals(1, browserUse.admissions.size());
    assertFalse(dto.isRequiresResume());
    assertNotNull(dto.getEntryUrl());
    assertNotNull(dto.getEntryExpiresAt());
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  /** 旧 epoch 尚未变化并不能证明在途 resume 没有执行。 */
  @Test
  void replayedResumeWithStillOldBindingRemainsUnknown() {
    browserUse.admissionDecision = IdeOpenAdmission.Decision.REPLAY;
    transport.replies.add(snapshot(5L, summary(7L, UUID.randomUUID())));

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> openView(VIEW.toString(), resumeRequest(DAEMON_INSTANCE, "7"), PRINCIPAL));

    assertEquals("IDE_OUTCOME_UNKNOWN", error.reason());
    assertEquals(List.of(IdeAction.LIST_VIEWS), actions());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void replayFailsClosedForDifferentClaimWithoutSendingOpen() {
    browserUse.admissionDecision = IdeOpenAdmission.Decision.REPLAY;
    UUID differentClaim = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
    transport.replies.add(snapshot(5L, summary(7L, differentClaim)));

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    assertEquals(List.of(IdeAction.LIST_VIEWS), actions());
    assertEquals(1, browserUse.admissions.size());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void recoverRejectsWrongInstanceOriginalClaimExactEpochAndNonOpenState() {
    UUID newConnection = UUID.fromString("fedcba98-7654-4321-8765-abcdef012345");
    UUID newClaim = UUID.fromString("11223344-5566-4778-899a-bbccddeeff00");
    EnvironmentIdeOpenViewDTO wrongInstance =
        recoverRequest(newConnection, newClaim, REPLACEMENT_INSTANCE, null);
    assertEquals(
        "VIEW_GONE",
        assertThrows(
                DomainException.class, () -> openView(VIEW.toString(), wrongInstance, PRINCIPAL))
            .reason());
    assertTrue(browserUse.admissions.isEmpty());
    assertTrue(transport.commands.isEmpty());

    UUID differentClaim = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
    transport.replies.add(snapshot(5L, summary(8L, differentClaim)));
    assertEquals(
        "STALE_BINDING",
        assertThrows(
                DomainException.class,
                () ->
                    openView(
                        VIEW.toString(),
                        recoverRequest(newConnection, newClaim, DAEMON_INSTANCE, null),
                        PRINCIPAL))
            .reason());

    transport.replies.add(snapshot(6L, summary(8L, CLAIM)));
    assertEquals(
        "STALE_BINDING",
        assertThrows(
                DomainException.class,
                () ->
                    openView(
                        VIEW.toString(),
                        recoverRequest(newConnection, newClaim, DAEMON_INSTANCE, "7"),
                        PRINCIPAL))
            .reason());

    transport.replies.add(
        snapshot(7L, summary(8L, CLAIM).toBuilder().setState(IdeViewState.CLOSING).build()));
    assertEquals(
        "STALE_BINDING",
        assertThrows(
                DomainException.class,
                () ->
                    openView(
                        VIEW.toString(),
                        recoverRequest(newConnection, newClaim, DAEMON_INSTANCE, "8"),
                        PRINCIPAL))
            .reason());
    assertEquals(
        List.of(IdeAction.LIST_VIEWS, IdeAction.LIST_VIEWS, IdeAction.LIST_VIEWS), actions());
  }

  @Test
  void recoverReadsOriginalBindingAndRequiresResumeWithoutIssuingEntry() {
    UUID newConnection = UUID.fromString("fedcba98-7654-4321-8765-abcdef012345");
    UUID newClaim = UUID.fromString("11223344-5566-4778-899a-bbccddeeff00");
    browserUse.authenticatedOwner = USER_ID;
    transport.replies.add(snapshot(5L, summary(7L, CLAIM)));
    EnvironmentIdeOpenViewDTO request =
        new EnvironmentIdeOpenViewDTO.Recover(
            BROWSER_SESSION.toString(),
            EVENT_NODE.toString(),
            newConnection.toString(),
            newClaim.toString(),
            "5",
            CLAIM.toString(),
            EVENT_NODE.toString(),
            CONNECTION.toString(),
            DAEMON_INSTANCE,
            "7");

    EnvironmentIdeViewDTO dto = openView(VIEW.toString(), request, PRINCIPAL);

    assertEquals(List.of(IdeAction.LIST_VIEWS), actions());
    assertEquals(1, browserUse.admissions.size());
    assertTrue(dto.isRequiresResume());
    assertEquals(CONNECTION.toString(), dto.getConnectionId());
    assertNull(dto.getEntryUrl());
    assertNull(dto.getEntryExpiresAt());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void reconcileOpenAcceptsAZeroRootReplyWithoutDirectory() {
    transport.failNext.set(IdeAction.OPEN_VIEW);
    transport.replies.add(snapshot(5L, zeroRootSummary(7L, CLAIM)));

    EnvironmentIdeViewDTO dto = openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    assertNull(dto.getDirectory());
    assertEquals("/daemon/ws", dto.getWorkspacePath());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.LIST_VIEWS), actions());
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  /** workspacePath 与 epoch 是绑定必备事实：零根只能用空目录表示，不能用缺失 workspace 表示。 */
  @Test
  void openRejectsSnapshotWithoutWorkspacePath() {
    transport.replies.add(
        snapshot(5L, summary(7L, CLAIM).toBuilder().clearWorkspacePath().build()));

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("IDE_PROTOCOL_ERROR", error.reason());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void changeDirectoryStillRequiresADirectory() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL));

    assertEquals("validation", error.code().code());
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void resumeRequiresCanonicalExpectedInstanceAndReadyInstanceMustMatchBeforeAdmission() {
    EnvironmentIdeOpenViewDTO missingInstance = resumeRequest(null, "7");
    DomainException missing =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), missingInstance, PRINCIPAL));
    assertEquals("validation", missing.code().code());
    assertTrue(browserUse.admissions.isEmpty());
    assertTrue(transport.commands.isEmpty());

    EnvironmentIdeOpenViewDTO replacedInstance = resumeRequest(REPLACEMENT_INSTANCE, "7");
    DomainException replaced =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), replacedInstance, PRINCIPAL));
    assertEquals("VIEW_GONE", replaced.reason());
    assertTrue(browserUse.admissions.isEmpty());
    assertTrue(transport.commands.isEmpty());
  }

  @Test
  void invalidExpectedDaemonInstanceIdIsValidationBeforeAdmissionOrCommand() {
    EnvironmentIdeOpenViewDTO resume = resumeRequest("daemon-instance", "7");

    DomainException error =
        assertThrows(DomainException.class, () -> openView(VIEW.toString(), resume, PRINCIPAL));

    assertEquals("validation", error.code().code());
    assertTrue(browserUse.admissions.isEmpty());
    assertTrue(transport.commands.isEmpty());
  }

  @Test
  void invalidExpectedDaemonInstanceIdForBoundCommandsIsValidationBeforeCommand() {
    String invalid = "daemon-instance";
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    int before = transport.commands.size();

    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(invalid);
    change.setDirectory("/next");
    assertEquals(
        "validation",
        assertThrows(
                DomainException.class,
                () -> service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL))
            .code()
            .code());

    EnvironmentIdeCloseViewDTO close = closeRequest(false);
    close.setExpectedDaemonInstanceId(invalid);
    assertEquals(
        "validation",
        assertThrows(
                DomainException.class,
                () -> service.closeView(ENV, VIEW.toString(), close, PRINCIPAL))
            .code()
            .code());

    EnvironmentIdeViewBindingDTO focus = binding(7L);
    focus.setExpectedDaemonInstanceId(invalid);
    assertEquals(
        "validation",
        assertThrows(
                DomainException.class,
                () -> service.focusTerminal(ENV, VIEW.toString(), focus, PRINCIPAL))
            .code()
            .code());

    EnvironmentIdeViewBindingDTO apply = binding(7L);
    apply.setExpectedDaemonInstanceId(invalid);
    assertEquals(
        "validation",
        assertThrows(
                DomainException.class,
                () -> service.collapseMobile(ENV, VIEW.toString(), apply, PRINCIPAL))
            .code()
            .code());

    assertEquals(before, transport.commands.size());
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void unknownOpenOutcomeReconcilesWithPureReadAndDoesNotReplayOpen() {
    transport.failNext.set(IdeAction.OPEN_VIEW);
    transport.replies.add(openSnapshot(5L, 7L));

    EnvironmentIdeViewDTO dto = openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    assertEquals(7L, dto.getBindingEpoch());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.LIST_VIEWS), actions());
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void unavailableReadDuringReconciliationKeepsOutcomeUnknown() {
    transport.failNext.set(IdeAction.OPEN_VIEW);
    transport.replies.add(
        IdeResult.newBuilder().setOk(false).setCode("UNAVAILABLE").setMessage("not ready").build());

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("IDE_OUTCOME_UNKNOWN", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.LIST_VIEWS), actions());
  }

  @Test
  void reconciliationPreservesStaleBindingInsteadOfTurningItIntoViewGone() {
    transport.failNext.set(IdeAction.OPEN_VIEW);
    UUID differentClaim = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
    transport.replies.add(snapshot(5L, summary(7L, differentClaim)));

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void staleEpochAndAbsentViewKeepDistinctReasons() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    EnvironmentIdeViewBindingDTO wrongEpoch = binding(8L);
    DomainException stale =
        assertThrows(
            DomainException.class,
            () -> service.focusTerminal(ENV, VIEW.toString(), wrongEpoch, PRINCIPAL));
    assertEquals("STALE_BINDING", stale.reason());

    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    change.setDirectory("/next");
    transport.replies.add(snapshot(7L));
    DomainException gone =
        assertThrows(
            DomainException.class,
            () -> service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL));
    assertEquals("VIEW_GONE", gone.reason());
  }

  @Test
  void lowerRevisionReceiptCannotRemoveNewBinding() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    // Daemon 迟到的低 revision 快照仍然没有该 view：接受结果必须保持当前高 revision 绑定。
    transport.replies.add(snapshot(4L));
    assertEquals(1, service.listManagedWindows(ENV, USER_ID).size());

    IdeViewSnapshotStore.Snapshot current = snapshot();
    assertEquals(5L, current.revision());
    assertEquals(7L, current.find(VIEW).orElseThrow().bindingEpoch());
  }

  @Test
  void changeDirectoryUsesReplySnapshotAndDeleteDoesNotReadBack() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    change.setDirectory("/next");
    transport.replies.add(snapshot(6L, summary(7L, CLAIM, "/daemon/next")));

    EnvironmentIdeViewDTO changed =
        service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL);

    assertEquals("/daemon/next", changed.getDirectory());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.CHANGE_DIRECTORY), actions());
  }

  @Test
  void openAttachmentRejectsSessionOutsideCurrentChatSpacePlacement() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    when(chatSpaceAccess.visiblePlacement(USER_ID, ItemKind.SESSION, ATTACHMENT_SESSION_ID))
        .thenReturn(Optional.empty());

    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString(),
                PRINCIPAL,
                binding(7L)));

    verifyNoInteractions(sessionBlobRefManager);
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void openAttachmentSendsBoundTextWithResourceIdentity() {
    prepareAttachment("hello attachment".getBytes(StandardCharsets.UTF_8), "text/plain");

    service.openAttachment(
        ENV,
        VIEW.toString(),
        ATTACHMENT_SESSION_ID.toString(),
        ATTACHMENT_ID.toString(),
        PRINCIPAL,
        binding(7L));

    IdeCommand command =
        transport.commands.stream()
            .filter(candidate -> candidate.getAction() == IdeAction.OPEN_ATTACHMENT)
            .findFirst()
            .orElseThrow();
    assertEquals(IdeAction.OPEN_ATTACHMENT, command.getAction());
    assertEquals(ATTACHMENT_ID.toString(), command.getAttachmentId());
    assertEquals("hello attachment", command.getAttachmentText());
    assertFalse(command.hasDirectory());
    assertFalse(command.hasDiscard());
    verify(chatSpaceAccess, times(2))
        .visiblePlacement(USER_ID, ItemKind.SESSION, ATTACHMENT_SESSION_ID);
  }

  @Test
  void openAttachmentRechecksMembershipAfterReadingBeforeCommandDelivery() {
    prepareAttachment("hello attachment".getBytes(StandardCharsets.UTF_8), "text/plain");
    AtomicInteger authorizationChecks = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (authorizationChecks.incrementAndGet() == 2) {
                return Optional.empty();
              }
              return Optional.of(new Placement(UUID.randomUUID(), ENV.value(), null));
            })
        .when(chatSpaceAccess)
        .visiblePlacement(USER_ID, ItemKind.SESSION, ATTACHMENT_SESSION_ID);

    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString(),
                PRINCIPAL,
                binding(7L)));

    assertEquals(2, authorizationChecks.get());
    assertFalse(actions().contains(IdeAction.OPEN_ATTACHMENT));
  }

  @Test
  void openAttachmentRejectsBlobThatBecomesInactiveAfterReading() {
    prepareAttachment("hello attachment".getBytes(StandardCharsets.UTF_8), "text/plain");
    StorageBlob active = new StorageBlob();
    active.setId(ATTACHMENT_ID);
    active.setMediaType("text/plain");
    active.setRefCount(1);
    StorageBlob inactive = new StorageBlob();
    inactive.setId(ATTACHMENT_ID);
    inactive.setMediaType("text/plain");
    inactive.setRefCount(0);
    when(blobRepository.getById(ATTACHMENT_ID)).thenReturn(active, inactive);

    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString(),
                PRINCIPAL,
                binding(7L)));

    verify(chatSpaceAccess, times(2))
        .visiblePlacement(USER_ID, ItemKind.SESSION, ATTACHMENT_SESSION_ID);
    verify(blobContentService).withBlobStream(eq(ATTACHMENT_ID), any(), any());
    assertFalse(actions().contains(IdeAction.OPEN_ATTACHMENT));
  }

  @Test
  void openAttachmentRejectsOversizeBeforeCommandDelivery() {
    prepareAttachment(new byte[64 * 1024 + 1], "text/plain");

    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString(),
                PRINCIPAL,
                binding(7L)));

    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void openAttachmentRequiresOwnedSessionAndSessionResourceReference() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    when(chatSpaceAccess.visiblePlacement(USER_ID, ItemKind.SESSION, ATTACHMENT_SESSION_ID))
        .thenReturn(Optional.empty());

    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString(),
                PRINCIPAL,
                binding(7L)));

    verify(sessionBlobRefManager, never()).contains(ATTACHMENT_SESSION_ID, ATTACHMENT_ID);
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void openAttachmentRejectsUnsupportedMediaBeforeContentRead() {
    prepareAttachment(new byte[] {'x'}, "application/octet-stream");

    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString(),
                PRINCIPAL,
                binding(7L)));

    verifyNoInteractions(blobContentService);
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void openAttachmentRejectsInvalidUtf8BeforeCommandDelivery() {
    prepareAttachment(new byte[] {(byte) 0xc3, (byte) 0x28}, "text/plain");

    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString(),
                PRINCIPAL,
                binding(7L)));

    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void openAttachmentRejectsNonCanonicalResourceBeforeAnyLookup() {
    assertThrows(
        DomainException.class,
        () ->
            service.openAttachment(
                ENV,
                VIEW.toString(),
                ATTACHMENT_SESSION_ID.toString(),
                ATTACHMENT_ID.toString().toUpperCase(),
                PRINCIPAL,
                binding(7L)));

    assertTrue(transport.commands.isEmpty());
  }

  @Test
  void boundCommandsCarryBrowserSessionAndEpochAndCloseRevokesTicket() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeViewBindingDTO binding = binding(7L);
    transport.replies.add(snapshot(6L, summary(7L, CLAIM)));
    service.focusTerminal(ENV, VIEW.toString(), binding, PRINCIPAL);

    IdeCommand focus = transport.commands.get(1);
    assertEquals(IdeAction.FOCUS_TERMINAL, focus.getAction());
    assertEquals(BROWSER_SESSION.toString(), focus.getBrowserSessionId());
    assertEquals(7L, focus.getBindingEpoch());
    assertEquals(DAEMON_INSTANCE, focus.getExpectedDaemonInstanceId());

    EnvironmentIdeCloseViewDTO close = closeRequest(true);
    transport.replies.add(snapshot(7L));
    service.closeView(ENV, VIEW.toString(), close, PRINCIPAL);

    IdeCommand closed = transport.commands.get(2);
    assertEquals(IdeAction.CLOSE_VIEW, closed.getAction());
    assertEquals(BROWSER_SESSION.toString(), closed.getBrowserSessionId());
    assertEquals(7L, closed.getBindingEpoch());
    assertEquals(DAEMON_INSTANCE, closed.getExpectedDaemonInstanceId());
    verify(ideDataGrants).revokeView(new DaemonConnectionIdentity(ENV, DAEMON_INSTANCE), VIEW, 7L);
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void listManagedWindowsRevokesReplacedEpochTicket() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));
    transport.replies.add(snapshot(6L, summary(8L, CLAIM)));

    assertTrue(service.listManagedWindows(ENV, USER_ID).isEmpty());
    assertEquals(8L, snapshot().find(VIEW).orElseThrow().bindingEpoch());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void changeDirectoryRejectsOldEpochAfterResume() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    transport.replies.add(snapshot(6L, summary(8L, CLAIM)));

    service.listManagedWindows(ENV, USER_ID);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.focusTerminal(ENV, VIEW.toString(), binding(7L), PRINCIPAL));
    assertEquals("STALE_BINDING", error.reason());
    assertEquals(IdeAction.LIST_VIEWS, transport.commands.getLast().getAction());
  }

  @Test
  void daemonGenerationReplacementInvalidatesCachedBindings() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    transport.replaceCurrent(new DaemonConnectionIdentity(ENV, REPLACEMENT_INSTANCE));

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.focusTerminal(ENV, VIEW.toString(), binding(7L), PRINCIPAL));

    assertEquals("VIEW_GONE", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
  }

  @Test
  void lateSnapshotFromReplacedInstanceIsRejectedWithoutReplacingCurrentCache() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    DaemonConnectionIdentity replacement = new DaemonConnectionIdentity(ENV, REPLACEMENT_INSTANCE);
    transport.replaceCurrent(replacement);
    transport.replyAs(new DaemonConnectionIdentity(ENV, DAEMON_INSTANCE));
    transport.replies.add(snapshot(6L, summary(7L, CLAIM)));

    DomainException error =
        assertThrows(DomainException.class, () -> service.listManagedWindows(ENV, USER_ID));

    assertEquals("STALE_BINDING", error.reason());
    assertTrue(snapshotIfPresent().isEmpty());
  }

  @Test
  void changeDirectoryRejectsReplyWhenBindingEpochChangedBeforeCacheWrite() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    change.setDirectory("/next");
    transport.replies.add(snapshot(6L, summary(8L, CLAIM, "/daemon/next")));

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    IdeViewSnapshotStore.Snapshot current = snapshot();
    assertEquals(5L, current.revision());
    assertEquals(7L, current.find(VIEW).orElseThrow().bindingEpoch());
  }

  @Test
  void openOutcomeUnknownAndReconciliationTimeoutRemainsUnknownWithoutReplay() {
    transport.failNext.set(IdeAction.OPEN_VIEW);
    transport.failHook = () -> transport.failNext.set(IdeAction.LIST_VIEWS);

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("IDE_OUTCOME_UNKNOWN", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.LIST_VIEWS), actions());
    assertEquals(2, transport.abandoned.get());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void terminalOutcomeUnknownIsNotReplayed() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    transport.failNext.set(IdeAction.FOCUS_TERMINAL);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.focusTerminal(ENV, VIEW.toString(), binding(7L), PRINCIPAL));

    assertEquals("IDE_OUTCOME_UNKNOWN", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.FOCUS_TERMINAL), actions());
  }

  /** 普通关闭等待用户确认，期间不得被命令 timeout 打断；只有显式 discard 才走有界等待。 */
  @Test
  void normalCloseWaitsForReplyWhileOtherCommandsRemainBounded() throws Exception {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);

    transport.failNext.set(IdeAction.FOCUS_TERMINAL);
    assertThrows(
        DomainException.class,
        () -> service.focusTerminal(ENV, VIEW.toString(), binding(7L), PRINCIPAL));

    transport.failNext.set(IdeAction.CLOSE_VIEW);
    assertThrows(
        DomainException.class,
        () -> service.closeView(ENV, VIEW.toString(), closeRequest(true), PRINCIPAL));

    CountDownLatch started = new CountDownLatch(1);
    CompletableFuture<IdeResult> pendingReply = transport.pending(started);
    CompletableFuture<Void> waiting =
        CompletableFuture.runAsync(
            () -> service.closeView(ENV, VIEW.toString(), closeRequest(false), PRINCIPAL));
    try {
      assertTrue(started.await(2, TimeUnit.SECONDS));
      assertThrows(TimeoutException.class, () -> waiting.get(500, TimeUnit.MILLISECONDS));
      assertEquals(2, transport.abandoned.get());
      pendingReply.complete(snapshot(6L));
      waiting.get(2, TimeUnit.SECONDS);
      assertEquals(2, transport.abandoned.get());
    } finally {
      pendingReply.completeExceptionally(new IllegalStateException("test cleanup"));
    }
  }

  /** 无限等待仍可中断，并且必须撤销在途命令；中断属于结果未知而不是未发送。 */
  @Test
  void interruptingNormalCloseAbandonsPendingCommandWithOutcomeUnknown() throws Exception {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    CountDownLatch started = new CountDownLatch(1);
    CompletableFuture<IdeResult> pendingReply = transport.pending(started);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<Boolean> interrupted = new AtomicReference<>(false);
    Thread worker =
        new Thread(
            () -> {
              try {
                service.closeView(ENV, VIEW.toString(), closeRequest(false), PRINCIPAL);
              } catch (RuntimeException error) {
                failure.set(error);
                interrupted.set(Thread.currentThread().isInterrupted());
              }
            });
    worker.start();
    try {
      assertTrue(started.await(2, TimeUnit.SECONDS));
      worker.interrupt();
      worker.join(2000);
      assertFalse(worker.isAlive());
      assertTrue(
          failure.get() instanceof DomainException error
              && "IDE_OUTCOME_UNKNOWN".equals(error.reason()));
      assertTrue(interrupted.get());
      assertEquals(1, transport.abandoned.get());
    } finally {
      worker.interrupt();
      pendingReply.completeExceptionally(new IllegalStateException("test cleanup"));
    }
  }

  @Test
  void cancelledCloseKeepsBindingAndReason() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeCloseViewDTO close = closeRequest(false);
    transport.replies.add(
        IdeResult.newBuilder().setOk(false).setCode("CANCELLED").setMessage("cancelled").build());

    DomainException error =
        assertThrows(
            DomainException.class, () -> service.closeView(ENV, VIEW.toString(), close, PRINCIPAL));

    assertEquals("IDE_CLOSE_CANCELLED", error.reason());
    assertEquals("validation", error.code().code());
    assertTrue(snapshot().find(VIEW).isPresent());
    assertEquals(
        1,
        IdeBootstrapTicketTestAccess.pendingCount(tickets),
        "a cancelled close keeps the current entry ticket");
  }

  /** 目录切换被用户取消：只映射为可重试的 validation，绑定、入口票据与租约来源快照都不变，同一 epoch 仍可重试。 */
  @Test
  void cancelledChangeDirectoryKeepsBindingTicketsAndLeaseSnapshot() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    change.setDirectory("/next");
    transport.replies.add(
        IdeResult.newBuilder()
            .setOk(false)
            .setCode("CANCELLED")
            .setMessage("save cancelled")
            .build());

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL));

    assertEquals("IDE_CLOSE_CANCELLED", error.reason());
    assertEquals("validation", error.code().code());
    assertEquals("/daemon/dir", snapshot().find(VIEW).orElseThrow().directory());
    assertEquals(
        1,
        IdeBootstrapTicketTestAccess.pendingCount(tickets),
        "a cancelled change keeps the current entry ticket");

    // 续租读取的权威快照仍包含同一 epoch 的 OPEN 视图，旧目录没有被取消结果修改。
    transport.replies.add(snapshot(5L, summary(7L, CLAIM, "/daemon/dir")));
    service.listManagedWindows(ENV, USER_ID);
    assertEquals(7L, snapshot().find(VIEW).orElseThrow().bindingEpoch());
    assertEquals("/daemon/dir", snapshot().find(VIEW).orElseThrow().directory());

    // 同 epoch 的重试仍被授权，而不是退化为 STALE_BINDING/VIEW_GONE。
    transport.replies.add(snapshot(6L, summary(7L, CLAIM, "/daemon/next")));
    EnvironmentIdeViewDTO retried =
        service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL);
    assertEquals("/daemon/next", retried.getDirectory());
  }

  @Test
  void daemonNotReadyBeforeSendIsDistinctFromOutcomeUnknown() {
    transport.ready = false;

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("DAEMON_NOT_READY", error.reason());
    assertTrue(transport.commands.isEmpty());
  }

  @Test
  void openViewFailsClosedWhenAdmissionRejectsTheIntent() {
    browserUse.admissionFailure = DomainException.conflict("STALE_BINDING", "intent is stale");

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    assertTrue(transport.commands.isEmpty());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
    assertEquals(1, browserUse.admissions.size());
  }

  @Test
  void missingIntentDoesNotDeleteExistingViewOrDispatchWriteCommand() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    int before = transport.commands.size();
    assertTrue(snapshot().find(VIEW).isPresent());
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));

    browserUse.matched = false;
    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.closeView(ENV, VIEW.toString(), closeRequest(false), PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    assertEquals(before, transport.commands.size());
    assertTrue(snapshot().find(VIEW).isPresent());
    assertEquals(1, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void lateOpenReplyFromReplacedInstanceIsNotStoredOrTicketIssued() {
    transport.replies.add(openSnapshot(5L, 7L));
    transport.replyAs(new DaemonConnectionIdentity(ENV, OLD_INSTANCE));

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
    assertTrue(snapshotIfPresent().isEmpty());
  }

  @Test
  void reconcileOpenAfterInstanceReplacementReturnsViewGone() {
    transport.failNext.set(IdeAction.OPEN_VIEW);
    transport.failHook =
        () -> transport.replaceCurrent(new DaemonConnectionIdentity(ENV, NEW_INSTANCE));

    DomainException error =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));

    assertEquals("VIEW_GONE", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW), actions());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void closeViewGoneRevokesExactBindingTicket() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    transport.replies.add(
        IdeResult.newBuilder().setOk(false).setCode("VIEW_GONE").setMessage("gone").build());

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.closeView(ENV, VIEW.toString(), closeRequest(false), PRINCIPAL));

    assertEquals("VIEW_GONE", error.reason());
    verify(ideDataGrants).revokeView(new DaemonConnectionIdentity(ENV, DAEMON_INSTANCE), VIEW, 7L);
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
  }

  @Test
  void changeDirectoryUnknownOutcomeIsNotReplayedOrAccepted() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    change.setDirectory("/next");
    transport.failNext.set(IdeAction.CHANGE_DIRECTORY);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL));

    assertEquals("IDE_OUTCOME_UNKNOWN", error.reason());
    assertEquals(List.of(IdeAction.OPEN_VIEW, IdeAction.CHANGE_DIRECTORY), actions());
    assertEquals("/daemon/dir", snapshot().find(VIEW).orElseThrow().directory());
  }

  @Test
  void changeDirectoryRejectsDifferentBindingBeforeCacheWrite() {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    EnvironmentIdeChangeDirectoryDTO change = new EnvironmentIdeChangeDirectoryDTO();
    change.setBrowserSessionId(BROWSER_SESSION.toString());
    change.setBindingEpoch(7L);
    change.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    change.setDirectory("/next");
    UUID otherClaim = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
    transport.replies.add(snapshot(6L, summary(7L, otherClaim, "/daemon/evil")));

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.changeDirectory(ENV, VIEW.toString(), change, PRINCIPAL));

    assertEquals("STALE_BINDING", error.reason());
    IdeViewSnapshotStore.Snapshot current = snapshot();
    assertEquals(5L, current.revision());
    assertEquals(CLAIM, current.find(VIEW).orElseThrow().claimId());
  }

  /** 迟到的空快照通知不能撤销新 revision 或新实例的票据或用户归属。 */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void lateCleanupCannotDeleteNewerTicketOrOwnership(boolean replaceGeneration) throws Exception {
    BlockingTicketService blockingTickets = new BlockingTicketService();
    service =
        new IdeViewService(
            transport,
            blockingTickets,
            browserUse,
            snapshots,
            Duration.ofMillis(150),
            chatSpaceAccess,
            sessionBlobAccess,
            blobContentService,
            ideDataGrants);
    DaemonConnectionIdentity identity = new DaemonConnectionIdentity(ENV, DAEMON_INSTANCE);

    transport.replies.add(snapshot(1L, summary(1L, CLAIM)));
    service.listManagedWindows(ENV, USER_ID);

    blockingTickets.blockEpoch = 1L;
    transport.replies.add(snapshot(2L));
    CompletableFuture<List<EnvironmentIdeManagedWindowDTO>> lateRev2 =
        CompletableFuture.supplyAsync(() -> service.listManagedWindows(ENV, USER_ID));
    DaemonConnectionIdentity current =
        replaceGeneration ? new DaemonConnectionIdentity(ENV, REPLACEMENT_INSTANCE) : identity;
    String newTicket;
    try {
      assertTrue(
          blockingTickets.blocked.await(2, TimeUnit.SECONDS), "Rev2 cleanup must be in flight");
      transport.replaceCurrent(current);
      transport.replies.add(openSnapshot(3L, 3L));
      EnvironmentIdeOpenViewDTO create = createRequest(null);
      openView(VIEW.toString(), create, PRINCIPAL);
      newTicket =
          blockingTickets.issue(
              current,
              VIEW.toString(),
              3L,
              "/daemon/ws",
              USER_ID,
              null,
              new StudioSessionDigest("a".repeat(64)),
              "https://studio.example.com",
              "https://ide.example.com");
    } finally {
      blockingTickets.release.countDown();
    }

    if (replaceGeneration) {
      var error = assertThrows(ExecutionException.class, () -> lateRev2.get(2, TimeUnit.SECONDS));
      assertEquals(
          "STALE_BINDING", assertInstanceOf(DomainException.class, error.getCause()).reason());
    } else {
      lateRev2.get(2, TimeUnit.SECONDS);
    }
    assertTrue(blockingTickets.consume(newTicket).isPresent());
    assertEquals(USER_ID, service.boundUser(current, VIEW, 3L));
    if (replaceGeneration) {
      assertNull(service.boundUser(identity, VIEW, 1L));
    }
  }

  /** 清单只信当前 epoch 的已知归属，不为陌生窗口查询事件节点或签发票据。 */
  @Test
  void inventoryUsesOnlyEstablishedAccountBindingsForTheSnapshotEpoch() {
    UUID unknownViewId = UUID.fromString("88888888-8888-4888-8888-888888888888");
    UUID otherUser = UUID.fromString("99999999-9999-4999-8999-999999999999");
    IdeViewSummary opened = summary(7L, CLAIM);
    IdeViewSummary unknown =
        opened.toBuilder().setViewId(unknownViewId.toString()).setBindingEpoch(8L).build();
    transport.replies.add(snapshot(9L, opened, unknown));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    int ticketCount = IdeBootstrapTicketTestAccess.pendingCount(tickets);
    IdeViewSummary deferred =
        opened.toBuilder().setDirectory("C:\\private\\project\\").setReleaseDeferred(true).build();
    transport.replies.add(snapshot(10L, deferred, unknown));
    assertEquals(
        List.of(
            new EnvironmentIdeManagedWindowDTO(
                VIEW.toString(), "project", EnvironmentIdeViewState.OPEN, true)),
        service.listManagedWindows(ENV, USER_ID));
    transport.replies.add(snapshot(10L, deferred, unknown));
    assertTrue(service.listManagedWindows(ENV, otherUser).isEmpty());
    assertEquals(ticketCount, IdeBootstrapTicketTestAccess.pendingCount(tickets));
    IdeViewSummary replacement =
        unknown.toBuilder().setViewId(VIEW.toString()).setBindingEpoch(11L).build();
    transport.replies.add(snapshot(12L, replacement, unknown));
    assertTrue(service.listManagedWindows(ENV, USER_ID).isEmpty());
    assertEquals(
        List.of(
            IdeAction.OPEN_VIEW, IdeAction.LIST_VIEWS, IdeAction.LIST_VIEWS, IdeAction.LIST_VIEWS),
        actions());
    assertEquals(1, browserUse.admissions.size());
    assertTrue(browserUse.queries.isEmpty());
    assertEquals(0, browserUse.ownerLookups.get());
  }

  /** 切主后只能从原认证连接恢复归属；未创建和已关闭的视图不保留归属。 */
  @Test
  void failoverRecoversAuthenticatedOwnerAndEvictsClosedOrFailedBindings() {
    StudioPrincipal otherPrincipal =
        new StudioPrincipal(
            UUID.fromString("99999999-9999-4999-8999-999999999999"), "other", StudioRole.USER);

    // 1. 创建被 Daemon 拒绝（如容量满且未出现在快照中）时，临时预留的 userBinding 必须被清理。
    transport.replies.add(
        IdeResult.newBuilder()
            .setOk(false)
            .setCode("IDE_CAPACITY_EXCEEDED")
            .setMessage("full")
            .build());
    DomainException rejectedCreate =
        assertThrows(
            DomainException.class, () -> openView(VIEW.toString(), createRequest(null), PRINCIPAL));
    assertEquals("IDE_CAPACITY_EXCEEDED", rejectedCreate.reason());
    assertEquals(0, service.trackedUserBindingCount());

    // 切主后本地没有归属，事件节点上的原连接仍认证为 PRINCIPAL。
    DaemonConnectionIdentity identity = new DaemonConnectionIdentity(ENV, DAEMON_INSTANCE);
    browserUse.authenticatedOwner = USER_ID;
    transport.replies.add(snapshot(5L, summary(7L, CLAIM)));
    DomainException foreignResume =
        assertThrows(
            DomainException.class,
            () -> openView(VIEW.toString(), resumeRequest(DAEMON_INSTANCE, "7"), otherPrincipal));
    assertEquals("RESOURCE_NOT_FOUND", foreignResume.reason());
    assertEquals(0, service.trackedUserBindingCount());

    // Only the matching authenticated user can confirm the binding after owner failover.
    transport.replies.add(snapshot(5L, summary(7L, CLAIM)));
    browserUse.admissionDecision = IdeOpenAdmission.Decision.REPLAY;
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    browserUse.admissionDecision = IdeOpenAdmission.Decision.FIRST;
    assertEquals(1, service.trackedUserBindingCount());
    assertEquals(USER_ID, service.boundUser(identity, VIEW, 7L));
    transport.replies.add(snapshot(5L, summary(7L, CLAIM)));
    List<EnvironmentIdeManagedWindowDTO> recoveredWindows =
        service.listManagedWindows(ENV, USER_ID);
    assertEquals(
        List.of(VIEW.toString()),
        recoveredWindows.stream().map(EnvironmentIdeManagedWindowDTO::viewId).toList());
    assertNull(snapshot().find(VIEW).orElseThrow().chatSpaceId());
    verify(chatSpaceAccess, times(5)).canUseEnv(USER_ID, ENV.value(), null);

    UUID newConnection = UUID.fromString("fedcba98-7654-4321-8765-abcdef012345");
    UUID newClaim = UUID.fromString("11223344-5566-4778-899a-bbccddeeff00");

    EnvironmentIdeOpenViewDTO ownerResume =
        resumeRequest(
            BROWSER_SESSION, EVENT_NODE, newConnection, newClaim, "4", DAEMON_INSTANCE, "7");
    IdeViewSummary resumedSummary =
        IdeViewSummary.newBuilder()
            .setViewId(VIEW.toString())
            .setBrowserSessionId(BROWSER_SESSION.toString())
            .setEventNodeId(EVENT_NODE.toString())
            .setConnectionId(newConnection.toString())
            .setClaimId(newClaim.toString())
            .setBindingEpoch(8L)
            .setDirectory("/daemon/dir")
            .setWorkspacePath("/daemon/ws")
            .setState(IdeViewState.OPEN)
            .build();
    transport.replies.add(snapshot(6L, resumedSummary));
    EnvironmentIdeViewDTO resumed = openView(VIEW.toString(), ownerResume, PRINCIPAL);
    assertEquals(8L, resumed.getBindingEpoch());
    assertEquals(1, service.trackedUserBindingCount());

    // 3. 关闭视图后快照不再包含该 view -> userBindings 自动清零。
    EnvironmentIdeCloseViewDTO close = closeRequest(true);
    close.setBindingEpoch(8L);
    transport.replies.add(snapshot(7L));
    service.closeView(ENV, VIEW.toString(), close, PRINCIPAL);
    assertEquals(0, service.trackedUserBindingCount());
  }

  /** 缺少原连接的认证证据，或核验失败时，同一 tab 也不能认领旧视图。 */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void existingViewWithoutVerifiableOwnerFailsClosed(boolean unavailable) {
    if (unavailable) {
      browserUse.ownerLookupFailure = DomainException.unavailable("IDE_UNAVAILABLE", "node down");
    }
    String reason = unavailable ? "IDE_UNAVAILABLE" : "RESOURCE_NOT_FOUND";
    transport.replies.add(openSnapshot(5L, 7L));
    UUID newConnection = UUID.randomUUID();

    EnvironmentIdeOpenViewDTO resume =
        resumeRequest(BROWSER_SESSION, EVENT_NODE, newConnection, CLAIM, "4", DAEMON_INSTANCE, "7");
    assertEquals(
        reason,
        assertThrows(DomainException.class, () -> openView(VIEW.toString(), resume, PRINCIPAL))
            .reason());
    assertEquals(
        reason,
        assertThrows(
                DomainException.class,
                () -> service.focusTerminal(ENV, VIEW.toString(), binding(7L), PRINCIPAL))
            .reason());
    assertEquals(0, service.trackedUserBindingCount());
    assertEquals(0, IdeBootstrapTicketTestAccess.pendingCount(tickets));
    assertEquals(List.of(IdeAction.LIST_VIEWS), actions());

    // 新建独立视图无需认领或删除旧视图。
    UUID freshViewId = UUID.randomUUID();
    EnvironmentIdeOpenViewDTO create = createRequest(null);
    IdeViewSummary fresh = summary(8L, CLAIM).toBuilder().setViewId(freshViewId.toString()).build();
    transport.replies.add(snapshot(6L, summary(7L, CLAIM), fresh));
    assertEquals(
        freshViewId.toString(), openView(freshViewId.toString(), create, PRINCIPAL).getViewId());
    DaemonConnectionIdentity identity = transport.connectionIdentity(ENV).orElseThrow();
    assertNull(service.boundUser(identity, VIEW, 7L));
    assertTrue(snapshot().find(VIEW).isPresent());
  }

  private EnvironmentIdeViewDTO openView(
      String viewId, EnvironmentIdeOpenViewDTO request, StudioPrincipal principal) {
    return service.openView(
        ENV,
        viewId,
        request,
        principal,
        new StudioSessionDigest("a".repeat(64)),
        "https://studio.example.com",
        "https://ide.example.com");
  }

  private void prepareAttachment(byte[] bytes, String mediaType) {
    transport.replies.add(openSnapshot(5L, 7L));
    openView(VIEW.toString(), createRequest(null), PRINCIPAL);
    when(sessionBlobRefManager.contains(ATTACHMENT_SESSION_ID, ATTACHMENT_ID)).thenReturn(true);
    StorageBlob blob = new StorageBlob();
    blob.setId(ATTACHMENT_ID);
    blob.setMediaType(mediaType);
    blob.setRefCount(1);
    when(blobRepository.getById(ATTACHMENT_ID)).thenReturn(blob);
    doAnswer(
            invocation -> {
              Function<InputStream, Object> reader = invocation.getArgument(2);
              return reader.apply(new ByteArrayInputStream(bytes));
            })
        .when(blobContentService)
        .withBlobStream(eq(ATTACHMENT_ID), any(), any());
    transport.replies.add(snapshot(6L, summary(7L, CLAIM)));
    transport.replies.add(snapshot(7L, summary(7L, CLAIM)));
  }

  private List<IdeAction> actions() {
    return transport.commands.stream().map(IdeCommand::getAction).toList();
  }

  private static EnvironmentIdeOpenViewDTO createRequest(String directory) {
    return new EnvironmentIdeOpenViewDTO.Create(
        BROWSER_SESSION.toString(),
        EVENT_NODE.toString(),
        CONNECTION.toString(),
        CLAIM.toString(),
        "4",
        directory);
  }

  private EnvironmentIdeOpenViewDTO resumeRequest(
      String expectedDaemonInstanceId, String expectedEpoch) {
    return resumeRequest(
        BROWSER_SESSION,
        EVENT_NODE,
        CONNECTION,
        CLAIM,
        "4",
        expectedDaemonInstanceId,
        expectedEpoch);
  }

  private static EnvironmentIdeOpenViewDTO recoverRequest(
      UUID connectionId, UUID claimId, String expectedDaemonInstanceId, String expectedEpoch) {
    return new EnvironmentIdeOpenViewDTO.Recover(
        BROWSER_SESSION.toString(),
        EVENT_NODE.toString(),
        connectionId.toString(),
        claimId.toString(),
        "6",
        CLAIM.toString(),
        EVENT_NODE.toString(),
        CONNECTION.toString(),
        expectedDaemonInstanceId,
        expectedEpoch);
  }

  private static EnvironmentIdeOpenViewDTO resumeRequest(
      UUID browserSessionId,
      UUID eventNodeId,
      UUID connectionId,
      UUID claimId,
      String intentRevision,
      String expectedDaemonInstanceId,
      String expectedEpoch) {
    return new EnvironmentIdeOpenViewDTO.Resume(
        browserSessionId.toString(),
        eventNodeId.toString(),
        connectionId.toString(),
        claimId.toString(),
        intentRevision,
        expectedDaemonInstanceId,
        expectedEpoch);
  }

  private static EnvironmentIdeViewBindingDTO binding(long epoch) {
    EnvironmentIdeViewBindingDTO binding = new EnvironmentIdeViewBindingDTO();
    binding.setBrowserSessionId(BROWSER_SESSION.toString());
    binding.setBindingEpoch(epoch);
    binding.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    return binding;
  }

  private static EnvironmentIdeCloseViewDTO closeRequest(boolean discard) {
    EnvironmentIdeCloseViewDTO close = new EnvironmentIdeCloseViewDTO();
    close.setBrowserSessionId(BROWSER_SESSION.toString());
    close.setBindingEpoch(7L);
    close.setExpectedDaemonInstanceId(DAEMON_INSTANCE);
    close.setDiscard(discard);
    return close;
  }

  private static IdeResult openSnapshot(long revision, long epoch) {
    return snapshot(revision, summary(epoch, CLAIM));
  }

  /** 测试按当前 READY 身份读取权威快照，避免为测试保留生产无用的入口。 */
  private IdeViewSnapshotStore.Snapshot snapshot() {
    return snapshotIfPresent()
        .orElseThrow(() -> new AssertionError("expected an accepted IDE snapshot"));
  }

  private Optional<IdeViewSnapshotStore.Snapshot> snapshotIfPresent() {
    return transport.connectionIdentity(ENV).flatMap(snapshots::snapshot);
  }

  private static IdeResult snapshot(long revision, IdeViewSummary... views) {
    return IdeResult.newBuilder()
        .setOk(true)
        .setRevision(revision)
        .addAllViews(List.of(views))
        .build();
  }

  private static IdeViewSummary summary(long epoch, UUID claimId) {
    return summary(epoch, claimId, "/daemon/dir");
  }

  /** 零根视图：Daemon 不返回 directory，workspacePath 仍是唯一受管根。 */
  private static IdeViewSummary zeroRootSummary(long epoch, UUID claimId) {
    return summary(epoch, claimId).toBuilder().clearDirectory().build();
  }

  private static IdeViewSummary summary(long epoch, UUID claimId, String directory) {
    return IdeViewSummary.newBuilder()
        .setViewId(VIEW.toString())
        .setBrowserSessionId(BROWSER_SESSION.toString())
        .setEventNodeId(EVENT_NODE.toString())
        .setConnectionId(CONNECTION.toString())
        .setClaimId(claimId.toString())
        .setBindingEpoch(epoch)
        .setDirectory(directory)
        .setWorkspacePath("/daemon/ws")
        .setState(IdeViewState.OPEN)
        .build();
  }

  private record IntentQuery(
      UUID eventNodeId,
      UUID connectionId,
      UUID browserSessionId,
      UUID viewId,
      UUID claimId,
      UUID userId) {}

  private final class FakeTransport extends IdeCommandTransport {

    private FakeTransport() {
      super(mock(EnvironmentDaemonServer.class));
    }

    private final List<IdeCommand> commands = new CopyOnWriteArrayList<>();
    private final Deque<IdeResult> replies = new ArrayDeque<>();
    private final AtomicReference<IdeAction> failNext = new AtomicReference<>();
    private final AtomicInteger abandoned = new AtomicInteger();
    private Runnable onOffer = () -> {};
    private volatile Runnable failHook;
    private volatile CompletableFuture<IdeResult> pendingReply;
    private volatile CountDownLatch pendingStarted;
    private volatile DaemonConnectionIdentity identity =
        new DaemonConnectionIdentity(ENV, DAEMON_INSTANCE);
    private volatile DaemonConnectionIdentity invocationIdentity;
    private volatile boolean ready = true;

    @Override
    public IdeRequest requestIde(EnvironmentId environmentId, IdeCommand command) {
      onOffer.run();
      commands.add(command);
      CompletableFuture<IdeResult> future;
      CompletableFuture<IdeResult> pending = pendingReply;
      if (pending != null) {
        pendingReply = null;
        future = pending;
        CountDownLatch started = pendingStarted;
        if (started != null) {
          started.countDown();
        }
      } else {
        future = new CompletableFuture<>();
        IdeAction failAction = failNext.get();
        if (failAction == command.getAction() && failNext.compareAndSet(failAction, null)) {
          // 让该命令超时，模拟结果未知。
          Runnable hook = failHook;
          if (hook != null) {
            hook.run();
          }
        } else {
          synchronized (replies) {
            future.complete(replyWithCommandScope(replies.removeFirst(), command));
          }
        }
      }
      DaemonConnectionIdentity bound = invocationIdentity == null ? identity : invocationIdentity;
      return new IdeRequest(bound, UUID.randomUUID(), future);
    }

    private IdeResult replyWithCommandScope(IdeResult reply, IdeCommand command) {
      if (!reply.getOk() || reply.getViewsCount() == 0) {
        return reply;
      }
      IdeViewSnapshotStore.Snapshot previous = snapshots.snapshot(identity).orElse(null);
      IdeResult.Builder scoped = reply.toBuilder().clearViews();
      for (IdeViewSummary summary : reply.getViewsList()) {
        IdeViewSummary.Builder view = summary.toBuilder();
        if (command.getAction() == IdeAction.OPEN_VIEW) {
          if (command.hasChatSpaceId()) {
            view.setChatSpaceId(command.getChatSpaceId());
          } else {
            view.clearChatSpaceId();
          }
        } else if (previous != null) {
          UUID viewId = UUID.fromString(summary.getViewId());
          IdeViewSnapshotStore.View old = previous.find(viewId).orElse(null);
          if (old != null && old.chatSpaceId() != null) {
            view.setChatSpaceId(old.chatSpaceId().toString());
          } else if (old != null) {
            view.clearChatSpaceId();
          }
        }
        scoped.addViews(view);
      }
      return scoped.build();
    }

    private void replaceCurrent(DaemonConnectionIdentity replacement) {
      identity = replacement;
    }

    private void replyAs(DaemonConnectionIdentity replyIdentity) {
      invocationIdentity = replyIdentity;
    }

    private CompletableFuture<IdeResult> pending(CountDownLatch started) {
      CompletableFuture<IdeResult> future = new CompletableFuture<>();
      pendingReply = future;
      pendingStarted = started;
      return future;
    }

    @Override
    public Optional<DaemonConnectionIdentity> connectionIdentity(EnvironmentId environmentId) {
      return ready ? Optional.of(identity) : Optional.empty();
    }

    @Override
    public void abandonIde(UUID invocationId) {
      abandoned.incrementAndGet();
    }
  }

  private static final class FakeBrowserUse extends IdeBrowserUseAccess {

    private FakeBrowserUse() {
      super(mock(IdeBrowserUseClient.class));
    }

    private final List<IntentQuery> queries = new CopyOnWriteArrayList<>();
    private final List<IdeOpenAdmission.Request> admissions = new CopyOnWriteArrayList<>();
    private volatile boolean matched = true;
    private volatile IdeOpenAdmission.Decision admissionDecision = IdeOpenAdmission.Decision.FIRST;
    private RuntimeException admissionFailure;
    private Runnable onAdmission = () -> {};
    private volatile UUID authenticatedOwner;
    private RuntimeException ownerLookupFailure;
    private final AtomicInteger ownerLookups = new AtomicInteger();

    @Override
    public IdeOpenAdmission.Result admit(IdeOpenAdmission.Request request) {
      admissions.add(request);
      if (admissionFailure != null) {
        throw admissionFailure;
      }
      onAdmission.run();
      return new IdeOpenAdmission.Result(
          admissionDecision, request.candidateDaemonInstanceId(), "A".repeat(43));
    }

    @Override
    public boolean findExactIntent(
        UUID eventNodeId,
        UUID connectionId,
        UUID browserSessionId,
        EnvironmentId environmentId,
        UUID viewId,
        UUID claimId,
        UUID userId) {
      queries.add(
          new IntentQuery(eventNodeId, connectionId, browserSessionId, viewId, claimId, userId));
      return matched;
    }

    @Override
    public Optional<Proofs> activeBoundProofs(
        UUID eventNodeId, UUID connectionId, UUID browserSessionId, UUID userId) {
      return Optional.empty();
    }

    @Override
    public Optional<Proofs> authenticatedBoundProofs(
        UUID eventNodeId, UUID connectionId, UUID browserSessionId) {
      ownerLookups.incrementAndGet();
      if (!EVENT_NODE.equals(eventNodeId)
          || !CONNECTION.equals(connectionId)
          || !BROWSER_SESSION.equals(browserSessionId)) {
        return Optional.empty();
      }
      if (ownerLookupFailure != null) {
        throw ownerLookupFailure;
      }
      UUID owner = authenticatedOwner;
      if (owner == null) {
        return Optional.empty();
      }
      return Optional.of(
          new Proofs(
              browserSessionId,
              owner,
              1L,
              "A".repeat(43),
              UUID.randomUUID(),
              List.of(new Proof(ENV, VIEW, browserSessionId, owner, 7L))));
    }
  }

  private static final class BlockingTicketService extends IdeBootstrapTicketService {

    private final CountDownLatch blocked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile long blockEpoch = -1;

    @Override
    public void revoke(DaemonConnectionIdentity identity, String viewId, long bindingEpoch) {
      if (bindingEpoch == blockEpoch) {
        blocked.countDown();
        try {
          if (!release.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("ticket cleanup was not released");
          }
        } catch (InterruptedException error) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("ticket cleanup was interrupted", error);
        }
      }
      super.revoke(identity, viewId, bindingEpoch);
    }
  }
}
