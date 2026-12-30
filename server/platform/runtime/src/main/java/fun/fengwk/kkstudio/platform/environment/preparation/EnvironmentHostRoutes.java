package fun.fengwk.kkstudio.platform.environment.preparation;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadataCodec;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRouteOwnerSql;

import java.util.Optional;
import java.util.UUID;

/** One authoritative READY row supplies the transport owner and evidence identity. */
@Component
public final class EnvironmentHostRoutes {
  private static final String READY_HOST =
      """
      from environment_connection
      where environment_id = :environmentId and status = 'READY'
        and lease_until > statement_timestamp() and %s
      """
          .formatted(EnvironmentRouteOwnerSql.eligible("environment_connection"));

  private final JdbcClient jdbc;
  private final ClusterNodeRegistry nodes;
  private final UUID localNode;
  private final DaemonReadyMetadataCodec metadataCodec = new DaemonReadyMetadataCodec();

  EnvironmentHostRoutes(
      JdbcClient jdbc, ClusterNodeRegistry nodes, @Qualifier("nodeInstanceId") UUID localNode) {
    this.jdbc = jdbc;
    this.nodes = nodes;
    this.localNode = localNode;
  }

  public Optional<HostStamp> ready(EnvironmentId environment) {
    return find(environment).map(row -> new HostStamp(environment, row.daemon()));
  }

  public void requireCurrent(HostStamp stamp) {
    requireReady(stamp);
  }

  public void requireLocal(HostStamp stamp) {
    if (!localNode.equals(requireReady(stamp).owner())) {
      throw EnvironmentHostQueries.stale("This node is no longer the Environment owner");
    }
  }

  public ClusterOwnerRoute route(HostStamp stamp) {
    UUID owner = requireReady(stamp).owner();
    if (localNode.equals(owner)) {
      return ClusterOwnerRoute.local(owner);
    }
    try {
      return nodes
          .liveInternalOrigin(owner)
          .map(ignored -> ClusterOwnerRoute.remote(owner))
          .orElseThrow(
              () -> EnvironmentHostQueries.unavailable("Current Environment owner is unavailable"));
    } catch (DataAccessException error) {
      throw EnvironmentHostQueries.unavailable("Cannot resolve Environment owner", error);
    }
  }

  public DaemonOperatingSystem operatingSystem(HostStamp stamp) {
    try {
      return jdbc.sql(
              "select ready_metadata " + READY_HOST + " and daemon_instance_id = :daemonInstanceId")
          .param("environmentId", stamp.environmentId().value())
          .param("daemonInstanceId", stamp.daemonInstanceId())
          .query(String.class)
          .optional()
          .map(metadataCodec::decode)
          .map(metadata -> metadata.hostInfo().operatingSystem())
          .orElseThrow(() -> EnvironmentHostQueries.stale("Environment is no longer READY"));
    } catch (DataAccessException error) {
      throw EnvironmentHostQueries.unavailable("Cannot read READY Environment metadata", error);
    }
  }

  private ReadyHost requireReady(HostStamp stamp) {
    return find(stamp.environmentId())
        .filter(row -> row.daemon().equals(stamp.daemonInstanceId()))
        .orElseThrow(
            () -> EnvironmentHostQueries.stale("Prepared Environment host is no longer READY"));
  }

  private Optional<ReadyHost> find(EnvironmentId environment) {
    try {
      return jdbc.sql("select cluster_node_id, daemon_instance_id " + READY_HOST)
          .param("environmentId", environment.value())
          .query(
              (rs, row) ->
                  new ReadyHost(
                      rs.getObject("cluster_node_id", UUID.class),
                      rs.getObject("daemon_instance_id", UUID.class)))
          .optional();
    } catch (DataAccessException error) {
      throw EnvironmentHostQueries.unavailable("Cannot verify READY Environment host", error);
    }
  }

  private record ReadyHost(UUID owner, UUID daemon) {}
}
