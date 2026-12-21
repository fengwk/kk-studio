package fun.fengwk.kkstudio.platform.environment.registry;

import fun.fengwk.kkstudio.work.DurableWorkJdbc;
import fun.fengwk.kkstudio.work.ServiceableEnvironments;

import java.util.UUID;

/** 在 Work claim 使用的同一连接和事务上读取可服务的 READY 路由。 */
public final class EnvironmentWorkRoutes implements ServiceableEnvironments {
  private final DurableWorkJdbc jdbc;
  private final UUID clusterNodeId;

  public EnvironmentWorkRoutes(DurableWorkJdbc jdbc, UUID clusterNodeId) {
    this.jdbc = jdbc;
    this.clusterNodeId = clusterNodeId;
  }

  @Override
  public UUID[] find() {
    return jdbc.queryOne(
            "select coalesce(array_agg(ec.environment_id), '{}'::uuid[]) from environment_connection ec"
                + " where ec.cluster_node_id = cast(? as uuid) and ec.status = 'READY'"
                + " and ec.lease_until > statement_timestamp() and "
                + EnvironmentRouteOwnerSql.eligible("ec"),
            (rs, row) -> (UUID[]) rs.getArray(1).getArray(),
            clusterNodeId)
        .orElseThrow();
  }
}
