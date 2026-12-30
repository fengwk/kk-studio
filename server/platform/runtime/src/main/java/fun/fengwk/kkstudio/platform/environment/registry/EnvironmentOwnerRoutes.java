package fun.fengwk.kkstudio.platform.environment.registry;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 按 Environment 当前 {@code environment_connection} 的 owner/lease 快照解析 owner 路由。
 *
 * <p>路由判定完全在数据库现在时进行：只有 READY 且租约未过期的连接行才参与 READY 路由，runtime 快照读取允许 CONNECTING 与 READY
 * 的有效租约；连接所属账号必须仍启用且授权代次与连接行冻结值一致。远端 owner 还必须存在未过期的 {@code cluster_node}
 * 注册行且本节点已配置共享秘密。缺失注册、过期注册、本节点缺少秘密或内部地址非法一律返回空，绝不从请求 Host 推断地址。
 */
public class EnvironmentOwnerRoutes {

  /**
   * 现有连接行的 owner/lease 快照左连远端 owner 的注册行。
   *
   * <p>所有时间判定都下推到数据库现在时（{@code statement_timestamp()}），避免本进程时钟与数据库时钟偏移导致误判： {@code local_owner} 与
   * {@code node_usable} 直接由数据库表达式计算。过期连接与过期注册都不会被选中。
   */
  private static final String ROUTE_SQL = routeSql("c.status = 'READY'");

  private static final String RUNTIME_ROUTE_SQL = routeSql("c.status in ('CONNECTING', 'READY')");

  private final JdbcClient jdbcClient;
  private final UUID localNodeId;
  private final ClusterProperties properties;

  public EnvironmentOwnerRoutes(
      JdbcClient jdbcClient, UUID localNodeId, ClusterProperties properties) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    this.localNodeId = Objects.requireNonNull(localNodeId, "localNodeId");
    this.properties = Objects.requireNonNull(properties, "properties");
  }

  /** 返回当前可单跳交付该 Environment IDE 元数据的 owner 路由；不可路由时返回空。 */
  public Optional<ClusterOwnerRoute> route(EnvironmentId environmentId) {
    return route(environmentId, ROUTE_SQL);
  }

  /** 返回当前可读取运行快照的 owner 路由；允许 CONNECTING 的有效租约，不能用于执行或 IDE 路由。 */
  public Optional<ClusterOwnerRoute> runtimeRoute(EnvironmentId environmentId) {
    return route(environmentId, RUNTIME_ROUTE_SQL);
  }

  /** The original Daemon lease can outlive a transient loss of its node's RPC route. */
  public boolean hasLiveLease(EnvironmentId environmentId, UUID owner, UUID daemonInstanceId) {
    return jdbcClient
        .sql(
            """
            select exists (
                select 1 from environment_connection
                where environment_id = :environmentId and cluster_node_id = :owner
                  and daemon_instance_id = :daemonInstanceId
                  and lease_until > statement_timestamp()
            )
            """)
        .param("environmentId", environmentId.value())
        .param("owner", owner)
        .param("daemonInstanceId", daemonInstanceId)
        .query(Boolean.class)
        .single();
  }

  private Optional<ClusterOwnerRoute> route(EnvironmentId environmentId, String sql) {
    if (environmentId == null) {
      return Optional.empty();
    }
    List<OwnerRow> rows =
        jdbcClient
            .sql(sql)
            .param("localNodeId", localNodeId)
            .param("environmentId", environmentId.value())
            .query(OwnerRowMapper.INSTANCE)
            .list();
    if (rows.isEmpty()) {
      return Optional.empty();
    }
    OwnerRow row = rows.get(0);
    if (row.localOwner()) {
      // 本地路由同样由连接行 READY/有效租约确认，不因本节点身份绕过。
      return Optional.of(ClusterOwnerRoute.local(localNodeId));
    }
    if (!properties.remoteRoutingConfigured()) {
      // 缺少共享秘密时无法对远端签名，明确不可用，绝不回退到请求 Host。
      return Optional.empty();
    }
    if (!Boolean.TRUE.equals(row.nodeUsable()) || row.internalUrl() == null) {
      return Optional.empty();
    }
    return ClusterOwnerRoute.parseInternalOrigin(row.internalUrl())
        .map(ignored -> ClusterOwnerRoute.remote(row.ownerNodeId()));
  }

  private static String routeSql(String statusFilter) {
    return """
        select c.cluster_node_id as cluster_node_id,
               (c.cluster_node_id = :localNodeId) as local_owner,
               n.internal_url as internal_url,
               (n.lease_until > statement_timestamp()) as node_usable
        from environment_connection c
        left join cluster_node n on n.id = c.cluster_node_id
        where c.environment_id = :environmentId
          and %s
          and c.lease_until > statement_timestamp()
          and %s
        """
        .formatted(statusFilter, EnvironmentRouteOwnerSql.eligible("c"));
  }

  private record OwnerRow(
      UUID ownerNodeId, boolean localOwner, String internalUrl, Boolean nodeUsable) {}

  private static final class OwnerRowMapper implements RowMapper<OwnerRow> {

    private static final OwnerRowMapper INSTANCE = new OwnerRowMapper();

    @Override
    public OwnerRow mapRow(ResultSet rs, int rowNum) throws SQLException {
      UUID owner = rs.getObject("cluster_node_id", UUID.class);
      boolean localOwner = rs.getBoolean("local_owner");
      String internalUrl = rs.getString("internal_url");
      Boolean nodeUsable = (Boolean) rs.getObject("node_usable");
      return new OwnerRow(owner, localOwner, internalUrl, nodeUsable);
    }
  }
}
