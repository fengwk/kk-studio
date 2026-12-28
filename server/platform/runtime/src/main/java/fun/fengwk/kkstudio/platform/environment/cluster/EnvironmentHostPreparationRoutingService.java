package fun.fengwk.kkstudio.platform.environment.cluster;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Routes bounded, read-only queries to one current READY owner without holding a transaction. */
public class EnvironmentHostPreparationRoutingService implements EnvironmentHostQueries {

  private final EnvironmentHostRoutes routes;
  private final EnvironmentHostPreparationAdapter local;
  private final NodeRpc rpc;

  public EnvironmentHostPreparationRoutingService(
      EnvironmentHostRoutes routes, EnvironmentHostPreparationAdapter local, NodeRpc rpc) {
    this.routes = routes;
    this.local = local;
    this.rpc = rpc;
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
        route -> {
          if (route.local()) {
            return local.directory(stamp, cwd, use);
          }
          var request =
              new EnvironmentNodeRpc.DirectoryRequest(
                  stamp.environmentId().value(), stamp.daemonInstanceId(), cwd, use);
          return call(route, EnvironmentNodeRpc.DIRECTORY, request, directoryTimeout(use));
        });
  }

  @Override
  public HostDirectoryPage directories(HostStamp stamp, HostDirectoryQuery input) {
    return onOwner(
        stamp,
        route -> {
          if (route.local()) {
            return local.directories(stamp, input);
          }
          var request =
              new EnvironmentNodeRpc.DirectoriesRequest(
                  stamp.environmentId().value(), stamp.daemonInstanceId(), input);
          return call(route, EnvironmentNodeRpc.DIRECTORIES, request, Duration.ofSeconds(17));
        });
  }

  @Override
  public HostAgentContext agentContext(
      HostStamp stamp,
      String cwd,
      List<UUID> skillIds,
      List<String> builtinAgentsMdPaths,
      boolean skillsOnly,
      boolean useProjectSkills) {
    return onOwner(
        stamp,
        route -> {
          if (route.local()) {
            return local.agentContext(
                stamp, cwd, skillIds, builtinAgentsMdPaths, skillsOnly, useProjectSkills);
          }
          var request =
              new EnvironmentNodeRpc.AgentContextRequest(
                  stamp.environmentId().value(),
                  stamp.daemonInstanceId(),
                  cwd,
                  skillIds,
                  builtinAgentsMdPaths,
                  skillsOnly,
                  useProjectSkills);
          return call(route, EnvironmentNodeRpc.AGENT_CONTEXT, request, Duration.ofSeconds(17));
        });
  }

  @Override
  public RuntimeProbe runtime(HostStamp stamp, String runtime) {
    return onOwner(
        stamp,
        route -> {
          if (route.local()) {
            return local.runtime(stamp, runtime);
          }
          var request =
              new EnvironmentNodeRpc.LocalRuntimeRequest(
                  stamp.environmentId().value(), stamp.daemonInstanceId(), runtime);
          EnvironmentNodeRpc.RuntimeResponse result =
              call(route, EnvironmentNodeRpc.LOCAL_RUNTIME, request, Duration.ofSeconds(7));
          if (result.version() == null
              || result.steer() == null
              || (result.supported() && result.version().isBlank())) {
            throw unavailable("Environment owner returned invalid Local runtime evidence");
          }
          return result.supported()
              ? new RuntimeProbe.Available(
                  result.version(),
                  result.answer(),
                  result.approvals(),
                  result.compact(),
                  result.nativeAgent(),
                  result.steer())
              : new RuntimeProbe.Unsupported();
        });
  }

  @Override
  public List<EnvironmentLocalRuntimeDTO> localRuntimes(HostStamp stamp) {
    return onOwner(
        stamp,
        route -> {
          if (route.local()) {
            return local.localRuntimes(stamp);
          }
          var request =
              new EnvironmentNodeRpc.LocalRuntimesRequest(
                  stamp.environmentId().value(), stamp.daemonInstanceId());
          EnvironmentNodeRpc.LocalRuntimesResponse result =
              call(route, EnvironmentNodeRpc.LOCAL_RUNTIMES, request, Duration.ofSeconds(30));
          if (result == null || result.runtimes() == null) {
            throw unavailable("Environment owner returned invalid Local runtime results");
          }
          return List.copyOf(result.runtimes());
        });
  }

  @Override
  public LocalModelList localModels(HostStamp stamp, String runtime, String cwd) {
    return onOwner(
        stamp,
        route -> {
          if (route.local()) {
            return local.localModels(stamp, runtime, cwd);
          }
          var request =
              new EnvironmentNodeRpc.LocalModelsRequest(
                  stamp.environmentId().value(), stamp.daemonInstanceId(), runtime, cwd);
          EnvironmentNodeRpc.LocalModelsResponse result =
              call(route, EnvironmentNodeRpc.LOCAL_MODELS, request, Duration.ofSeconds(17));
          LocalModelList models;
          try {
            models = result.toProtocol();
          } catch (RuntimeException malformed) {
            throw unavailable("Environment owner returned invalid Local model listing", malformed);
          }
          if (models.getKind() == LocalModelList.Kind.KIND_UNSPECIFIED
              || models.getKind() == LocalModelList.Kind.UNRECOGNIZED) {
            throw unavailable("Environment owner returned invalid Local model listing");
          }
          return models;
        });
  }

  @Override
  public LocalInventoryResult inventory(HostStamp stamp, String runtime, String cwd, String kind) {
    return onOwner(
        stamp,
        route -> {
          if (route.local()) {
            return local.inventory(stamp, runtime, cwd, kind);
          }
          var request =
              new EnvironmentNodeRpc.LocalInventoryRequest(
                  stamp.environmentId().value(), stamp.daemonInstanceId(), runtime, cwd, kind);
          EnvironmentNodeRpc.LocalInventoryResponse result =
              call(route, EnvironmentNodeRpc.LOCAL_INVENTORY, request, Duration.ofSeconds(17));
          LocalInventoryResult inventory;
          try {
            inventory = result.toProtocol();
          } catch (RuntimeException malformed) {
            throw unavailable("Environment owner returned invalid Local inventory", malformed);
          }
          if (inventory.getKind() == LocalInventoryResult.Kind.KIND_UNSPECIFIED
              || inventory.getKind() == LocalInventoryResult.Kind.UNRECOGNIZED) {
            throw unavailable("Environment owner returned invalid Local inventory");
          }
          return inventory;
        });
  }

  private <T> T onOwner(HostStamp stamp, HostQuery<T> query) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Host preparation must run outside a transaction scope");
    }
    ClusterOwnerRoute route = routes.route(stamp);
    T value = query.apply(route);
    if (route.local()) {
      routes.requireLocal(stamp);
    } else {
      routes.requireCurrent(stamp);
    }
    return value;
  }

  private <Q, R> R call(
      ClusterOwnerRoute route, NodeRpc.Procedure<Q, R> procedure, Q request, Duration timeout) {
    try {
      return rpc.call(route.nodeInstanceId(), procedure, request, timeout);
    } catch (NodeRpc.Failure failure) {
      throw mapFailure(failure);
    } catch (NodeRpc.Unavailable failure) {
      throw unavailable("Host preparation owner is unavailable", failure);
    } catch (IOException failure) {
      throw unavailable("Host preparation owner is unavailable", failure);
    }
  }

  private static RuntimeException mapFailure(NodeRpc.Failure failure) {
    if (EnvironmentHostQueries.HOST_PREPARATION_STALE.equals(failure.code())) {
      return EnvironmentHostQueries.stale("Host preparation route changed");
    }
    if ("HOST_CWD_PROBE_FAILED".equals(failure.code())) {
      return DomainException.unavailable("HOST_CWD_PROBE_FAILED", "Host directory probe failed");
    }
    if ("AGENT_CONTEXT_UNAVAILABLE".equals(failure.code())) {
      return DomainException.unavailable(
          "AGENT_CONTEXT_UNAVAILABLE",
          "Could not read Agent context from the selected Environment");
    }
    return unavailable("Host preparation owner rejected the query");
  }

  private static Duration directoryTimeout(DirectoryUse use) {
    return Duration.ofSeconds(use == DirectoryUse.FORK ? 17 : 12);
  }

  private static DomainException unavailable(String detail) {
    return EnvironmentHostQueries.unavailable(detail);
  }

  private static DomainException unavailable(String detail, Throwable cause) {
    return EnvironmentHostQueries.unavailable(detail, cause);
  }

  @FunctionalInterface
  private interface HostQuery<T> {
    T apply(ClusterOwnerRoute route);
  }
}
