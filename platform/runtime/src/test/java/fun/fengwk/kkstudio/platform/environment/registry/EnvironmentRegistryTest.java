package fun.fengwk.kkstudio.platform.environment.registry;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationError;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.EnvironmentReadyRoute;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventLevel;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventType;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 基于 PostgreSQL 路由租约表 environment_connection 的原子认领、冲突隔离、租约接管与状态围栏测试。 */
class EnvironmentRegistryTest extends PostgresSchemaSupport {

  private static final Duration LEASE_DURATION = Duration.ofSeconds(60);
  private static final EnvironmentId DEV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final EnvironmentId PROD =
      EnvironmentId.parse("22222222-2222-2222-2222-222222222222");
  private static final String COMMIT = "0123456789abcdef".repeat(4);
  private static final UUID OWNER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID DAEMON_INSTANCE_ID =
      UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final byte[] DAEMON_PUBLIC_KEY = new byte[32];
  private static final String DEV_TOKEN = "token-1";
  private static final String PROD_TOKEN = "token-2";
  private static final DaemonReadyMetadata CAPABILITIES =
      new DaemonReadyMetadata(
          "1.0.9",
          new DaemonHostInfo(
              DaemonOperatingSystem.LINUX, "UTC", "dev", "/home/dev", "/tmp/kk-studio", "amd64"));

  private final UUID node1 = UUID.randomUUID();
  private final UUID node2 = UUID.randomUUID();
  private JdbcTemplate jdbcTemplate;
  private EnvironmentRegistry registry1;
  private EnvironmentRegistry registry2;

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
    JdbcClient jdbcClient = JdbcClient.create(ds);
    // 写入口必须走真实事务边界：围栏 SQL 与通知登记共享同一 DataSource 的同一事务连接。
    DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(ds);
    EnvironmentChangeNotifier notifier = new EnvironmentChangeNotifier(mock(NotificationBus.class));
    this.registry1 =
        new EnvironmentRegistry(
            jdbcClient,
            node1,
            Clock.systemUTC(),
            transactionManager,
            notifier,
            new StudioUserLock(jdbcClient));
    this.registry2 =
        new EnvironmentRegistry(
            jdbcClient,
            node2,
            Clock.systemUTC(),
            transactionManager,
            notifier,
            new StudioUserLock(jdbcClient));

