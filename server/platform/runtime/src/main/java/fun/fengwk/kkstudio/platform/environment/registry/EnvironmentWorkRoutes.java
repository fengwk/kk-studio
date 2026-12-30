package fun.fengwk.kkstudio.platform.environment.registry;

import fun.fengwk.kkstudio.work.DurableWorkJdbc;
import fun.fengwk.kkstudio.work.ServiceableRoutes;

import java.util.UUID;

/** 环境路由适配器：在 Work claim 使用的同一连接和事务上读取本节点可服务的 READY 环境 ID，作为不透明路由键提供。 */
public final class EnvironmentWorkRoutes implements ServiceableRoutes {
  private final DurableWorkJdbc jdbc;
  private final UUID clusterNodeId;

  public EnvironmentWorkRoutes(DurableWorkJdbc jdbc, UUID clusterNodeId) {
    this.jdbc = jdbc;
    this.clusterNodeId = clusterNodeId;
  }

  @Override
  public Long[] find() {
    return jdbc.queryOne(
            "select coalesce(array_agg(ec.environment_id), '{}'::bigint[]) from environment_connection ec"
                + " where ec.cluster_node_id = cast(? as uuid) and ec.status = 'READY'"
                + " and ec.lease_until > statement_timestamp() and "
                + EnvironmentRouteOwnerSql.eligible("ec"),
            (rs, row) -> (Long[]) rs.getArray(1).getArray(),
            clusterNodeId)
        .orElseThrow();
  }
}
