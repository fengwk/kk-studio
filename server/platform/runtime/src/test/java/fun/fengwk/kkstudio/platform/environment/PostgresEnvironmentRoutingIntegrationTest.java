package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.protocol.Architecture;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionExited;
import fun.fengwk.kkstudio.platform.daemon.protocol.HostInfo;
import fun.fengwk.kkstudio.platform.daemon.protocol.ImageInputTier;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.OperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.protocol.Ready;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeBody;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonAdmission;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonRegistration;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonResourceTicketService;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentConfigSource;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentServerSettings;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentSessionListener;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.server.DatabaseEnvironmentConfigSource;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlExecutionExitReceiptLookup;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** 验证基于 PostgreSQL 的多节点 Environment 路由租约、原子认领、状态围栏。 */
class PostgresEnvironmentRoutingIntegrationTest extends PostgresSchemaSupport {

  private static final EnvironmentId DEV = EnvironmentId.parse("1");
  private static final String REGISTRATION_TOKEN = "test-token";
  private static final Long OWNER_ID = TestIds.id(131);

  /** 本测试只模拟单个 daemon 进程身份：重连由同一身份表达。 */
  private static final UUID DAEMON_INSTANCE_ID =
      UUID.fromString("22222222-2222-2222-2222-222222222222");

  private static final Duration LEASE_DURATION = Duration.ofSeconds(60);
  private static final DaemonReadyMetadata CAPABILITIES =
      new DaemonReadyMetadata(
          "1.0.9",
          new DaemonHostInfo(
              DaemonOperatingSystem.LINUX, "UTC", "dev", "/home/dev", "/tmp/kk-studio", "amd64"));

  /** 本测试只验证路由租约，不涉及资源上传；任何票据请求都是测试自身的错误。 */
  private static final DaemonResourceTicketService UNUSED_TICKET_SERVICE =
      new DaemonResourceTicketService() {
        @Override
        public Ticket reserve(
            EnvironmentId environmentId, String invocationId, TransferRequest request) {
          throw new AssertionError("routing test must not reserve an upload");
        }

        @Override
        public Ticket renew(EnvironmentId environmentId, String invocationId, Long uploadId) {
          throw new AssertionError("unexpected ticket renewal");
        }

        @Override
        public Ticket commit(EnvironmentId environmentId, String invocationId, Long uploadId) {
          throw new AssertionError("routing test must not commit an upload");
        }

        @Override
        public void release(EnvironmentId environmentId, String invocationId, Long uploadId) {
          throw new AssertionError("routing test must not release an upload");
        }
      };