    jdbcTemplate.update(
        "insert into studio_user(id, username, password_hash, role) values (?, 'registry-owner', 'test', 'USER')",
        OWNER_ID);
    // Environment rows require an owning account just like production rows.
    jdbcTemplate.update(
        "insert into environment (id, owner_user_id, name, registration_token_hash, daemon_config, version) values (?, ?, 'dev', encode(sha256(convert_to(?, 'UTF8')), 'hex'), '{}'::jsonb, 0)",
        DEV.value(),
        OWNER_ID,
        DEV_TOKEN);
    jdbcTemplate.update(
        "insert into environment (id, owner_user_id, name, registration_token_hash, daemon_config, version) values (?, ?, 'prod', encode(sha256(convert_to(?, 'UTF8')), 'hex'), '{}'::jsonb, 0)",
        PROD.value(),
        OWNER_ID,
        PROD_TOKEN);
  }

  /** 测试意图：验证正确 token 的新环境首次路由认领成功并生成有效 leaseToken 与 CONNECTING 状态。 */
  @Test
  void tryAcquireNewEnvironmentRoute() {
    assertTrue(registry1.routeGeneration(DEV).isEmpty());
    LeaseBindResult result = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    LeaseBindResult.Acquired acquired = assertInstanceOf(LeaseBindResult.Acquired.class, result);
    assertNotNull(acquired.leaseToken());

    EnvironmentConnection env = registry1.find(DEV).orElseThrow();
    assertEquals(DEV, env.environmentId());
    assertEquals(node1, env.ownerNodeId());
    assertEquals(acquired.leaseToken(), env.leaseToken());
    assertEquals(acquired.routeGeneration(), registry1.routeGeneration(DEV).orElseThrow());
    assertNotNull(acquired.routeGeneration());
    assertEquals(
        DAEMON_INSTANCE_ID,
        jdbcTemplate.queryForObject(
            "select daemon_instance_id from environment_connection where environment_id = ?",
            UUID.class,
            DEV.value()));
    assertArrayEquals(
        DAEMON_PUBLIC_KEY,
        jdbcTemplate.queryForObject(
            "select daemon_public_key from environment_connection where environment_id = ?",
            (rs, rowNum) -> rs.getBytes(1),
            DEV.value()));
    assertEquals(LiveEnvironmentStatus.CONNECTING, env.status());
    assertNull(env.readyMetadata());
    assertFalse(env.isReady(Instant.now(), LEASE_DURATION));
  }

  /** 测试意图：验证其他节点在活跃租约期内抢占返回 RetryLater，且现有路由不被改变。 */
  @Test
  void activeRouteReturnsRetryLater() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    LeaseBindResult.Acquired acquired = assertInstanceOf(LeaseBindResult.Acquired.class, r1);

    // 活跃租约期内再次尝试抢占 -> RetryLater，且现有路由不变
    LeaseBindResult r2 = tryAcquire(registry2, DEV, DEV_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.RetryLater.class, r2);

    EnvironmentConnection env = registry1.find(DEV).orElseThrow();
    assertEquals(acquired.leaseToken(), env.leaseToken());
    assertEquals(node1, env.ownerNodeId());
  }

  /** 测试意图：验证租约过期后，其他节点能通过原子 upsert 接管该路由。 */
  @Test
  void expiredRouteAtomicallyTakenOver() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.Acquired.class, r1);

    // 将数据库中该行的租约到期时间手动调整为过去（模拟租约超时）
    jdbcTemplate.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '100 seconds', lease_until = statement_timestamp() - interval '1 second' where environment_id = ?",
        DEV.value());

    UUID previousGeneration = registry1.routeGeneration(DEV).orElseThrow();
    UUID replacementInstance = UUID.randomUUID();
    byte[] replacementKey = new byte[32];
    Arrays.fill(replacementKey, (byte) 0x5a);
    LeaseBindResult r2 =
        registry2.tryAcquire(
            DEV,
            DEV_TOKEN,
            replacementInstance,
            replacementKey,
            previousGeneration,
            LEASE_DURATION);
    LeaseBindResult.Acquired acquired2 = assertInstanceOf(LeaseBindResult.Acquired.class, r2);

    EnvironmentConnection env = registry2.find(DEV).orElseThrow();
    assertEquals(node2, env.ownerNodeId());
    assertEquals(acquired2.leaseToken(), env.leaseToken());
    assertNotEquals(previousGeneration, acquired2.routeGeneration());
    assertEquals(acquired2.routeGeneration(), registry2.routeGeneration(DEV).orElseThrow());
    assertEquals(
        replacementInstance,
        jdbcTemplate.queryForObject(
            "select daemon_instance_id from environment_connection where environment_id = ?",
            UUID.class,
            DEV.value()));
    assertArrayEquals(
        replacementKey,
        jdbcTemplate.queryForObject(
            "select daemon_public_key from environment_connection where environment_id = ?",
            (rs, rowNum) -> rs.getBytes(1),
            DEV.value()));
    assertEquals(LiveEnvironmentStatus.CONNECTING, env.status());
  }

  /** The lease deadline uses database time after waiting for the locked Environment row. */
  @Test
  void leaseDurationStartsAfterEnvironmentRowLockWait() throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try (Connection blocker = newConnection()) {
      blocker.setAutoCommit(false);
      try (PreparedStatement lockEnvironment =
          blocker.prepareStatement("select id from environment where id = ? for update")) {
        lockEnvironment.setObject(1, DEV.value());
        try (ResultSet ignored = lockEnvironment.executeQuery()) {
          assertTrue(ignored.next());
        }
      }

      Integer registryPid = jdbcTemplate.queryForObject("select pg_backend_pid()", Integer.class);
      Future<LeaseBindResult> acquisition =
          executor.submit(() -> tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION));
      boolean waitingForRowLock = false;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      try (PreparedStatement queryWaitState =
          blocker.prepareStatement("select wait_event_type from pg_stat_activity where pid = ?")) {
        queryWaitState.setInt(1, registryPid);
        while (!waitingForRowLock && System.nanoTime() < deadline) {
          try (ResultSet waitState = queryWaitState.executeQuery()) {
            waitingForRowLock = waitState.next() && "Lock".equals(waitState.getString(1));
          }
          if (!waitingForRowLock) {
            Thread.sleep(10);
          }
        }
      }
      assertTrue(waitingForRowLock, "acquisition should be blocked on the environment row lock");
      Thread.sleep(750);
      blocker.commit();

      LeaseBindResult.Acquired acquired =
          assertInstanceOf(LeaseBindResult.Acquired.class, acquisition.get(5, TimeUnit.SECONDS));
      Instant databaseNow =
          jdbcTemplate.queryForObject(
              "select clock_timestamp()", (rs, rowNum) -> rs.getTimestamp(1).toInstant());
      Instant leaseUntil = registry1.find(DEV).orElseThrow().leaseUntil();
      assertTrue(
          leaseUntil.isAfter(databaseNow.plus(LEASE_DURATION.minusMillis(500))),
          "lease expiry must be based on time after the row lock is acquired");
      assertEquals(acquired.routeGeneration(), registry1.routeGeneration(DEV).orElseThrow());
    } finally {
      executor.shutdownNow();
    }
  }

  /** A stale database route snapshot cannot acquire even after the prior lease expires. */
  @Test
  void staleGenerationAndArchivedEnvironmentAreRejected() {
    LeaseBindResult.Acquired initial =
        assertInstanceOf(
            LeaseBindResult.Acquired.class, tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION));
    UUID generation = initial.routeGeneration();
    jdbcTemplate.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '100 seconds', lease_until = statement_timestamp() - interval '1 second' where environment_id = ?",
        DEV.value());

    LeaseBindResult stale =
        registry2.tryAcquire(
            DEV, DEV_TOKEN, UUID.randomUUID(), new byte[32], UUID.randomUUID(), LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.Rejected.class, stale);
    assertEquals(generation, registry1.routeGeneration(DEV).orElseThrow());

    LeaseBindResult.Acquired replacement =
        assertInstanceOf(
            LeaseBindResult.Acquired.class,
            registry2.tryAcquire(
                DEV, DEV_TOKEN, UUID.randomUUID(), new byte[32], generation, LEASE_DURATION));
    assertNotEquals(generation, replacement.routeGeneration());

    jdbcTemplate.update(
        "update environment set archived_at = statement_timestamp(), registration_token_hash = null where id = ?",
        DEV.value());
    LeaseBindResult archived = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.Rejected.class, archived);
    assertEquals(replacement.routeGeneration(), registry1.routeGeneration(DEV).orElseThrow());
  }

  /** 测试意图：验证 markReady 受到 (environmentId, ownerNodeId, leaseToken) 围栏保护。 */
  @Test
  void markReadyFencedUpdate() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();

    // 错误的 leaseToken 无法标记 READY
    assertFalse(registry1.markReady(DEV, UUID.randomUUID(), CAPABILITIES, LEASE_DURATION));
    EnvironmentConnection connecting = registry1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, connecting.status());
    assertNull(connecting.enabledCapabilities());

    // 正确的 (node1, token1) 成功标记 READY
    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));
    EnvironmentConnection ready = registry1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.READY, ready.status());
    assertNotNull(ready.readyMetadata());
    assertNull(ready.enabledCapabilities());
    assertTrue(ready.isReady(Instant.now(), LEASE_DURATION));
    assertTrue(registry1.updateNegotiatedCapabilities(DEV, token1, Set.of()));
    assertEquals(List.of(), registry1.find(DEV).orElseThrow().enabledCapabilities());
    assertTrue(registry1.clearNegotiatedCapabilities(DEV, token1));
    assertNull(registry2.find(DEV).orElseThrow().enabledCapabilities());
    assertFalse(registry2.clearNegotiatedCapabilities(DEV, UUID.randomUUID()));
  }

  @Test
  void supportsCapabilityOnlyForTheExactCurrentReadyInstance() {
    UUID lease = acquireReady(registry1, DEV, DEV_TOKEN);
    assertTrue(registry1.updateNegotiatedCapabilities(DEV, lease, Set.of("exec", "file")));

    assertTrue(registry2.supportsReadyCapability(DEV, DAEMON_INSTANCE_ID, "exec"));
    assertFalse(registry2.supportsReadyCapability(DEV, UUID.randomUUID(), "exec"));
    assertFalse(registry2.supportsReadyCapability(DEV, DAEMON_INSTANCE_ID, "ide"));

    jdbcTemplate.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '100 seconds', lease_until = statement_timestamp() - interval '1 second' where environment_id = ?",
        DEV.value());
    assertFalse(registry2.supportsReadyCapability(DEV, DAEMON_INSTANCE_ID, "exec"));
  }

  /** Configuration failures persist in the shared route row and obey READY lease fencing. */
  @Test
  void capabilityConfigurationProblemsAreSharedAndLeaseFenced() {
    UUID lease =
        assertInstanceOf(
                LeaseBindResult.Acquired.class,
                tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION))
            .leaseToken();
    assertTrue(registry1.markReady(DEV, lease, CAPABILITIES, LEASE_DURATION));
    List<DaemonCapabilityConfigurationStatus> statuses =
        List.of(
            new DaemonCapabilityConfigurationStatus(
                "lsp",
                7L,
                new DaemonCapabilityConfigurationError(8L, "INVALID_COMMAND", "lsp.command")),
            new DaemonCapabilityConfigurationStatus("mcp", 7L, null));
    assertTrue(registry1.updateCapabilityConfigurationProblems(DEV, lease, statuses));

    var sharedProblems = registry2.find(DEV).orElseThrow().configurationProblems();
    assertEquals(1, sharedProblems.size());
    assertEquals("lsp", sharedProblems.get(0).getCapability());
    assertEquals(8L, sharedProblems.get(0).getVersion());
    assertEquals("INVALID_COMMAND", sharedProblems.get(0).getCode());
    assertEquals("lsp.command", sharedProblems.get(0).getField());

    jdbcTemplate.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '100 seconds', lease_until = statement_timestamp() - interval '1 second' where environment_id = ?",
        DEV.value());
    UUID replacement =
        assertInstanceOf(
                LeaseBindResult.Acquired.class,
                tryAcquire(registry2, DEV, DEV_TOKEN, LEASE_DURATION))
            .leaseToken();
    assertTrue(registry2.find(DEV).orElseThrow().configurationProblems().isEmpty());
    assertFalse(registry1.updateCapabilityConfigurationProblems(DEV, lease, statuses));
    assertTrue(registry2.markReady(DEV, replacement, CAPABILITIES, LEASE_DURATION));
    assertTrue(registry2.updateCapabilityConfigurationProblems(DEV, replacement, statuses));
    assertTrue(registry2.disconnect(DEV, replacement, LEASE_DURATION));
    assertTrue(registry1.find(DEV).orElseThrow().configurationProblems().isEmpty());
  }

  @Test
  void findReadyRouteReturnsOnlyTheCurrentUnexpiredReadyDaemonRoute() {
    LeaseBindResult result = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID leaseToken = ((LeaseBindResult.Acquired) result).leaseToken();

    assertTrue(registry1.findReadyRoute(DEV).isEmpty());
    assertTrue(registry1.markReady(DEV, leaseToken, CAPABILITIES, LEASE_DURATION));
    EnvironmentReadyRoute route = registry1.findReadyRoute(DEV).orElseThrow();
    assertEquals(DAEMON_INSTANCE_ID, route.daemonInstanceId());
    assertArrayEquals(DAEMON_PUBLIC_KEY, route.daemonPublicKey());

    assertTrue(registry1.disconnect(DEV, leaseToken, LEASE_DURATION));
    assertTrue(registry1.findReadyRoute(DEV).isEmpty());
  }

  /**
   * 测试意图：验证 markReady 在与 READY 推进的同一条语句内把最近一次被接受的宿主 metadata 写入 {@code
   * environment_connection.runtime_info}：
   *
   * <ol>
   *   <li>围栏失效（错误 leaseToken）时既不推进状态也不写入保留 metadata；
   *   <li>围栏成立时 metadata 与 READY 原子同生；
   *   <li>同环境再次 READY 时同一行被整体覆盖，绝不累积第二行。
   * </ol>
   */
  @Test
  void markReadyAtomicallyRecordsHostMetadataUnderLeaseFence() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();

    // 围栏失效：既不能推进 READY，也不能写入任何保留事实。
    assertFalse(registry1.markReady(DEV, UUID.randomUUID(), CAPABILITIES, LEASE_DURATION));
    assertNull(registry1.find(DEV).orElseThrow().readyMetadata());
    assertEquals(LiveEnvironmentStatus.CONNECTING, registry1.find(DEV).orElseThrow().status());

    // 围栏成立：保留 metadata 与 READY 原子同生。
    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));
    EnvironmentConnection ready = registry1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.READY, ready.status());
    assertEquals(CAPABILITIES, ready.readyMetadata());
    Integer rows =
        jdbcTemplate.queryForObject("select count(1) from environment_connection", Integer.class);
    assertEquals(1, rows);
  }

  /** 测试意图：验证心跳刷新仅允许当前租约持有者在有效期内推进。 */
  @Test
  void heartbeatFencedUpdate() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();
    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));

    // 非持有节点无法刷新心跳
    assertFalse(registry2.heartbeat(DEV, token1, LEASE_DURATION));
    // 错误 token 无法刷新心跳
    assertFalse(registry1.heartbeat(DEV, UUID.randomUUID(), LEASE_DURATION));

    // 正确的持有者成功刷新心跳
    assertTrue(registry1.heartbeat(DEV, token1, LEASE_DURATION));
  }

  /** 测试意图：验证 disconnect 保留重连宽限期，将状态回退为 CONNECTING，同时保留最近一次被接受的宿主 metadata（断线不清空）。 */
  @Test
  void disconnectFencedUpdatePreservesGraceLease() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();
    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));

    // 错误 token 的断开不会影响现有行
    assertFalse(registry1.disconnect(DEV, UUID.randomUUID(), LEASE_DURATION));
    assertEquals(LiveEnvironmentStatus.READY, registry1.find(DEV).orElseThrow().status());

    // 正确 token 断开 -> 状态回退为 CONNECTING，保留的宿主 metadata 与租约行都仍在
    assertTrue(registry1.disconnect(DEV, token1, LEASE_DURATION));
    EnvironmentConnection env = registry1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, env.status());
    assertEquals(CAPABILITIES, env.readyMetadata());
    assertEquals(token1, env.leaseToken());
  }

  /** 测试意图：证明租约过期的持有者无法通过 markReady/heartbeat/disconnect 续期或恢复。 */
  @Test
  void oldExpiredHolderWithSameTokenCannotMarkReadyHeartbeatOrDisconnectRevive() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();
    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));

    // 手动调整租约到期时间为过去（同时保证 lease_until > last_seen_at 满足表约束）
    jdbcTemplate.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '100 seconds', lease_until = statement_timestamp() - interval '1 second' where environment_id = ?",
        DEV.value());

    // 过期持有者尝试 markReady 必须被拒绝（返回 false）
    assertFalse(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));
    // 过期持有者尝试 heartbeat 必须被拒绝
    assertFalse(registry1.heartbeat(DEV, token1, LEASE_DURATION));
    // 过期持有者尝试 disconnect 必须被拒绝，不得恢复为活跃 CONNECTING 宽限期
    assertFalse(registry1.disconnect(DEV, token1, LEASE_DURATION));
  }

  /** 测试意图：验证未过期宽限租约仍阻止同节点及其他节点重复连接。 */
  @Test
  void gracePeriodBlocksSameNodeAndOtherNodeReconnect() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();
    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));

    // 断开连接，进入宽限期（status='CONNECTING' 且 lease_until > now）
    assertTrue(registry1.disconnect(DEV, token1, Duration.ofSeconds(30)));

    // 其他节点在宽限期内尝试抢占 -> 必须返回 RetryLater
    LeaseBindResult r2 = tryAcquire(registry2, DEV, DEV_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.RetryLater.class, r2);

    // Same-node CONNECTING remains active and cannot be re-acquired.
    LeaseBindResult sameNode = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.RetryLater.class, sameNode);
    EnvironmentConnection env = registry1.find(DEV).orElseThrow();
    assertEquals(node1, env.ownerNodeId());
    assertEquals(LiveEnvironmentStatus.CONNECTING, env.status());
  }

  /** 测试意图：证明活跃 READY 路由阻断包括原持有者在内的所有重复抢占，防止活动连接被意外重置。 */
  @Test
  void activeReadyRouteBlocksBothSameNodeAndOtherNode() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();
    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));

    // 同节点重复 acquire -> RetryLater（READY 状态不准抢占）
    LeaseBindResult rSame = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.RetryLater.class, rSame);

    // 异节点 acquire -> RetryLater
    LeaseBindResult rOther = tryAcquire(registry2, DEV, DEV_TOKEN, LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.RetryLater.class, rOther);
  }

  /** 测试意图：证明无效或已轮换的 registration token 会直接被拒绝，不会占用或创建连接。 */
  @Test
  void invalidOrRotatedTokenIsRejected() {
    // 错误 token -> REJECTED
    LeaseBindResult wrong = tryAcquire(registry1, DEV, "wrong-token", LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.Rejected.class, wrong);

    // 不存在的环境 -> REJECTED
    LeaseBindResult missing =
        tryAcquire(
            registry1,
            EnvironmentId.parse("99999999-9999-9999-9999-999999999999"),
            DEV_TOKEN,
            LEASE_DURATION);
    assertInstanceOf(LeaseBindResult.Rejected.class, missing);

    // 没有 connection 行被创建
    assertTrue(registry1.find(DEV).isEmpty());
  }

  /**
   * 测试意图：证明 findReadyLeaseUntil、holdsReadyLease 与 hasActiveLeaseToken 严格依据 PostgreSQL
   * statement_timestamp() 判定租约活跃性；当数据库中租约过期时，无论外部传入的时钟如何滞后，各谓词均确定性返回 false，租约查询返回 empty。
   */
  @Test
  void dbAuthoritativePredicatesReflectExpiredLeaseRegardlessOfAppClock() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token1 = ((LeaseBindResult.Acquired) r1).leaseToken();

    // CONNECTING 阶段没有 READY lease，但 token 仍处于活跃状态。
    assertTrue(registry1.hasActiveLeaseToken(DEV, token1));
    assertTrue(registry1.findReadyLeaseUntil(DEV).isEmpty());
    assertFalse(registry1.holdsReadyLease(DEV, token1));

    assertTrue(registry1.markReady(DEV, token1, CAPABILITIES, LEASE_DURATION));

    // READY 活跃状态下谓词与 findReadyLeaseUntil 均确认有效（findReadyLeaseUntil 跨节点均返回非空）
    assertTrue(registry1.findReadyLeaseUntil(DEV).isPresent());
    assertTrue(registry2.findReadyLeaseUntil(DEV).isPresent());
    assertTrue(registry1.holdsReadyLease(DEV, token1));
    assertTrue(registry1.hasActiveLeaseToken(DEV, token1));

    // 非持有节点或错误 token 判定
    assertFalse(registry2.holdsReadyLease(DEV, token1));
    assertFalse(registry1.holdsReadyLease(DEV, UUID.randomUUID()));

    // 手动调整 DB 租约到期时间为过去
    jdbcTemplate.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '100 seconds', lease_until = statement_timestamp() - interval '1 second' where environment_id = ?",
        DEV.value());

    // 此时即使外部认为时间未走，DB 现在时判定必须全部返回 false，租约查询返回 empty
    assertTrue(registry1.findReadyLeaseUntil(DEV).isEmpty());
    assertTrue(registry2.findReadyLeaseUntil(DEV).isEmpty());
    assertFalse(registry1.holdsReadyLease(DEV, token1));
    assertFalse(registry1.hasActiveLeaseToken(DEV, token1));
  }

  /** 测试意图：验证 CONNECTING/READY/DISCONNECTED 生命周期事件由推进状态的同一条围栏语句原子追加。 */
  @Test
  void lifecycleEventsAreAppendedAtomicallyAlongStatusTransitions() {
    LeaseBindResult r1 = tryAcquire(registry1, DEV, DEV_TOKEN, LEASE_DURATION);
    UUID token = assertInstanceOf(LeaseBindResult.Acquired.class, r1).leaseToken();

    EnvironmentConnection connecting = registry1.find(DEV).orElseThrow();
    assertEquals(List.of(EnvironmentEventType.CONNECTING), eventTypes(connecting.recentEvents()));
    assertEquals(EnvironmentEventLevel.INFO, connecting.recentEvents().get(0).level());

    assertTrue(registry1.markReady(DEV, token, CAPABILITIES, LEASE_DURATION));
    assertTrue(registry1.disconnect(DEV, token, LEASE_DURATION));
    EnvironmentConnection offline = registry1.find(DEV).orElseThrow();
    assertEquals(LiveEnvironmentStatus.CONNECTING, offline.status());
    assertEquals(
        List.of(
            EnvironmentEventType.CONNECTING,
            EnvironmentEventType.READY,
            EnvironmentEventType.DISCONNECTED),
        eventTypes(offline.recentEvents()));
    assertEquals(EnvironmentEventLevel.WARN, offline.recentEvents().get(2).level());
    // 保留事实：断线不清空宿主 metadata 与事件窗口；历史 WARN 事件仍留在窗口内。
    assertNotNull(offline.readyMetadata());
    assertTrue(
        offline.recentEvents().stream().anyMatch(e -> e.level() == EnvironmentEventLevel.WARN));
  }

  /** 测试意图：验证 recent_events 始终是 200 条以内的按时间正序窗口，最旧的先被淘汰。 */
  @Test
  void recentEventsKeepNewestTwoHundred() {
    UUID token = acquireReady(registry1, DEV, DEV_TOKEN);
    for (int index = 0; index < 250; index++) {
      assertTrue(
          registry1.recordEvent(
              DEV,
              token,
              new EnvironmentEvent(
                  Instant.now(),
                  EnvironmentEventLevel.INFO,
                  EnvironmentEventType.READY,
                  "event " + index)));
    }

    List<EnvironmentEvent> events = registry1.find(DEV).orElseThrow().recentEvents();
    assertEquals(EnvironmentConnection.MAX_RECENT_EVENTS, events.size());
    assertEquals("event 50", events.get(0).message());
    assertEquals("event 249", events.get(events.size() - 1).message());
    for (int index = 1; index < events.size(); index++) {
      assertFalse(events.get(index).time().isBefore(events.get(index - 1).time()));
    }
  }

  private LeaseBindResult tryAcquire(
      EnvironmentRegistry registry, EnvironmentId environmentId, String token, Duration duration) {
    return registry.tryAcquire(
        environmentId,
        token,
        DAEMON_INSTANCE_ID,
        DAEMON_PUBLIC_KEY,
        registry.routeGeneration(environmentId).orElse(null),
        duration);
  }

  private UUID acquireReady(
      EnvironmentRegistry registry, EnvironmentId environmentId, String token) {
    LeaseBindResult bound = tryAcquire(registry, environmentId, token, LEASE_DURATION);
    UUID leaseToken = assertInstanceOf(LeaseBindResult.Acquired.class, bound).leaseToken();
    assertTrue(registry.markReady(environmentId, leaseToken, CAPABILITIES, LEASE_DURATION));
    return leaseToken;
  }

  private static List<EnvironmentEventType> eventTypes(List<EnvironmentEvent> events) {
    return events.stream().map(EnvironmentEvent::type).toList();
  }
}
