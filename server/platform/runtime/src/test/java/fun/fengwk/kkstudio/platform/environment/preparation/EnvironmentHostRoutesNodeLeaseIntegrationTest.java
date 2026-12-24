package fun.fengwk.kkstudio.platform.environment.preparation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/** 真实 PostgreSQL：远端宿主路由按节点租约可用性裁决，本机路由只依赖当前连接租约。 */
class EnvironmentHostRoutesNodeLeaseIntegrationTest extends PostgresSchemaSupport {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID NODE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID NODE_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID DAEMON = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
  private static final String SECRET = "test-cluster-secret-0123456789abcdef";
  private static final String NODE_B_URL = "https://node-b.internal:8443";
  private static final Instant NOW = Instant.now();

  private JdbcClient jdbc;
  private EnvironmentHostRoutes routes;

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    }
    SingleConnectionDataSource dataSource =
        new SingleConnectionDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
    jdbc = JdbcClient.create(dataSource);
    UUID ownerId = EnvironmentTestFixtures.insertOwner(jdbc);
    jdbc.sql(
            "insert into environment (id, owner_user_id, name, description, registration_token_hash, config, version)"
                + " values (?, ?, 'host-route-env', null, repeat('a', 64), '{}'::jsonb, 0)")
        .params(ENV.value(), ownerId)
        .update();
    ClusterProperties properties = new ClusterProperties();
    properties.setInternalUrl("https://node-a.internal:8443");
    properties.setSecret(SECRET);
    ClusterNodeRegistry registry = new JdbcClusterNodeRegistry(jdbc, NODE_A, properties);
    routes = new EnvironmentHostRoutes(jdbc, registry, null, NODE_A);
  }

  @Test
  void remoteHostRouteFollowsNodeLeaseAndLocalRouteFollowsConnectionLease() {
    seedConnection(NODE_B, NOW.plusSeconds(60));
    seedNode(NODE_B, NOW.minusSeconds(60));
    HostStamp stamp = routes.ready(ENV).orElseThrow();
    assertEquals(DAEMON, stamp.daemonInstanceId());

    assertThrows(DomainException.class, () -> routes.route(stamp));

    jdbc.sql("delete from cluster_node where id = ?").param(NODE_B).update();
    assertThrows(DomainException.class, () -> routes.route(stamp));

    seedNode(NODE_B, NOW.plusSeconds(60));
    ClusterOwnerRoute remote = routes.route(stamp);
    assertFalse(remote.local());
    assertEquals(NODE_B, remote.nodeInstanceId());
    assertEquals(URI.create(NODE_B_URL), remote.internalUrl());

    jdbc.sql("update environment_connection set cluster_node_id = ? where environment_id = ?")
        .params(NODE_A, ENV.value())
        .update();
    ClusterOwnerRoute local = routes.route(stamp);
    assertTrue(local.local());
    assertEquals(NODE_A, local.nodeInstanceId());
  }

  private void seedConnection(UUID owner, Instant leaseUntil) {
    jdbc.sql(
            """
            insert into environment_connection
                (environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
                 daemon_public_key, status, ready_metadata, recent_events, last_seen_at, lease_until)
            values (?, ?, gen_random_uuid(), ?, gen_random_uuid(), decode(repeat('01', 32), 'hex'),
                'READY', '{}'::jsonb, '[]'::jsonb, ?, ?)
            """)
        .params(
            ENV.value(),
            owner,
            DAEMON,
            Timestamp.from(leaseUntil.minusSeconds(5)),
            Timestamp.from(leaseUntil))
        .update();
  }

  private void seedNode(UUID nodeInstanceId, Instant leaseUntil) {
    jdbc.sql(
            "insert into cluster_node (id, internal_url, lease_until, updated_at)"
                + " values (?, ?, ?, ?)")
        .params(
            nodeInstanceId,
            NODE_B_URL,
            Timestamp.from(leaseUntil),
            Timestamp.from(leaseUntil.minusSeconds(5)))
        .update();
  }
}