  private Connection physical;
  private SingleConnectionDataSource ds;
  private JdbcTemplate jdbcTemplate;
  private UUID node1;
  private UUID node2;
  private EnvironmentRegistry registryNode1;
  private EnvironmentRegistry registryNode2;
  private EnvironmentDaemonServer serverNode1;
  private EnvironmentDaemonServer serverNode2;
  private ExecutorService configExecutor;

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    }

    initializeRouting();
  }

  private void initializeRouting() throws SQLException {
    physical = newConnection();
    ds = new SingleConnectionDataSource(physical, true);
    this.jdbcTemplate = new JdbcTemplate(ds);
    JdbcClient jdbcClient = JdbcClient.create(ds);
    DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(ds);
    EnvironmentChangeNotifier notifier = new EnvironmentChangeNotifier(mock(NotificationBus.class));

    jdbcTemplate.update(
        "insert into user_account(id, username, password_hash, role) values (?, 'routing-owner', 'test', 'USER')",
        OWNER_ID);
    // 播种稳定 environment 卡片
    jdbcTemplate.update(
        "insert into environment (id, owner_user_id, name, description, registration_token_hash, config, version)"
            + " values (?, ?, 'dev-env', null, encode(sha256(convert_to(?, 'UTF8')), 'hex'),"
            + " '{\"bashExecutable\":null,"
            + "\"proxyUrl\":null}'::jsonb, 0)",
        DEV.value(),
        OWNER_ID,
        REGISTRATION_TOKEN);

    EnvironmentRepository reads = new EnvironmentRepository(jdbcClient, notifier);

    this.node1 = UUID.randomUUID();
    this.node2 = UUID.randomUUID();

    this.registryNode1 =
        new EnvironmentRegistry(
            jdbcClient,
            node1,
            Clock.systemUTC(),
            transactionManager,
            notifier,
            new StudioUserLock(jdbcClient));
    this.registryNode2 =
        new EnvironmentRegistry(
            jdbcClient,
            node2,
            Clock.systemUTC(),
            transactionManager,
            notifier,
            new StudioUserLock(jdbcClient));

    SystemSettingsSnapshot snapshot =
        SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT);
    EnvironmentSessionListener sessionListener = env -> {};
    EnvironmentConfigSource configSource = new DatabaseEnvironmentConfigSource(reads);
    this.configExecutor = Executors.newSingleThreadExecutor();
    SystemSettings settings = snapshot.get();
    EnvironmentServerSettings daemonSettings =
        new EnvironmentServerSettings(
            Duration.ofMillis(settings.environment().heartbeatTimeoutMillis()),
            (long) settings.tool().maxOutputMib() * 1_048_576L,
            ImageInputTier.valueOf(settings.storageMedia().imageTier().name()));
    this.serverNode1 =
        new EnvironmentDaemonServer(
            registryNode1,
            configSource,
            sessionListener,
            (environmentId, result) -> {},
            UNUSED_TICKET_SERVICE,
            () -> daemonSettings,
            configExecutor,
            new PostgresqlExecutionExitReceiptLookup(jdbcTemplate),
            Clock.systemUTC(),
            null,
            (execution, control, environment) -> false);
    this.serverNode2 =
        new EnvironmentDaemonServer(
            registryNode2,
            configSource,
            sessionListener,
            (environmentId, result) -> {},
            UNUSED_TICKET_SERVICE,
            () -> daemonSettings,
            configExecutor,
            new PostgresqlExecutionExitReceiptLookup(jdbcTemplate),
            Clock.systemUTC(),
            null,
            (execution, control, environment) -> false);
  }

  private static DaemonAdmission admit(
      EnvironmentDaemonServer server, EnvironmentRegistry registry, String token) {
    return server.admit(registration(registry, token), () -> {});
  }

  private static DaemonRegistration registration(EnvironmentRegistry registry, String token) {
    return new DaemonRegistration(
        DEV, token, DAEMON_INSTANCE_ID, new byte[32], registry.routeGeneration(DEV).orElse(null));
  }

  private static LeaseBindResult tryAcquire(
      EnvironmentRegistry registry,
      EnvironmentId environmentId,
      String token,
      Duration leaseDuration) {
    return registry.tryAcquire(
        environmentId,
        token,
        DAEMON_INSTANCE_ID,
        new byte[32],
        registry.routeGeneration(environmentId).orElse(null),
        leaseDuration);
  }

  @AfterEach
  void tearDown() throws InterruptedException, SQLException {
    try {
      if (configExecutor != null) {
        configExecutor.shutdownNow();
        assertTrue(configExecutor.awaitTermination(5, TimeUnit.SECONDS));
      }
    } finally {
      if (ds != null) {
        ds.destroy();
        assertTrue(physical.isClosed());
      } else if (physical != null) {
        physical.close();
      }
    }
  }

  @Test
  void duplicateOwnerDuringSetupReleasesConnection() throws Exception {
    var second = new PostgresEnvironmentRoutingIntegrationTest();
    try {
      assertThrows(DuplicateKeyException.class, second::initializeRouting);
    } finally {
      second.tearDown();
    }
  }

  @Test
  void localHelloAcquiresRouteAndAllowsReady() {
    DaemonAdmission admission = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission);
    DaemonAdmission.Admitted admitted = (DaemonAdmission.Admitted) admission;

    EnvironmentConnection env = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, env.status());
    assertEquals(node1, env.ownerNodeId());
    assertNotNull(env.leaseToken());

    FakeControlChannel conn1 = new FakeControlChannel();
    DaemonSession session = serverNode1.open(admitted, conn1, null);

    // 检查是否回复 SETTINGS
    List<Envelope> envelopes = conn1.envelopes();
    assertEquals(2, envelopes.size());
    assertEquals(MessageType.SETTINGS, envelopes.get(0).getMessageType());
    assertEquals(MessageType.ENVIRONMENT_CONFIG, envelopes.get(1).getMessageType());
    assertEquals(DEV.value().longValue(), envelopes.get(0).getEnvironmentId());

    // 发送 READY
    session.receive(readyEnvelope(DEV));

    EnvironmentConnection readyEnv = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.READY, readyEnv.status());
    assertNotNull(readyEnv.readyMetadata());
  }

  @Test
  void activeConnectingLeaseCannotBeDisplacedByRepeatedRegistration() {
    DaemonRegistration firstRegistration = registration(registryNode1, REGISTRATION_TOKEN);
    DaemonAdmission first = serverNode1.admit(firstRegistration, () -> {});
    DaemonAdmission.Admitted admitted = assertInstanceOf(DaemonAdmission.Admitted.class, first);
    EnvironmentConnection connecting = registryNode1.find(DEV).orElseThrow();
    UUID leaseToken = connecting.leaseToken();
    UUID generation = admitted.routeGeneration();
    assertEquals(LiveEnvironmentStatus.CONNECTING, connecting.status());

    // A fresh snapshot still cannot displace the active lease, even on the same app node.
    DaemonAdmission repeated = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.RetryLater.class, repeated);

    // The original no-row snapshot is stale after the first registration was committed.
    assertInstanceOf(
        DaemonAdmission.Rejected.class, serverNode1.admit(firstRegistration, () -> {}));
    EnvironmentConnection unchanged = registryNode1.find(DEV).orElseThrow();
    assertEquals(leaseToken, unchanged.leaseToken());
    assertEquals(generation, registryNode1.routeGeneration(DEV).orElseThrow());
  }

  @Test
  void ownerStateRejectsOldReadyLeaseEvenWhenDisableNotificationIsLost() {
    var admitted =
        assertInstanceOf(
            DaemonAdmission.Admitted.class, admit(serverNode1, registryNode1, REGISTRATION_TOKEN));
    FakeControlChannel oldControl = new FakeControlChannel();
    DaemonSession oldSession = serverNode1.open(admitted, oldControl, null);
    oldSession.receive(readyEnvelope(DEV));
    assertTrue(registryNode2.findReadyRoute(DEV).isPresent());
    EnvironmentConnection ready = registryNode1.find(DEV).orElseThrow();
    UUID oldLeaseToken = ready.leaseToken();

    disableOwner();
    assertFalse(oldControl.closed, "simulate a dropped notification");
    assertOwnerRouteInvalid(oldLeaseToken);
    assertInstanceOf(
        LeaseBindResult.RetryLater.class,
        tryAcquire(registryNode2, DEV, REGISTRATION_TOKEN, LEASE_DURATION));
    assertInstanceOf(
        LeaseBindResult.Rejected.class,
        tryAcquire(registryNode2, DEV, "wrong-token", LEASE_DURATION));

    jdbcTemplate.update("update user_account set disabled_at = null where id = ?", OWNER_ID);
    assertOwnerRouteInvalid(oldLeaseToken);
    EnvironmentConnection offline = registryNode1.find(DEV).orElseThrow();
    assertEquals(oldLeaseToken, offline.leaseToken());
    assertEquals(ready.leaseUntil(), offline.leaseUntil());
    assertEquals(ready.readyMetadata(), offline.readyMetadata());
    assertEquals(admitted.routeGeneration(), registryNode2.routeGeneration(DEV).orElseThrow());

    // Replacement can claim the route immediately, even though the old deadline has not passed.
    var replacement =
        assertInstanceOf(
            DaemonAdmission.Admitted.class, admit(serverNode2, registryNode2, REGISTRATION_TOKEN));
    assertNotEquals(admitted.routeGeneration(), replacement.routeGeneration());
    serverNode1.resyncInvalidRoutes();
    assertTrue(oldControl.closed);
    FakeControlChannel newControl = new FakeControlChannel();
    DaemonSession newSession = serverNode2.open(replacement, newControl, null);
    newSession.receive(readyEnvelope(DEV));
    serverNode2.revokeInvalidRoutes(List.of(DEV)); // delayed notification from first disable
    assertFalse(newControl.closed);
    assertTrue(registryNode2.findReadyRoute(DEV).isPresent());

    disableOwner();
    serverNode2.revokeInvalidRoutes(List.of(DEV));
    assertTrue(newControl.closed);
  }

  private void disableOwner() {
    jdbcTemplate.update(
        "update user_account set disabled_at = clock_timestamp(), authorization_epoch = nextval('studio_authorization_epoch') where id = ?",
        OWNER_ID);
  }

  private void assertOwnerRouteInvalid(UUID leaseToken) {
    assertEquals(LiveEnvironmentStatus.OFFLINE, registryNode1.find(DEV).orElseThrow().status());
    assertTrue(registryNode2.findReadyRoute(DEV).isEmpty());
    assertTrue(registryNode2.findReadyLeaseUntil(DEV).isEmpty());
    assertFalse(registryNode1.holdsReadyLease(DEV, leaseToken));
    assertFalse(registryNode1.hasActiveLeaseToken(DEV, leaseToken));
    assertFalse(registryNode1.heartbeat(DEV, leaseToken, LEASE_DURATION));
  }

  @Test
  void invalidRegistrationTokenFailsTerminal() {
    jdbcTemplate.update(
        "update environment set registration_token_hash = null where id = ?", DEV.value());
    assertInstanceOf(
        DaemonAdmission.Rejected.class, admit(serverNode1, registryNode1, REGISTRATION_TOKEN));
    assertTrue(registryNode1.find(DEV).isEmpty());

    jdbcTemplate.update(
        "update environment set registration_token_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex') where id = ?",
        REGISTRATION_TOKEN,
        DEV.value());
    DaemonAdmission admission = admit(serverNode1, registryNode1, "wrong-token");
    assertInstanceOf(DaemonAdmission.Rejected.class, admission);
    assertTrue(registryNode1.find(DEV).isEmpty());
  }

  @Test
  void retryLaterWhenActiveRouteExists() {
    // 1. Node 1 成功绑定 DEV
    DaemonAdmission admission1 = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission1);
    DaemonAdmission.Admitted admitted1 = (DaemonAdmission.Admitted) admission1;
    FakeControlChannel conn1 = new FakeControlChannel();
    DaemonSession session1 = serverNode1.open(admitted1, conn1, null);
    session1.receive(readyEnvelope(DEV));

    // 2. 另一个节点（Node 2）尝试绑定 DEV -> RetryLater（Mux 注册返回 UNAVAILABLE）
    DaemonAdmission admission2 = admit(serverNode2, registryNode2, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.RetryLater.class, admission2);

    // Node 1 的路由依然完好
    EnvironmentConnection env = registryNode1.find(DEV).orElseThrow();
    assertEquals(node1, env.ownerNodeId());
  }

  @Test
  void expiredLeaseCanBeTakenOver() {
    // 1. Node 1 绑定 DEV
    DaemonAdmission admission1 = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission1);
    DaemonAdmission.Admitted admitted1 = (DaemonAdmission.Admitted) admission1;
    FakeControlChannel conn1 = new FakeControlChannel();
    DaemonSession session1 = serverNode1.open(admitted1, conn1, null);
    session1.receive(readyEnvelope(DEV));

    // 2. 模拟租约在数据库中过期
    jdbcTemplate.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '100 seconds', lease_until = statement_timestamp() - interval '1 second' where environment_id = ?",
        DEV.value());

    // 3. Node 2 尝试绑定 DEV -> 成功接管
    DaemonAdmission admission2 = admit(serverNode2, registryNode2, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission2);
    DaemonAdmission.Admitted admitted2 = (DaemonAdmission.Admitted) admission2;
    FakeControlChannel conn2 = new FakeControlChannel();
    serverNode2.open(admitted2, conn2, null);

    EnvironmentConnection env = registryNode2.find(DEV).orElseThrow();
    assertEquals(node2, env.ownerNodeId());
    assertEquals(LiveEnvironmentStatus.CONNECTING, env.status());

    // 检查 conn2 收到 SETTINGS 与完整配置
    assertEquals(2, conn2.envelopes().size());
    assertEquals(MessageType.SETTINGS, conn2.envelopes().get(0).getMessageType());
    assertEquals(MessageType.ENVIRONMENT_CONFIG, conn2.envelopes().get(1).getMessageType());
  }

  @Test
  void routeFenceRejectsStaleTokenUpdates() {
    DaemonAdmission admission1 = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission1);
    DaemonAdmission.Admitted admitted1 = (DaemonAdmission.Admitted) admission1;
    FakeControlChannel conn1 = new FakeControlChannel();
    DaemonSession session1 = serverNode1.open(admitted1, conn1, null);

    // 在数据库中篡改 lease_token
    jdbcTemplate.update(
        "update environment_connection set lease_token = ? where environment_id = ?",
        UUID.randomUUID(),
        DEV.value());

    // 发送 READY -> 应当因为 fence 失败而被关闭
    session1.receive(readyEnvelope(DEV));

    assertTrue(conn1.closed);
  }

  /**
   * Connection close releases the lease while preserving status and the last accepted host
   * metadata.
   */
  @Test
  void disconnectPreservesConnectingAndRetainsHostMetadata() {
    DaemonAdmission admission1 = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission1);
    DaemonAdmission.Admitted admitted1 = (DaemonAdmission.Admitted) admission1;
    FakeControlChannel conn1 = new FakeControlChannel();
    DaemonSession session1 = serverNode1.open(admitted1, conn1, null);
    session1.receive(readyEnvelope(DEV));

    EnvironmentConnection readyEnv = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.READY, readyEnv.status());

    // 断开连接
    session1.close();

    EnvironmentConnection disconnectedEnv = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, disconnectedEnv.status());
    assertEquals(readyEnv.readyMetadata(), disconnectedEnv.readyMetadata());
    assertEquals(readyEnv.leaseToken(), disconnectedEnv.leaseToken());
    assertEquals(node1, disconnectedEnv.ownerNodeId());
  }

  /** Closing releases the lease for reconnect, but an active replacement cannot be displaced. */
  @Test
  void connectionCloseReleasesLeaseAndActiveReplacementCannotBeDisplaced() {
    DaemonAdmission admission1 = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission1);
    DaemonAdmission.Admitted admitted1 = (DaemonAdmission.Admitted) admission1;
    FakeControlChannel conn1 = new FakeControlChannel();
    DaemonSession session1 = serverNode1.open(admitted1, conn1, null);
    session1.receive(readyEnvelope(DEV));

    EnvironmentConnection readyEnv = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.READY, readyEnv.status());

    // Closing the session releases the lease immediately; the row remains as routing history.
    session1.close();

    EnvironmentConnection disconnectedEnv = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, disconnectedEnv.status());
    assertNotNull(disconnectedEnv.readyMetadata());

    // Another node may reconnect after close, but its newly active lease is not displaced.
    DaemonAdmission admission2 = admit(serverNode2, registryNode2, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.Admitted.class, admission2);
    EnvironmentConnection replacement = registryNode2.find(DEV).orElseThrow();
    assertEquals(node2, replacement.ownerNodeId());
    assertNotEquals(readyEnv.leaseToken(), replacement.leaseToken());

    DaemonAdmission staleNode1 = admit(serverNode1, registryNode1, REGISTRATION_TOKEN);
    assertInstanceOf(DaemonAdmission.RetryLater.class, staleNode1);
    assertEquals(replacement.leaseToken(), registryNode2.find(DEV).orElseThrow().leaseToken());
  }

  /**
   * 测试意图：release 严格带 token 围栏，成功释放后其他节点可立即 tryAcquire； 对已释放或 token 不匹配的情况返回 false，不改动任何行，且保留
   * runtime_info 等宿主元数据。
   */
  @Test
  void releaseFencesByTokenAllowsImmediateAcquisitionByOtherNodesAndPreservesMetadata() {
    var bindResult = tryAcquire(registryNode1, DEV, REGISTRATION_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.Acquired.class, bindResult);
    UUID leaseToken = ((LeaseBindResult.Acquired) bindResult).leaseToken();
    assertTrue(registryNode1.markReady(DEV, leaseToken, CAPABILITIES, LEASE_DURATION));

    EnvironmentConnection beforeRelease = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.READY, beforeRelease.status());
    assertNotNull(beforeRelease.readyMetadata());

    // 异节点或错误 token 释放被围栏拒绝
    UUID foreignToken = UUID.randomUUID();
    assertFalse(registryNode1.release(DEV, foreignToken), "token 不匹配应返回 false");
    assertFalse(registryNode2.release(DEV, leaseToken), "非持有者节点尝试 release 应返回 false");

    // 持有者 release 成功
    assertTrue(registryNode1.release(DEV, leaseToken), "持有者 release 应成功");

    // 已释放的租约重复 release 返回 false
    assertFalse(registryNode1.release(DEV, leaseToken), "已释放的租约重复 release 应返回 false");

    // 释放后状态回退为 CONNECTING，但保留原有的 runtime_info
    EnvironmentConnection afterRelease = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, afterRelease.status());
    assertNotNull(afterRelease.readyMetadata(), "释放后应保留原有的 runtime_info 元数据");

    // 其他节点立即 tryAcquire 成功
    var node2Bind = tryAcquire(registryNode2, DEV, REGISTRATION_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.Acquired.class, node2Bind);
    UUID node2Token = ((LeaseBindResult.Acquired) node2Bind).leaseToken();
    assertNotNull(node2Token);
    assertNotEquals(leaseToken, node2Token);

    EnvironmentConnection node2Env = registryNode2.find(DEV).orElseThrow();
    assertEquals(node2, node2Env.ownerNodeId());
  }

  /**
   * 测试意图：主动释放必须把租约截止点写为不晚于释放语句时刻，重复 release 立即被围栏拒绝，其他节点立即 tryAcquire 成功。
   *
   * <p>循环数百次放大 {@code timestamptz(3)} 的毫秒舍入窗口：释放时刻一旦被向上取整到未来，重复 release 就会被接受，或接管被阻塞。
   */
  @Test
  void releasedLeaseIsImmediatelyExpiredForRepeatReleaseAndOtherNodeTakeover() {
    int iterations = 300;
    int repeatReleaseAccepted = 0;
    int blockedTakeovers = 0;
    for (int i = 0; i < iterations; i++) {
      var node1Bind = tryAcquire(registryNode1, DEV, REGISTRATION_TOKEN, LEASE_DURATION);
      assertInstanceOf(LeaseBindResult.Acquired.class, node1Bind, "iteration " + i);
      UUID node1Token = ((LeaseBindResult.Acquired) node1Bind).leaseToken();

      assertTrue(registryNode1.release(DEV, node1Token), "持有者 release 应成功，iteration " + i);
      if (registryNode1.release(DEV, node1Token)) {
        repeatReleaseAccepted++;
      }

      var node2Bind = tryAcquire(registryNode2, DEV, REGISTRATION_TOKEN, LEASE_DURATION);
      if (node2Bind instanceof LeaseBindResult.Acquired acquired) {
        assertNotEquals(node1Token, acquired.leaseToken());
        assertTrue(registryNode2.release(DEV, acquired.leaseToken()), "iteration " + i);
        if (registryNode2.release(DEV, acquired.leaseToken())) {
          repeatReleaseAccepted++;
        }
      } else {
        blockedTakeovers++;
      }
    }

    int repeatReleases = repeatReleaseAccepted;
    int blocked = blockedTakeovers;
    assertAll(
        () -> assertEquals(0, repeatReleases, "已释放租约的重复 release 必须全部返回 false"),
        () -> assertEquals(0, blocked, "释放后其他节点必须全部能立即 tryAcquire"));
  }

  @Test
  void freshNodeAcknowledgesOnlyMatchingDurableJobAndRemoteExits() {
    var dataSource = jdbcTemplate.getDataSource();
    var store =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            new DataSourceTransactionManager(dataSource),
            new AtomicLong(1)::getAndIncrement,
            mock(NotificationBus.class));
    Long thread = StoreTestSupport.seedThreadBaseline(store).threadId();
    EnvironmentId other = EnvironmentId.of(TestIds.id(2));
    jdbcTemplate.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, 'other', '{}'::jsonb)",
        other.value(),
        OWNER_ID);

    var firstAdmission =
        assertInstanceOf(
            DaemonAdmission.Admitted.class, admit(serverNode1, registryNode1, REGISTRATION_TOKEN));
    var first = serverNode1.open(firstAdmission, new FakeControlChannel(), null);
    first.receive(readyEnvelope(DEV));
    Long job = recordExit(store, thread, ExecutionExitKind.JOB, DEV, true);
    Long remote = recordExit(store, thread, ExecutionExitKind.REMOTE, DEV, true);
    Long pending = recordExit(store, thread, ExecutionExitKind.JOB, DEV, false);
    Long local = recordExit(store, thread, ExecutionExitKind.LOCAL_EXECUTION, DEV, true);
    Long wrongEnvironment = recordExit(store, thread, ExecutionExitKind.JOB, other, true);
    first.close();

    var admission =
        assertInstanceOf(
            DaemonAdmission.Admitted.class, admit(serverNode2, registryNode2, REGISTRATION_TOKEN));
    var channel = new FakeControlChannel();
    var fresh = serverNode2.open(admission, new FakeControlChannel(), null);
    try {
      fresh.receive(readyEnvelope(DEV));
      assertTrue(fresh.applyCapabilities(channel, Set.of("process.exec")));
      for (Long id : List.of(job, remote, pending, local, wrongEnvironment, TestIds.id(9000))) {
        fresh.receive(
            Envelope.newBuilder()
                .setMessageType(MessageType.EXECUTION_EXITED)
                .setEnvironmentId(DEV.value())
                .setInvocationId(id.toString())
                .setExecutionExited(ExecutionExited.getDefaultInstance())
                .build());
      }
      assertEquals(
          List.of(job.toString(), remote.toString()),
          channel.envelopes().stream()
              .filter(envelope -> envelope.getMessageType() == MessageType.EXECUTION_EXIT_ACK)
              .map(Envelope::getInvocationId)
              .toList());
      assertFalse(channel.closed);
    } finally {
      fresh.close();
    }
  }

  private static Long recordExit(
      HarnessStore store,
      Long thread,
      ExecutionExitKind kind,
      EnvironmentId environment,
      boolean acknowledged) {
    return store.transaction(
        tx -> {
          tx.threads().lock(thread).orElseThrow();
          Long invocation = tx.nextId();
          var token = UUID.randomUUID();
          Long parent = null;
          if (kind == ExecutionExitKind.REMOTE) {
            parent = tx.nextId();
            ExecutionExitLedger.register(
                tx, parent, thread, invocation, 1, token, ExecutionExitKind.TOOL, null, null);
          }
          Long id = tx.nextId();
          var fact =
              ExecutionExitLedger.register(
                  tx, id, thread, invocation, 1, token, kind, parent, environment);
          if (acknowledged) {
            tx.exits()
                .confirm(fact, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
                .orElseThrow();
          }
          return id;
        });
  }

  private static Envelope readyEnvelope(EnvironmentId environmentId) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.READY)
        .setEnvironmentId(environmentId.value())
        .setReady(
            Ready.newBuilder()
                .setDaemonVersion("1.0.9")
                .setHostInfo(
                    HostInfo.newBuilder()
                        .setOperatingSystem(OperatingSystem.LINUX)
                        .setTimeZone("UTC")
                        .setUserName("dev")
                        .setHomeDirectory("/home/dev")
                        .setTempDirectory("/tmp/kk-studio")
                        .setArchitecture(Architecture.AMD64)
                        .build())
                .setRuntimeStatus(
                    RuntimeSnapshot.newBuilder()
                        .setRevision(1L)
                        .setStatus(RuntimeBody.newBuilder().setDaemonVersion("1.0.9").build())
                        .build())
                .build())
        .build();
  }

  private static final class FakeControlChannel implements DaemonControlChannel {
    private final List<Envelope> envelopes = new ArrayList<>();
    private boolean closed;

    @Override
    public synchronized DaemonOfferResult offer(Envelope envelope) {
      if (closed) {
        return DaemonOfferResult.CLOSED;
      }
      envelopes.add(envelope);
      return DaemonOfferResult.ACCEPTED;
    }

    @Override
    public synchronized void drain() {
      closed = true;
    }

    @Override
    public synchronized void closeAfterFlush() {
      closed = true;
    }

    @Override
    public synchronized void close() {
      closed = true;
    }

    private synchronized List<Envelope> envelopes() {
      return List.copyOf(envelopes);
    }
  }
}
