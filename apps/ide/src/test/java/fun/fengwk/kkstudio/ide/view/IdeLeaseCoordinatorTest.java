package fun.fengwk.kkstudio.ide.view;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewState;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewsDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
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

/**
 * 意图：heartbeat 只提供 round，续租必须经 LIST_VIEWS 后按 eventNode/connection/document 查询事件节点，并且只写入
 * view+doc+epoch 全匹配的 证明；查询失败、身份换代或无轮次都不能凭心跳本身续租。
 */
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
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");

  private FakeViews views;
  private FakeTransport transport;
  private FakeGateway gateway;
  private IdeLeaseCoordinator coordinator;

  @BeforeEach
  void setUp() {
    views = new FakeViews();
    transport = new FakeTransport();
    gateway = new FakeGateway();
    coordinator = new IdeLeaseCoordinator(views, transport, gateway, Runnable::run);
  }

  @Test
  void renewsOnlyExactViewDocumentEpochProofs() {
    views.response = views(view(VIEW_1, 7L), view(VIEW_2, 8L));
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
    EnvironmentIdeViewDTO zeroRoot = view(VIEW_1, 7L);
    zeroRoot.setDirectory(null);
    views.response = views(zeroRoot);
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
    EnvironmentIdeViewDTO first = view(VIEW_1, 7L);
    first.setEventNodeId(EVENT_NODE.toString());
    EnvironmentIdeViewDTO second = view(VIEW_2, 8L);
    second.setEventNodeId(otherNode.toString());
    views.response = views(first, second);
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

    assertEquals(0, views.calls);
    assertTrue(transport.leases.isEmpty());
  }

  /** 对账查询进行中发生换代的场景：查询返回后必须再次核对身份，旧轮次不得落入新连接。 */
  @Test
  void generationReplacedDuringProofQueryDoesNotSendLateLease() {
    views.response = views(view(VIEW_1, 7L));
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_1, DOCUMENT, 7L))));
    gateway.afterQuery =
        () -> transport.identity = new DaemonConnectionIdentity(ENV, "other-daemon");

    coordinator.onHeartbeat(ENV, IDENTITY, 44L);

    assertEquals(1, views.calls);
    assertTrue(transport.leases.isEmpty());
    assertTrue(transport.expectedIdentities.isEmpty());
  }

  @Test
  void uppercaseViewIdentityIsSkippedBeforeLease() {
    // 测试意图：Daemon 回报的大写 viewId 不是 canonical，续租必须跳过该条目且不发送租约。
    EnvironmentIdeViewDTO reported = view(VIEW_2, 7L);
    reported.setViewId(VIEW_2.toString().toUpperCase());
    views.response = views(reported);
    gateway.proofs.put(
        new Group(EVENT_NODE, CONNECTION, DOCUMENT),
        new IdeBrowserUseAccess.Proofs(
            DOCUMENT, USER_ID, 1L, List.of(proof(VIEW_2, DOCUMENT, 7L))));

    coordinator.onHeartbeat(ENV, IDENTITY, 44L);

    assertEquals(List.of(), transport.leases.getFirst().bindings());
  }

  @Test
  void noHeartbeatRoundDoesNothing() {
    coordinator.onHeartbeat(ENV, IDENTITY, null);

    assertEquals(0, views.calls);
    assertTrue(transport.leases.isEmpty());
  }

  /** 发送失败必须可观测且不能重放旧轮次。 */
  @Test
  void failedLeaseSendIsLoggedWithoutRetry(CapturedOutput output) {
    views.response = views();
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
    coordinator = new IdeLeaseCoordinator(views, transport, gateway, pending::add);
    views.response = views(view(VIEW_1, 7L));

    coordinator.onHeartbeat(ENV, IDENTITY, 45L);
    coordinator.onHeartbeat(ENV, IDENTITY, 46L);
    assertEquals(1, pending.size());

    pending.removeFirst().run();
    coordinator.onHeartbeat(ENV, IDENTITY, 47L);

    assertEquals(1, pending.size());
    assertEquals(1, views.calls);
    pending.removeFirst().run();
    assertEquals(2, views.calls);
  }

  /** Daemon 切主到新节点后本地 boundUser 初始为空：续租协调器必须向事件节点查询已认证连接的持有证明，对精确匹配的视图继续续租并回填用户绑定。 */
  @Test
  void renewsAndRecoversUserBindingWhenLocalOwnerHasNoCachedUserAfterFailover() {
    views.boundUserOverride = null;
    views.useOverride = true;
    views.response = views(view(VIEW_1, 7L));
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
  }

  private static EnvironmentIdeViewsDTO views(EnvironmentIdeViewDTO... entries) {
    EnvironmentIdeViewsDTO dto = new EnvironmentIdeViewsDTO();
    dto.setViews(List.of(entries));
    return dto;
  }

  private static EnvironmentIdeViewDTO view(UUID viewId, long epoch) {
    EnvironmentIdeViewDTO dto = new EnvironmentIdeViewDTO();
    dto.setViewId(viewId.toString());
    dto.setEnvironmentId(ENV.toString());
    dto.setBrowserSessionId(DOCUMENT.toString());
    dto.setEventNodeId(EVENT_NODE.toString());
    dto.setConnectionId(CONNECTION.toString());
    dto.setClaimId(CLAIM.toString());
    dto.setDaemonInstanceId(IDENTITY.daemonInstanceId());
    dto.setBindingEpoch(epoch);
    dto.setDirectory("/dir");
    dto.setWorkspacePath("/ws");
    dto.setState(EnvironmentIdeViewState.OPEN);
    return dto;
  }

  private static IdeBrowserUseAccess.Proof proof(UUID viewId, UUID browserSessionId, long epoch) {
    return new IdeBrowserUseAccess.Proof(ENV, viewId, browserSessionId, USER_ID, epoch);
  }

  private record Group(UUID eventNodeId, UUID connectionId, UUID browserSessionId) {}

  /** 只覆盖续租轮次使用的快照读取；其余命令路径在续租中不会被调用。 */
  private static final class FakeViews extends IdeViewService {

    private EnvironmentIdeViewsDTO response;
    private int calls;
    private boolean useOverride;
    private UUID boundUserOverride = USER_ID;
    private final Map<UUID, UUID> recoveredUsers = new HashMap<>();
    private final Map<UUID, Long> recoveredEpochs = new HashMap<>();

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
    public EnvironmentIdeViewsDTO listViews(EnvironmentId environmentId) {
      calls++;
      return response;
    }

    @Override
    UUID boundUser(DaemonConnectionIdentity identity, UUID viewId, long epoch) {
      assertEquals(IDENTITY, identity);
      return useOverride ? boundUserOverride : USER_ID;
    }

    @Override
    void recoverUserBinding(
        DaemonConnectionIdentity identity, UUID viewId, long epoch, UUID userId) {
      recoveredUsers.put(viewId, userId);
      recoveredEpochs.put(viewId, epoch);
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
      Group group = new Group(eventNodeId, connectionId, browserSessionId);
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
      Group group = new Group(eventNodeId, connectionId, browserSessionId);
      if (failures.contains(group)) {
        throw new IllegalStateException("event node unavailable");
      }
      Optional<Proofs> result = Optional.ofNullable(proofs.get(group));
      afterQuery.run();
      return result;
    }
  }
}
