package fun.fengwk.kkstudio.ide.view;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.Snapshot;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.View;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** 意图：heartbeat 只提供 round，续租必须使用权威 Daemon 快照、精确事件连接证明和授权 scope 复核；查询失败、身份换代或无轮次都不能凭心跳本身续租。 */
@ExtendWith(OutputCaptureExtension.class)
class IdeLeaseCoordinatorTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW_1 = UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final UUID VIEW_2 = UUID.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa");
  private static final UUID DOCUMENT = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final UUID EVENT_NODE = UUID.fromString("bbbbbbbb-cccc-dddd-eeee-ffffffffffff");
  private static final UUID CONNECTION = UUID.fromString("12345678-1234-1234-1234-123456789abc");
  private static final UUID CLAIM = UUID.fromString("87654321-4321-4321-4321-cba987654321");
  private static final UUID USER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final UUID CHAT_SPACE_ID = UUID.fromString("99999999-9999-4999-8999-999999999999");
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");

  private FakeViews views;
  private FakeTransport transport;
  private FakeGateway gateway;
  private ChatSpaceAccess chatSpaceAccess;
  private RecordingNotificationBus notifications;
  private IdeLeaseCoordinator coordinator;

  @BeforeEach
  void setUp() {
    views = spy(new FakeViews());
    transport = new FakeTransport();
    gateway = new FakeGateway();
    chatSpaceAccess = mock(ChatSpaceAccess.class);
    when(chatSpaceAccess.canUseEnv(any(UUID.class), any(UUID.class), nullable(UUID.class)))
        .thenReturn(true);
    notifications = new RecordingNotificationBus();
    coordinator = coordinator(Runnable::run);
    coordinator.start();
  }

  @Test
  void renewsOnlyExactViewDocumentEpochProofs() {
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view(VIEW_1, 7L), view(VIEW_2, 8L)));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT,
            USER_ID,
            1L,
            List.of(
                proof(VIEW_1, DOCUMENT, 7L),
                proof(VIEW_2, DOCUMENT, 7L),
                proof(VIEW_1, UUID.fromString("cccccccc-dddd-eeee-ffff-000000000000"), 7L))));

    coordinator.onHeartbeat(ENV, IDENTITY, 42L);

    assertEquals(1, transport.leases.size());
    assertEquals(42L, transport.leases.getFirst().round());
    assertEquals(
        List.of(new DaemonIdeLease.Binding(VIEW_1, DOCUMENT, 7L)),
        transport.leases.getFirst().bindings());
    assertEquals(List.of(IDENTITY), transport.expectedIdentities);
    assertEquals(List.of(USER_ID), gateway.queryUsers);
  }

  /** 零根视图没有 directory，但租约只按 view/browserSession/epoch 匹配，续租不受影响。 */
  @Test
  void leasesZeroRootViewsWithoutDirectory() {
    View zeroRoot = view(VIEW_1, 7L);
    zeroRoot =
        new View(
            zeroRoot.viewId(),
            zeroRoot.browserSessionId(),
            zeroRoot.eventNodeId(),
            zeroRoot.connectionId(),
            zeroRoot.claimId(),
            zeroRoot.bindingEpoch(),
            null,
            zeroRoot.workspacePath(),
            zeroRoot.state(),
            zeroRoot.releaseDeferred(),
            zeroRoot.bindingReleased(),
            zeroRoot.chatSpaceId());
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(zeroRoot));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_1, DOCUMENT, 7L))));

    coordinator.onHeartbeat(ENV, IDENTITY, 44L);

    assertEquals(
        List.of(new DaemonIdeLease.Binding(VIEW_1, DOCUMENT, 7L)),
        transport.leases.getFirst().bindings());
  }

  @Test
  void failedEventNodeQueryDoesNotRenewThatGroupButDoesNotBlockOtherGroups() {
    UUID otherNode = UUID.fromString("dddddddd-eeee-ffff-0000-111111111111");
    View first = view(VIEW_1, 7L);
    View second =
        new View(
            VIEW_2,
            DOCUMENT,
            otherNode,
            CONNECTION,
            CLAIM,
            8L,
            "/dir",
            "/ws",
            IdeViewState.OPEN,
            false,
            false,
            CHAT_SPACE_ID);
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(first, second));
    gateway.failures.add(new Group(EVENT_NODE, CONNECTION, DOCUMENT));
    gateway.proofs.put(
        new Group(otherNode, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_2, DOCUMENT, 8L))));

    coordinator.onHeartbeat(ENV, IDENTITY, 43L);

    assertEquals(
        List.of(new DaemonIdeLease.Binding(VIEW_2, DOCUMENT, 8L)),
        transport.leases.getFirst().bindings());
  }

  @Test
  void replacedDaemonGenerationAbortsBeforeListViewOrLease() {
    transport.identity = new DaemonConnectionIdentity(ENV, "other-daemon");

    coordinator.onHeartbeat(ENV, IDENTITY, 44L);

    assertEquals(0, snapshotCalls());
    assertTrue(transport.leases.isEmpty());
  }

  /** 对账查询进行中发生换代的场景：查询返回后必须再次核对身份，旧轮次不得落入新连接。 */
  @Test
  void generationReplacedDuringProofQueryDoesNotSendLateLease() {
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view(VIEW_1, 7L)));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_1, DOCUMENT, 7L))));
    gateway.afterQuery =
        () -> transport.identity = new DaemonConnectionIdentity(ENV, "other-daemon");

    coordinator.onHeartbeat(ENV, IDENTITY, 44L);

    assertEquals(1, snapshotCalls());
    assertTrue(transport.leases.isEmpty());
    assertTrue(transport.expectedIdentities.isEmpty());
  }

  @Test
  void bindingChangedDuringRemoteProofIsNotConfirmedOrLeased() {
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view(VIEW_1, 7L)));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_1, DOCUMENT, 7L))));
    gateway.afterQuery = () -> views.currentBinding = false;

    coordinator.onHeartbeat(ENV, IDENTITY, 44L);

    assertEquals(List.of(), transport.leases.getFirst().bindings());
    assertTrue(views.revoked.isEmpty());
    assertTrue(views.recoveredUsers.isEmpty());
  }

  @Test
  void releasedBindingsAreNeitherProvedNorLeased() {
    when(views.leaseSnapshot(IDENTITY))
        .thenReturn(snapshot(view(VIEW_1, 7L, true), view(VIEW_2, 8L)));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT,
            USER_ID,
            1L,
            List.of(proof(VIEW_1, DOCUMENT, 7L), proof(VIEW_2, DOCUMENT, 8L))));

    coordinator.onHeartbeat(ENV, IDENTITY, 44L);

    assertEquals(
        List.of(new DaemonIdeLease.Binding(VIEW_2, DOCUMENT, 8L)),
        transport.leases.getFirst().bindings());
  }

  @Test
  void noHeartbeatRoundDoesNothing() {
    coordinator.onHeartbeat(ENV, IDENTITY, null);

    assertEquals(0, snapshotCalls());
    assertTrue(transport.leases.isEmpty());
  }

  /** 发送失败必须可观测且不能重放旧轮次。 */
  @Test
  void failedLeaseSendIsLoggedWithoutRetry(CapturedOutput output) {
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot());
    transport.failSend = true;

    coordinator.onHeartbeat(ENV, IDENTITY, 48L);

    assertEquals(1, transport.sendAttempts);
    assertTrue(transport.leases.isEmpty());
    assertTrue(output.getOut().contains("IDE lease send failed"));
    assertTrue(output.getOut().contains("48"));
  }

  @Test
  void concurrentHeartbeatIsCoalesced() {
    Deque<Runnable> pending = new ArrayDeque<>();
    coordinator = coordinator(pending::add);
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view(VIEW_1, 7L)));

    coordinator.onHeartbeat(ENV, IDENTITY, 45L);
    coordinator.onHeartbeat(ENV, IDENTITY, 46L);
    assertEquals(1, pending.size());

    pending.removeFirst().run();
    coordinator.onHeartbeat(ENV, IDENTITY, 47L);

    assertEquals(1, pending.size());
    assertEquals(1, snapshotCalls());
    pending.removeFirst().run();
    assertEquals(2, snapshotCalls());
  }

  /**
   * Unknown local ownership is recovered only from the authenticated physical connection and daemon
   * scope.
   */
  @Test
  void renewsWithSnapshotScopeAfterRecoveringAuthenticatedUserOnFailover() {
    views.boundUserOverride = null;
    views.useOverride = true;
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view(VIEW_1, 7L)));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_1, DOCUMENT, 7L))));

    coordinator.onHeartbeat(ENV, IDENTITY, 50L);

    assertEquals(1, transport.leases.size());
    assertEquals(
        List.of(new DaemonIdeLease.Binding(VIEW_1, DOCUMENT, 7L)),
        transport.leases.getFirst().bindings());
    assertEquals(USER_ID, views.recoveredUsers.get(VIEW_1));
    assertEquals(7L, views.recoveredEpochs.get(VIEW_1));
    verify(chatSpaceAccess).canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID);
  }

  @Test
  void explicitAuthorizationFailureRevokesExactViewAndOmitsItsLease() {
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view(VIEW_1, 7L)));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_1, DOCUMENT, 7L))));
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(false);

    coordinator.onHeartbeat(ENV, IDENTITY, 51L);

    assertEquals(List.of(), transport.leases.getFirst().bindings());
    assertEquals(List.of(view(VIEW_1, 7L)), views.revoked);
  }

  @Test
  void accessNotificationPullsFreshSnapshotAndDoesNotRevokeWithoutExactProof() {
    views.boundUserOverride = null;
    views.useOverride = true;
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view(VIEW_1, 7L)));

    notifications.message("chat_space_access", "ignored-actor");

    assertEquals(1, snapshotCalls());
    assertTrue(views.revoked.isEmpty());
    verify(chatSpaceAccess, never())
        .canUseEnv(any(UUID.class), any(UUID.class), nullable(UUID.class));
  }

  @Test
  void accessNotificationsAndResyncPullFreshSnapshotAndReviewBindings() {
    View view = view(VIEW_1, 7L);
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_1, DOCUMENT, 7L))));
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(false);

    notifications.message("chat_space_access", "ignored-actor");
    notifications.resync("chat_space_access");

    assertEquals(2, snapshotCalls());
    assertEquals(List.of(view, view), views.revoked);
  }

  @Test
  void readyOwnerPullsFreshSnapshotWithoutWaitingForHeartbeat() {
    View view = view(VIEW_1, 7L);
    when(views.leaseSnapshot(IDENTITY)).thenReturn(snapshot(view));
    when(chatSpaceAccess.canUseEnv(USER_ID, ENV.value(), CHAT_SPACE_ID)).thenReturn(false);

    coordinator.onEnvironmentReady(ENV);

    assertEquals(1, snapshotCalls());
    assertEquals(List.of(view), views.revoked);
    assertTrue(transport.leases.isEmpty());
  }

  private IdeLeaseCoordinator coordinator(Executor executor) {
    return new IdeLeaseCoordinator(
        views, transport, gateway, chatSpaceAccess, notifications, executor);
  }

  private int snapshotCalls() {
    return Math.toIntExact(
        mockingDetails(views).getInvocations().stream()
            .filter(invocation -> invocation.getMethod().getName().equals("leaseSnapshot"))
            .count());
  }

  private static Snapshot snapshot(View... views) {
    return new Snapshot(IDENTITY, 1L, List.of(views));
  }

  private static View view(UUID viewId, long epoch) {
    return view(viewId, epoch, false);
  }

  private static View view(UUID viewId, long epoch, boolean bindingReleased) {
    return new View(
        viewId,
        DOCUMENT,
        EVENT_NODE,
        CONNECTION,
        CLAIM,
        epoch,
        "/dir",
        "/ws",
        IdeViewState.OPEN,
        false,
        bindingReleased,
        CHAT_SPACE_ID);
  }

  private static IdeBrowserUseAccess.Proof proof(UUID viewId, UUID browserSessionId, long epoch) {
    return new IdeBrowserUseAccess.Proof(ENV, viewId, browserSessionId, USER_ID, epoch);
  }

  private record Group(UUID eventNodeId, UUID connectionId, UUID browserSessionId, UUID userId) {
    private Group(UUID eventNodeId, UUID connectionId, UUID browserSessionId) {
      this(eventNodeId, connectionId, browserSessionId, USER_ID);
    }
  }

  /** 覆盖续租和 revocation review 中用到的 owner 元数据与确切撤权调用。 */
  private static final class FakeViews extends IdeViewService {
    @Override
    Snapshot leaseSnapshot(DaemonConnectionIdentity identity) {
      return snapshot();
    }

    private boolean useOverride;
    private boolean currentBinding = true;
    private UUID boundUserOverride = USER_ID;
    private final Map<UUID, UUID> recoveredUsers = new HashMap<>();
    private final Map<UUID, Long> recoveredEpochs = new HashMap<>();
    private final List<View> revoked = new ArrayList<>();

    private FakeViews() {
      super(
          mock(IdeCommandTransport.class),
          new IdeBootstrapTicketService(),
          mock(IdeBrowserUseAccess.class),
          mock(IdeViewSnapshotStore.class),
          IdeViewService.DEFAULT_COMMAND_TIMEOUT,
          mock(ChatSpaceAccess.class),
          mock(SessionBlobAccess.class),
          mock(StorageBlobContentService.class));
    }

    @Override
    UUID boundUser(DaemonConnectionIdentity identity, UUID viewId, long epoch) {
      assertEquals(IDENTITY, identity);
      return useOverride ? boundUserOverride : USER_ID;
    }

    @Override
    View confirmProvenUser(DaemonConnectionIdentity identity, View view, UUID userId) {
      if (!isCurrentOpenBinding(identity, view)) {
        return null;
      }
      recoveredUsers.put(view.viewId(), userId);
      recoveredEpochs.put(view.viewId(), view.bindingEpoch());
      return view;
    }

    @Override
    boolean isCurrentOpenBinding(DaemonConnectionIdentity identity, View view) {
      return currentBinding && identity.equals(IDENTITY) && view.state() == IdeViewState.OPEN;
    }

    @Override
    void revokeAccess(DaemonConnectionIdentity identity, View view) {
      revoked.add(view);
    }
  }

  private static final class FakeTransport extends IdeCommandTransport {

    private FakeTransport() {
      super(mock(EnvironmentDaemonServer.class));
    }

    private final List<DaemonIdeLease> leases = new ArrayList<>();
    private final List<DaemonConnectionIdentity> expectedIdentities = new ArrayList<>();
    private DaemonConnectionIdentity identity = IDENTITY;
    private boolean failSend;
    private int sendAttempts;

    @Override
    public IdeRequest requestIde(EnvironmentId environmentId, IdeCommand command) {
      throw new AssertionError("unexpected command");
    }

    @Override
    public Optional<DaemonConnectionIdentity> connectionIdentity(EnvironmentId environmentId) {
      return Optional.of(identity);
    }

    @Override
    public List<DaemonConnectionIdentity> readyConnectionIdentities() {
      return List.of(identity);
    }

    @Override
    public void sendIdeLease(
        EnvironmentId environmentId,
        DaemonConnectionIdentity expectedIdentity,
        DaemonIdeLease lease) {
      sendAttempts++;
      if (failSend) {
        throw new IllegalStateException("send failed");
      }
      expectedIdentities.add(expectedIdentity);
      leases.add(lease);
    }

    @Override
    public void abandonIde(UUID invocationId) {}
  }

  private static final class RecordingNotificationBus implements NotificationBus {
    private final Map<String, Consumer<String>> messages = new HashMap<>();
    private final Map<String, Runnable> resyncs = new HashMap<>();

    @Override
    public void publish(String topic, String payload) {}

    @Override
    public void publishAll(String topic, List<String> payloads) {}

    @Override
    public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {
      messages.put(topic, onMessage);
      resyncs.put(topic, onResync);
    }

    private void message(String topic, String payload) {
      messages.get(topic).accept(payload);
    }

    private void resync(String topic) {
      resyncs.get(topic).run();
    }
  }

  private static final class FakeGateway extends IdeBrowserUseAccess {

    private FakeGateway() {
      super(mock(IdeBrowserUseClient.class));
    }

    private final Map<Group, Proofs> proofs = new HashMap<>();
    private final Set<Group> failures = new HashSet<>();
    private final List<UUID> queryUsers = new ArrayList<>();
    private Runnable afterQuery = () -> {};

    @Override
    public boolean findExactIntent(
        UUID eventNodeId,
        UUID connectionId,
        UUID browserSessionId,
        EnvironmentId environmentId,
        UUID viewId,
        UUID claimId,
        UUID userId) {
      throw new AssertionError("unexpected intent query");
    }

    @Override
    public Optional<Proofs> activeBoundProofs(
        UUID eventNodeId, UUID connectionId, UUID browserSessionId, UUID userId) {
      queryUsers.add(userId);
      Group group = new Group(eventNodeId, connectionId, browserSessionId, USER_ID);
      if (failures.contains(group)) {
        throw new IllegalStateException("event node unavailable");
      }
      Optional<Proofs> result = Optional.ofNullable(proofs.get(group));
      afterQuery.run();
      return result;
    }

    @Override
    public Optional<Proofs> authenticatedBoundProofs(
        UUID eventNodeId, UUID connectionId, UUID browserSessionId) {
      Group group = new Group(eventNodeId, connectionId, browserSessionId, USER_ID);
      if (failures.contains(group)) {
        throw new IllegalStateException("event node unavailable");
      }
      Optional<Proofs> result = Optional.ofNullable(proofs.get(group));
      afterQuery.run();
      return result;
    }
  }
}
