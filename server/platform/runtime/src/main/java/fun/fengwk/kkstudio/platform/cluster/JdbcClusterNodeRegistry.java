package fun.fengwk.kkstudio.platform.cluster;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 基于 PostgreSQL {@code cluster_node} 注册表的 {@link ClusterNodeRegistry}：维护本节点可达 origin 与租约控制元数据。
 *
 * <p>已登记的 origin 只接受经证书校验的 https：内部 HMAC 不覆盖请求正文，明文 http 下的正文可被中间人读取或改写，因此非 https 的注册行不产生任何路由。写入方的
 * {@code internal-url} 由 {@link ClusterProperties} 在属性绑定时校验，注册行与配置因此共用同一条 scheme 规则。
 *
 * <p>{@link #registerLocalNode} 与 {@link #heartbeatLocalNode} 由本节点生命周期驱动，同一 {@code nodeInstanceId}
 * 单调续约。 过期节点只按自身租约回收，环境连接行保留，节点重新登记后未过期连接立即恢复路由。
 */
public class JdbcClusterNodeRegistry implements ClusterNodeRegistry {

  /** 本节点注册/续约：同一 instanceId upsert，internal_url 与租约一起刷新。 */
  private static final String REGISTER_SQL =
      """
      insert into cluster_node (id, internal_url, lease_until, updated_at)
      values (:instanceId, :internalUrl,
          statement_timestamp() + (:leaseMillis * interval '1 millisecond'),
          statement_timestamp())
      on conflict (id) do update
      set internal_url = excluded.internal_url,
          lease_until = excluded.lease_until,
          updated_at = excluded.updated_at
      """;

  /** 指定节点仍有效租约时返回其注册的内部 origin；过期、缺失或未配置共享秘密都不可用。 */
  private static final String LIVE_NODE_ORIGIN_SQL =
      """
      select internal_url
      from cluster_node
      where id = :instanceId
        and lease_until > statement_timestamp()
      """;

  /** 仅推进本节点注册行的 updated_at 与 lease_until，不改动 origin。 */
  private static final String HEARTBEAT_SQL =
      """
      update cluster_node
      set updated_at = statement_timestamp(),
          lease_until = statement_timestamp() + (:leaseMillis * interval '1 millisecond')
      where id = :instanceId
      """;

  private static final String REAP_SQL =
      """
      with candidates as (
          select n.id
          from cluster_node n
          where n.lease_until < statement_timestamp() - (:graceMillis * interval '1 millisecond')
          order by n.lease_until, n.id
          limit 128
          for update of n skip locked
      )
      delete from cluster_node n
      using candidates
      where n.id = candidates.id
        and n.lease_until < statement_timestamp() - (:graceMillis * interval '1 millisecond')
      """;

  private final JdbcClient jdbcClient;
  private final UUID localNodeId;
  private final ClusterProperties properties;

  public JdbcClusterNodeRegistry(
      JdbcClient jdbcClient, UUID localNodeId, ClusterProperties properties) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    this.localNodeId = Objects.requireNonNull(localNodeId, "localNodeId");
    this.properties = Objects.requireNonNull(properties, "properties");
  }

  @Override
  public Optional<URI> liveInternalOrigin(UUID nodeInstanceId) {
    if (nodeInstanceId == null || !properties.remoteRoutingConfigured()) {
      return Optional.empty();
    }
    List<String> origins =
        jdbcClient
            .sql(LIVE_NODE_ORIGIN_SQL)
            .param("instanceId", nodeInstanceId)
            .query(String.class)
            .list();
    if (origins.isEmpty() || origins.getFirst() == null) {
      return Optional.empty();
    }
    return ClusterOwnerRoute.parseInternalOrigin(origins.getFirst());
  }

  /** 以当前时间建立/刷新本节点注册行；只有多节点配置存在时由生命周期调用。 */
  public void registerLocalNode(URI internalOrigin, Duration lease) {
    Objects.requireNonNull(internalOrigin, "internalOrigin");
    Objects.requireNonNull(lease, "lease");
    jdbcClient
        .sql(REGISTER_SQL)
        .param("instanceId", localNodeId)
        .param("internalUrl", internalOrigin.toString())
        .param("leaseMillis", lease.toMillis())
        .update();
  }

  /**
   * 续约本节点注册行。
   *
   * @return 命中本节点注册行并更新 1 行返回 true；注册行缺失返回 false，调用方应重新注册
   */
  public boolean heartbeatLocalNode(Duration lease) {
    Objects.requireNonNull(lease, "lease");
    return jdbcClient
            .sql(HEARTBEAT_SQL)
            .param("leaseMillis", lease.toMillis())
            .param("instanceId", localNodeId)
            .update()
        > 0;
  }

  void unregisterLocalNode() {
    jdbcClient
        .sql("delete from cluster_node where id = :instanceId")
        .param("instanceId", localNodeId)
        .update();
  }

  void setReapStatementTimeout() {
    jdbcClient.sql("set local statement_timeout = '1s'").update();
  }

  /** 仅在回收事务中调用：只按节点自身租约回收。连接行不删除也不锁定；节点恢复心跳时按同一 ID 重新登记，未过期连接随即恢复路由。 */
  int reapExpiredNodes(Duration grace) {
    return jdbcClient.sql(REAP_SQL).param("graceMillis", grace.toMillis()).update();
  }
}
