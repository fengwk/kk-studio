package fun.fengwk.kkstudio.web.environment.cluster;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.harness.task.HostAgentContext;

import java.util.List;
import java.util.Optional;

/**
 * Resolves and routes bounded queries to one current READY owner.
 *
 * <p>Host I/O can wait seconds on the Daemon or the owner node, so it runs outside every Spring
 * transaction scope. Any active scope, including an empty one, keeps the first pooled connection
 * checked out until the scope ends, while the owner's Daemon control reader needs that pool to
 * deliver the reply.
 */
@Service
public class EnvironmentHostPreparationRoutingService implements EnvironmentHostQueries {

  private final EnvironmentHostRoutes routes;
  private final EnvironmentHostPreparationAdapter local;
  private final EnvironmentHostPreparationOwnerClient remote;

  public EnvironmentHostPreparationRoutingService(
      EnvironmentHostRoutes routes,
      EnvironmentHostPreparationAdapter local,
      EnvironmentHostPreparationOwnerClient remote) {
    this.routes = routes;
    this.local = local;
    this.remote = remote;
  }

  @Override
  public Optional<HostStamp> ready(EnvironmentId environmentId) {
    return routes.ready(environmentId);
  }

  @Override
  public void requireCurrent(HostStamp stamp) {
    routes.requireCurrent(stamp);
  }

  @Override
  public boolean directory(HostStamp stamp, String cwd, DirectoryUse use) {
    return onOwner(
        stamp,
        (route) ->
            route.local()
                ? local.directory(stamp, cwd, use)
                : remote.directory(
                    route, stamp.environmentId(), stamp.daemonInstanceId(), cwd, use));
  }

  @Override
  public HostDirectoryPage directories(HostStamp stamp, HostDirectoryQuery input) {
    return onOwner(
        stamp,
        route ->
            route.local()
                ? local.directories(stamp, input)
                : remote.directories(
                    route, stamp.environmentId(), stamp.daemonInstanceId(), input));
  }

  @Override
  public HostAgentContext agentContext(
      HostStamp stamp, String cwd, List<String> skillNames, String builtinAgentsMdPath) {
    return onOwner(
        stamp,
        route ->
            route.local()
                ? local.agentContext(stamp, cwd, skillNames, builtinAgentsMdPath)
                : remote.agentContext(
                    route,
                    stamp.environmentId(),
                    stamp.daemonInstanceId(),
                    cwd,
                    skillNames,
                    builtinAgentsMdPath));
  }

  @Override
  public RuntimeProbe runtime(HostStamp stamp, String runtime) {
    return onOwner(
        stamp,
        route ->
            route.local()
                ? local.runtime(stamp, runtime)
                : remote.runtime(route, stamp.environmentId(), stamp.daemonInstanceId(), runtime));
  }

  private <T> T onOwner(HostStamp stamp, Query<T> query) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Host preparation must run outside a transaction scope");
    }
    var route = routes.route(stamp);
    T value = query.apply(route);
    if (route.local()) {
      routes.requireLocal(stamp);
    } else {
      routes.requireCurrent(stamp);
    }
    return value;
  }

  @FunctionalInterface
  private interface Query<T> {
    T apply(ClusterOwnerRoute route);
  }
}
