package fun.fengwk.kkstudio.platform.environment.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * 意图：跨节点路由必须严格依据数据库现在时的 owner/lease 快照与 {@code cluster_node} 注册表，陈旧 owner、无 READY、过期注册、缺失注册
 * 或本节点缺少共享秘密都不得被路由；本地路由也须由连接行 READY + 未过期租约确认。
 */
class EnvironmentOwnerRoutesPostgresIntegrationTest extends PostgresSchemaSupport {

  private static final EnvironmentId ENV = EnvironmentId.parse("1");
  private static final UUID NODE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID NODE_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final String SECRET = "test-cluster-secret-0123456789abcdef";
  private static final String NODE_B_URL = "https://node-b.internal:8443";
  private static final Instant NOW = Instant.now();

  private JdbcClient jdbcClient;

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    }
    SingleConnectionDataSource dataSource =
        new SingleConnectionDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
    this.jdbcClient = JdbcClient.create(dataSource);
    Long ownerId = EnvironmentTestFixtures.insertOwner(jdbcClient);
    jdbcClient
        .sql(
            "insert into environment (id, owner_user_id, name, description, registration_token_hash, config, version)"
                + " values (?, ?, 'cluster-env', null, repeat('a', 64),"
                + " '{\"bashExecutable\":null,"
                + "\"proxyUrl\":null}'::jsonb, 0)")
        .params(ENV.value(), ownerId)
        .update();
  }

  private EnvironmentOwnerRoutes routes(UUID localNodeId, String secret) {
    ClusterProperties properties = new ClusterProperties();
    properties.setInternalUrl("https://node-a.internal:8443");
    properties.setSecret(secret);
    return new EnvironmentOwnerRoutes(jdbcClient, localNodeId, properties);
  }

  private void seedConnection(UUID owner, String status, String readyMetadata, Instant leaseUntil) {
    jdbcClient
        .sql(
            """
            insert into environment_connection
                (environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
                 daemon_public_key, status, ready_metadata, recent_events, last_seen_at, lease_until)
            values (?, ?, ?, gen_random_uuid(), gen_random_uuid(), decode(repeat('01', 32), 'hex'),
                ?, ?::jsonb, '[]'::jsonb, ?, ?)
            on conflict (environment_id) do update
            set cluster_node_id = excluded.cluster_node_id,
                lease_token = excluded.lease_token,
                daemon_instance_id = excluded.daemon_instance_id,
                route_generation = excluded.route_generation,
                daemon_public_key = excluded.daemon_public_key,
                status = excluded.status,
                ready_metadata = excluded.ready_metadata,
                last_seen_at = excluded.last_seen_at,
                lease_until = excluded.lease_until
            """)
        .params(
            ENV.value(),
            owner,
            UUID.randomUUID(),
            status,
            readyMetadata,
            Timestamp.from(leaseUntil.minusSeconds(5)),
            Timestamp.from(leaseUntil))
        .update();
  }

  private void seedNode(UUID nodeInstanceId, String internalUrl, Instant leaseUntil) {
    jdbcClient
        .sql(
            "insert into cluster_node (id, internal_url, lease_until, updated_at)"
                + " values (?, ?, ?, ?)")
        .params(
            nodeInstanceId,
            internalUrl,
            Timestamp.from(leaseUntil),
            Timestamp.from(leaseUntil.minusSeconds(5)))
        .update();
  }

  @Test
  void localReadyOwnerRoutesLocalButStillRequiresTheLease() {
    seedConnection(NODE_A, "READY", "{}", NOW.plusSeconds(60));

    Optional<ClusterOwnerRoute> route = routes(NODE_A, SECRET).route(ENV);

    assertTrue(route.isPresent());
    assertTrue(route.get().local());
    assertEquals(NODE_A, route.get().nodeInstanceId());
  }

  @Test
  void connectingOwnerHasNoRoute() {
    seedConnection(NODE_A, "CONNECTING", null, NOW.plusSeconds(60));

    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }

  @Test
  void expiredLeaseHasNoRoute() {
    seedConnection(NODE_A, "READY", "{}", NOW.minusSeconds(60));

    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }

  @Test
  void missingConnectionHasNoRoute() {
    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }

  @Test
  void remoteOwnerWithFreshRegistryRoutesRemote() {
    seedConnection(NODE_B, "READY", "{}", NOW.plusSeconds(60));
    seedNode(NODE_B, NODE_B_URL, NOW.plusSeconds(60));

    Optional<ClusterOwnerRoute> route = routes(NODE_A, SECRET).route(ENV);

    assertTrue(route.isPresent());
    assertFalse(route.get().local());
    assertEquals(NODE_B, route.get().nodeInstanceId());
  }

  @Test
  void remoteOwnerWithStaleRegistryHasNoRoute() {
    seedConnection(NODE_B, "READY", "{}", NOW.plusSeconds(60));
    seedNode(NODE_B, NODE_B_URL, NOW.minusSeconds(60));

    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }

  @Test
  void remoteOwnerWithMissingRegistryRowHasNoRoute() {
    seedConnection(NODE_B, "READY", "{}", NOW.plusSeconds(60));

    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }

  @Test
  void daemonLeaseOutlivesMissingNodeRegistrationButNotHandoffOrExpiry() {
    seedConnection(NODE_B, "READY", "{}", NOW.plusSeconds(60));
    UUID daemon =
        jdbcClient
            .sql("select daemon_instance_id from environment_connection where environment_id = ?")
            .param(ENV.value())
            .query(UUID.class)
            .single();
    var routes = routes(NODE_A, SECRET);
    assertTrue(routes.route(ENV).isEmpty());
    assertTrue(routes.hasLiveLease(ENV, NODE_B, daemon));

    jdbcClient
        .sql("update environment_connection set cluster_node_id = ? where environment_id = ?")
        .params(NODE_A, ENV.value())
        .update();
    assertFalse(routes.hasLiveLease(ENV, NODE_B, daemon));
    assertTrue(routes.hasLiveLease(ENV, NODE_A, daemon));

    jdbcClient
        .sql(
            """
        update environment_connection
        set last_seen_at = statement_timestamp() - interval '2 seconds',
            lease_until = statement_timestamp() - interval '1 second'
        where environment_id = ?
        """)
        .param(ENV.value())
        .update();
    assertFalse(routes.hasLiveLease(ENV, NODE_A, daemon));
  }

  @Test
  void remoteOwnerWithoutSharedSecretHasNoRoute() {
    seedConnection(NODE_B, "READY", "{}", NOW.plusSeconds(60));
    seedNode(NODE_B, NODE_B_URL, NOW.plusSeconds(60));

    assertTrue(routes(NODE_A, null).route(ENV).isEmpty());
  }

  @Test
  void remoteOwnerWithMalformedRegistryOriginHasNoRoute() {
    seedConnection(NODE_B, "READY", "{}", NOW.plusSeconds(60));
    seedNode(NODE_B, "ftp://not-http.internal", NOW.plusSeconds(60));

    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }

  /** 已登记的明文 http origin 不产生路由：节点间流量只允许经证书校验的 https。 */
  @Test
  void remoteOwnerWithPlaintextRegistryOriginHasNoRoute() {
    seedConnection(NODE_B, "READY", "{}", NOW.plusSeconds(60));
    seedNode(NODE_B, "http://node-b.internal:8080", NOW.plusSeconds(60));

    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }

  @Test
  void remoteRoutingUsesDatabaseNowInsteadOfProcessClock() {
    jdbcClient
        .sql(
            """
            insert into environment_connection
                (environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
                 daemon_public_key, status, ready_metadata, recent_events, last_seen_at, lease_until)
            values (?, ?, ?, gen_random_uuid(), gen_random_uuid(), decode(repeat('01', 32), 'hex'),
                'READY', '{}'::jsonb, '[]'::jsonb, statement_timestamp(),
                statement_timestamp() + interval '1 hour')
            """)
        .params(ENV.value(), NODE_B, UUID.randomUUID())
        .update();
    jdbcClient
        .sql(
            """
            insert into cluster_node (id, internal_url, lease_until, updated_at)
            values (?, ?, statement_timestamp() + interval '1 hour', statement_timestamp())
            """)
        .params(NODE_B, NODE_B_URL)
        .update();

    Optional<ClusterOwnerRoute> route = routes(NODE_A, SECRET).route(ENV);
    assertTrue(route.isPresent());
    assertFalse(route.get().local());

    // 注册行由数据库现在时判定过期：last_seen_at 同步后移以满足 lease_until > last_seen_at 约束。
    jdbcClient
        .sql(
            "update cluster_node set lease_until = statement_timestamp() - interval '1 hour',"
                + " updated_at = statement_timestamp() - interval '2 hour' where id = ?")
        .params(NODE_B)
        .update();
    assertTrue(routes(NODE_A, SECRET).route(ENV).isEmpty());
  }
}
