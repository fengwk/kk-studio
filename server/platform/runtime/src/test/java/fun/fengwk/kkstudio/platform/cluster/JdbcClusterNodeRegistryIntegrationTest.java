package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;

/** 意图：本节点注册、续约与缺失行检测只改 {@code cluster_node} 自身租约事实，行为依据数据库现在时。 */
class JdbcClusterNodeRegistryIntegrationTest extends PostgresSchemaSupport {

  private static final UUID NODE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final String SECRET = "test-cluster-secret-0123456789abcdef";

  private JdbcClient jdbcClient;
  private Connection physical;

  @AfterEach
  void releaseConnection() throws SQLException {
    if (physical != null) {
      physical.close();
      assertTrue(physical.isClosed());
    }
  }

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    }
    physical = newConnection();
    SingleConnectionDataSource dataSource = new SingleConnectionDataSource(physical, true);
    this.jdbcClient = JdbcClient.create(dataSource);
  }

  private JdbcClusterNodeRegistry registry(UUID localNodeId, String secret) {
    ClusterProperties properties = new ClusterProperties();
    properties.setInternalUrl("https://node-a.internal:8443");
    properties.setSecret(secret);
    return new JdbcClusterNodeRegistry(jdbcClient, localNodeId, properties);
  }

  @Test
  void registrationAndHeartbeatRefreshTheLocalNodeLease() {
    JdbcClusterNodeRegistry registry = registry(NODE_A, SECRET);
    registry.registerLocalNode(URI.create("https://node-a.internal:8443"), Duration.ofSeconds(60));

    Integer registered =
        jdbcClient
            .sql("select count(*) from cluster_node where id = ? and internal_url = ?")
            .params(NODE_A, "https://node-a.internal:8443")
            .query(Integer.class)
            .single();
    assertEquals(1, registered);
    assertTrue(registry.heartbeatLocalNode(Duration.ofSeconds(60)));

    jdbcClient.sql("delete from cluster_node where id = ?").params(NODE_A).update();
    assertFalse(registry.heartbeatLocalNode(Duration.ofSeconds(60)));
  }
}
