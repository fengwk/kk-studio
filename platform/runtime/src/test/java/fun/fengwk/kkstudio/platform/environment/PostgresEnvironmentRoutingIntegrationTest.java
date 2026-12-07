package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.protocol.Architecture;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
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
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionExitReceiptLookup;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRevocation;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.server.DatabaseEnvironmentConfigSource;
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
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** 验证基于 PostgreSQL 的多节点 Environment 路由租约、原子认领、状态围栏。 */
class PostgresEnvironmentRoutingIntegrationTest extends PostgresSchemaSupport {

  private static final EnvironmentId DEV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final String REGISTRATION_TOKEN = "test-token";
  private static final UUID OWNER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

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
        public Ticket renew(EnvironmentId environmentId, String invocationId, UUID uploadId) {
          throw new AssertionError("unexpected ticket renewal");
        }

        @Override
        public Ticket commit(EnvironmentId environmentId, String invocationId, UUID uploadId) {
          throw new AssertionError("routing test must not commit an upload");
        }

        @Override
        public void release(EnvironmentId environmentId, String invocationId, UUID uploadId) {
          throw new AssertionError("routing test must not release an upload");
        }
      };

  private JdbcTemplate jdbcTemplate;
  private TransactionTemplate transactionTemplate;
  private JdbcClient jdbcClient;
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

    SingleConnectionDataSource ds =
        new SingleConnectionDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
    this.jdbcTemplate = new JdbcTemplate(ds);
    this.jdbcClient = JdbcClient.create(ds);
    DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(ds);
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    EnvironmentChangeNotifier notifier = new EnvironmentChangeNotifier(mock(NotificationBus.class));

    jdbcTemplate.update(
        "insert into studio_user(id, username, password_hash, role) values (?, 'routing-owner', 'test', 'USER')",
        OWNER_ID);
    // 播种稳定 environment 卡片
    jdbcTemplate.update(
        "insert into environment (id, owner_user_id, name, note, registration_token_hash, daemon_config, version)"
            + " values (?, ?, 'dev-env', null, encode(sha256(convert_to(?, 'UTF8')), 'hex'),"
            + " '{\"bashExecutable\":null,"
            + "\"lsp\":null,\"proxyUrl\":null}'::jsonb, 0)",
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

    SystemSettingsSnapshot snapshot = new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT);
    EnvironmentSessionListener sessionListener = env -> {};
    EnvironmentConfigSource configSource = new DatabaseEnvironmentConfigSource(reads);
    this.configExecutor = Executors.newSingleThreadExecutor();
    ExecutionExitReceiptLookup exitReceiptLookup =
        new PostgresqlExecutionExitReceiptLookup(jdbcTemplate);
    SystemSettings settings = snapshot.get();
    EnvironmentServerSettings daemonSettings =
        new EnvironmentServerSettings(
            Duration.ofMillis(settings.environment().heartbeatTimeoutMillis()),
            (long) settings.tool().maxOutputMib() * 1_048_576L,
            ImageInputTier.valueOf(settings.storageMedia().imageTier().name()),
            settings.storageMedia().temporaryResourceTtlSeconds(),
            settings.storageMedia().temporaryResourceCleanupIntervalSeconds());
    this.serverNode1 =
        new EnvironmentDaemonServer(
            registryNode1,
            configSource,
            sessionListener,
            (environmentId, result) -> {},
            UNUSED_TICKET_SERVICE,
            () -> daemonSettings,
            configExecutor,
            exitReceiptLookup,
            Clock.systemUTC());
    this.serverNode2 =
        new EnvironmentDaemonServer(
            registryNode2,
            configSource,
            sessionListener,
            (environmentId, result) -> {},
            UNUSED_TICKET_SERVICE,
            () -> daemonSettings,
            configExecutor,
            exitReceiptLookup,
            Clock.systemUTC());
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
  void tearDown() {
    configExecutor.shutdownNow();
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

    FakeControlChannel conn1 = new FakeControlChannel("conn-1");
    DaemonSession session = serverNode1.open(admitted, conn1, null);

    // 检查是否回复 SETTINGS
    List<Envelope> envelopes = conn1.envelopes();
    assertEquals(2, envelopes.size());
    assertEquals(MessageType.SETTINGS, envelopes.get(0).getMessageType());
    assertEquals(MessageType.ENVIRONMENT_CONFIG, envelopes.get(1).getMessageType());
    assertEquals(DEV.value().toString(), envelopes.get(0).getEnvironmentId());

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
  void disabledOwnerFencesExistingRouteAndAllowsSameTokenAfterReenable() {
    AtomicBoolean oldTransportClosed = new AtomicBoolean();
    DaemonAdmission.Admitted admitted =
        assertInstanceOf(
            DaemonAdmission.Admitted.class,
            serverNode1.admit(
                registration(registryNode1, REGISTRATION_TOKEN),
                () -> oldTransportClosed.set(true)));
    EnvironmentConnection beforeDisable = registryNode1.find(DEV).orElseThrow();
    UUID oldLeaseToken = beforeDisable.leaseToken();
    UUID routeGeneration = registryNode1.routeGeneration(DEV).orElseThrow();

    EnvironmentOwnerRevocation ownerRevocation =
        new EnvironmentOwnerRevocation(jdbcClient, mock(NotificationBus.class));
    transactionTemplate.execute(
        status -> {
          jdbcClient
              .sql("update studio_user set disabled_at = current_timestamp where id = :ownerId")
              .param("ownerId", OWNER_ID)
              .update();
          ownerRevocation.disable(OWNER_ID);
          return null;
        });

    EnvironmentConnection fenced = registryNode1.find(DEV).orElseThrow();
    assertNotEquals(oldLeaseToken, fenced.leaseToken());
    assertEquals(routeGeneration, registryNode1.routeGeneration(DEV).orElseThrow());
    assertFalse(registryNode1.heartbeat(DEV, oldLeaseToken, LEASE_DURATION));
    assertInstanceOf(
        LeaseBindResult.RetryLater.class,
        tryAcquire(registryNode1, DEV, REGISTRATION_TOKEN, LEASE_DURATION));
    assertInstanceOf(
        LeaseBindResult.Rejected.class,
        tryAcquire(registryNode1, DEV, "wrong-token", LEASE_DURATION));
    serverNode1.revokeInvalidRoutes(List.of(DEV));
    assertTrue(oldTransportClosed.get());

    jdbcTemplate.update("update studio_user set disabled_at = null where id = ?", OWNER_ID);
    AtomicBoolean newTransportClosed = new AtomicBoolean();
    DaemonAdmission.Admitted reenabledAdmission =
        assertInstanceOf(
            DaemonAdmission.Admitted.class,
            serverNode1.admit(
                registration(registryNode1, REGISTRATION_TOKEN),
                () -> newTransportClosed.set(true)));
    serverNode1.revokeInvalidRoutes(List.of(DEV));
    assertFalse(newTransportClosed.get());

    FakeControlChannel control = new FakeControlChannel("reenabled");
    DaemonSession session = serverNode1.open(reenabledAdmission, control, null);
    session.receive(readyEnvelope(DEV));
    transactionTemplate.execute(
        status -> {
          jdbcClient
              .sql("update studio_user set disabled_at = current_timestamp where id = :ownerId")
              .param("ownerId", OWNER_ID)
              .update();
          ownerRevocation.disable(OWNER_ID);
          return null;
        });
    serverNode1.revokeInvalidRoutes(List.of(DEV));
    assertTrue(control.closed);
    assertNotNull(admitted.routeGeneration());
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
    FakeControlChannel conn1 = new FakeControlChannel("conn-1");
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
    FakeControlChannel conn1 = new FakeControlChannel("conn-1");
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
    FakeControlChannel conn2 = new FakeControlChannel("conn-2");
    DaemonSession session2 = serverNode2.open(admitted2, conn2, null);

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
    FakeControlChannel conn1 = new FakeControlChannel("conn-1");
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
    FakeControlChannel conn1 = new FakeControlChannel("conn-1");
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
    FakeControlChannel conn1 = new FakeControlChannel("conn-1");
    DaemonSession session1 = serverNode1.open(admitted1, conn1, null);
    session1.receive(readyEnvelope(DEV));

    EnvironmentConnection readyEnv = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.READY, readyEnv.status());

    // Closing the session releases the lease immediately; the row remains as routing history.
    session1.close();

    EnvironmentConnection disconnectedEnv = registryNode1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, disconnectedEnv.status());
    assertFalse(registryNode1.hasActiveLease(DEV));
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
   * <p>循环数百次放大 {@code timestamptz(3)} 的毫秒舍入窗口：修复前只要某次释放被向上取整到未来，重复 release 就会被接受或接管被阻塞； 修复后每次都必须
   * 通过。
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

  /**
   * 测试意图：宽限期为零的 disconnect 必须让租约立即过期，重复 disconnect 立即被围栏拒绝，其他节点立即 tryAcquire 成功。
   *
   * <p>这是 handshake 准入后未建立会话的 abandon 路径；循环放大毫秒舍入窗口，修复前只要租约截止点被向上取整到未来就会失败。
   */
  @Test
  void zeroGraceDisconnectIsImmediatelyExpiredForRepeatAndOtherNodeTakeover() {
    int iterations = 300;
    int repeatDisconnectAccepted = 0;
    int blockedTakeovers = 0;
    for (int i = 0; i < iterations; i++) {
      var node1Bind = tryAcquire(registryNode1, DEV, REGISTRATION_TOKEN, LEASE_DURATION);
      assertInstanceOf(LeaseBindResult.Acquired.class, node1Bind, "iteration " + i);
      UUID node1Token = ((LeaseBindResult.Acquired) node1Bind).leaseToken();

      assertTrue(
          registryNode1.disconnect(DEV, node1Token, Duration.ZERO),
          "零宽限期 disconnect 应成功，iteration " + i);
      if (registryNode1.disconnect(DEV, node1Token, Duration.ZERO)) {
        repeatDisconnectAccepted++;
      }

      var node2Bind = tryAcquire(registryNode2, DEV, REGISTRATION_TOKEN, LEASE_DURATION);
      if (node2Bind instanceof LeaseBindResult.Acquired acquired) {
        assertNotEquals(node1Token, acquired.leaseToken());
        assertTrue(registryNode2.disconnect(DEV, acquired.leaseToken(), Duration.ZERO));
        if (registryNode2.disconnect(DEV, acquired.leaseToken(), Duration.ZERO)) {
          repeatDisconnectAccepted++;
        }
      } else {
        blockedTakeovers++;
      }
    }

    int repeats = repeatDisconnectAccepted;
    int blocked = blockedTakeovers;
    assertAll(
        () -> assertEquals(0, repeats, "零宽限期 disconnect 的重复调用必须全部返回 false"),
        () -> assertEquals(0, blocked, "零宽限期断开后其他节点必须全部能立即 tryAcquire"));
  }

  private static Envelope readyEnvelope(EnvironmentId environmentId) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.READY)
        .setEnvironmentId(environmentId.value().toString())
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
    private final String connectionId;
    private final List<Envelope> envelopes = new ArrayList<>();
    private boolean closed;

    private FakeControlChannel(String connectionId) {
      this.connectionId = connectionId;
    }

    public String connectionId() {
      return connectionId;
    }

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
