package fun.fengwk.kkstudio.web.environment.cluster;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;
import fun.fengwk.kkstudio.platform.harness.task.HostAgentContext;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Registers the local owner handlers for typed Environment RPC procedures. */
@Component
final class EnvironmentNodeRpcHandler {

  private final EnvironmentUpdateService updates;
  private final ClusterNodeRegistry nodes;
  private final EnvironmentHostRoutes hostRoutes;
  private final EnvironmentHostPreparationAdapter host;

  EnvironmentNodeRpcHandler(
      NodeRpc rpc,
      EnvironmentUpdateService updates,
      ClusterNodeRegistry nodes,
      EnvironmentHostRoutes hostRoutes,
      EnvironmentHostPreparationAdapter host) {
    this.updates = updates;
    this.nodes = nodes;
    this.hostRoutes = hostRoutes;
    this.host = host;
    rpc.register(EnvironmentNodeRpc.RUNTIME_STATUS, (peer, request) -> runtimeStatus(request));
    rpc.register(EnvironmentNodeRpc.START_UPDATE, (peer, request) -> startUpdate(request));
    rpc.register(EnvironmentNodeRpc.DIRECTORY, (peer, request) -> directory(request));
    rpc.register(EnvironmentNodeRpc.DIRECTORIES, (peer, request) -> directories(request));
    rpc.register(EnvironmentNodeRpc.AGENT_CONTEXT, (peer, request) -> agentContext(request));
    rpc.register(EnvironmentNodeRpc.LOCAL_RUNTIME, (peer, request) -> localRuntime(request));
    rpc.register(EnvironmentNodeRpc.LOCAL_MODELS, (peer, request) -> localModels(request));
  }

  EnvironmentRuntimeStatusDTO runtimeStatus(EnvironmentNodeRpc.EnvironmentRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          EnvironmentId environment = requireEnvironment(request.environmentId());
          requireLocal(nodes.runtimeRoute(environment), "runtime");
          return updates.runtimeStatus(environment);
        });
  }

  EnvironmentUpdateStartDTO startUpdate(EnvironmentNodeRpc.EnvironmentRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          EnvironmentId environment = requireEnvironment(request.environmentId());
          requireLocal(nodes.route(environment), "READY owner");
          return updates.startUpdate(environment);
        });
  }

  Boolean directory(EnvironmentNodeRpc.DirectoryRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          validateDirectory(request.cwd(), request.use());
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          boolean result = host.directory(stamp, request.cwd(), request.use());
          hostRoutes.requireLocal(stamp);
          return result;
        });
  }

  HostDirectoryPage directories(EnvironmentNodeRpc.DirectoriesRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          if (request.query() == null) {
            throw DomainException.validation("request", "Directory query is required");
          }
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          var result = host.directories(stamp, request.query());
          hostRoutes.requireLocal(stamp);
          return result;
        });
  }

  HostAgentContext agentContext(EnvironmentNodeRpc.AgentContextRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          validateContext(request.cwd(), request.skillNames(), request.builtinAgentsMdPath());
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          var result =
              host.agentContext(
                  stamp, request.cwd(), request.skillNames(), request.builtinAgentsMdPath());
          hostRoutes.requireLocal(stamp);
          return result;
        });
  }

  EnvironmentNodeRpc.RuntimeResponse localRuntime(EnvironmentNodeRpc.LocalRuntimeRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          if (request.runtime() == null
              || request.runtime().isBlank()
              || request.runtime().length() > 128) {
            throw DomainException.validation(
                "runtime", "Runtime name must be non-empty and bounded");
          }
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          RuntimeProbe probe = host.runtime(stamp, request.runtime());
          hostRoutes.requireLocal(stamp);
          if (probe instanceof RuntimeProbe.Available available) {
            return new EnvironmentNodeRpc.RuntimeResponse(
                true,
                available.version(),
                available.answer(),
                available.compact(),
                available.nativeAgent(),
                available.steer());
          }
          return new EnvironmentNodeRpc.RuntimeResponse(false, "", false, false, false, "");
        });
  }

  EnvironmentNodeRpc.LocalModelsResponse localModels(EnvironmentNodeRpc.LocalModelsRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          if (request.runtime() == null
              || request.runtime().isBlank()
              || request.runtime().length() > 128
              || request.cwd() == null
              || request.cwd().isBlank()
              || request.cwd().length() > 8192) {
            throw DomainException.validation(
                "request", "Local model query is incomplete or out of bounds");
          }
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          LocalModelList result = host.localModels(stamp, request.runtime(), request.cwd());
          hostRoutes.requireLocal(stamp);
          return EnvironmentNodeRpc.LocalModelsResponse.from(result);
        });
  }

  private static EnvironmentId requireEnvironment(UUID environmentId) {
    if (environmentId == null) {
      throw DomainException.validation("request", "Environment ID is required");
    }
    return EnvironmentId.of(environmentId);
  }

  private static void requireRequest(Object request) {
    if (request == null) {
      throw DomainException.validation("request", "Internal RPC request body is required");
    }
  }

  private static void validateDirectory(String cwd, EnvironmentHostQueries.DirectoryUse use) {
    if (cwd == null || cwd.isBlank() || cwd.length() > 8192 || use == null) {
      throw DomainException.validation("request", "Directory query is incomplete or out of bounds");
    }
  }

  private static void validateContext(String cwd, List<String> skills, String builtinPath) {
    if (cwd == null
        || cwd.isBlank()
        || cwd.length() > 8192
        || skills == null
        || skills.size() > 256
        || skills.stream().anyMatch(name -> name == null || name.isBlank() || name.length() > 256)
        || (builtinPath != null && builtinPath.length() > 8192)) {
      throw DomainException.validation(
          "request", "Agent context query is incomplete or out of bounds");
    }
  }

  private HostStamp requireHost(UUID environmentId, UUID daemonInstanceId) {
    if (daemonInstanceId == null) {
      throw DomainException.validation("request", "Daemon instance ID is required");
    }
    var stamp = new HostStamp(requireEnvironment(environmentId), daemonInstanceId);
    hostRoutes.requireLocal(stamp);
    return stamp;
  }

  private static void requireLocal(Optional<ClusterOwnerRoute> route, String kind) {
    if (route.isEmpty() || !route.get().local()) {
      throw DomainException.unavailable(
          "ENVIRONMENT_UNAVAILABLE", "internal request does not match this node's " + kind);
    }
  }

  private static <T> T execute(Handler<T> handler) throws IOException {
    try {
      return handler.get();
    } catch (DomainException failure) {
      String code = failure.reason() == null ? failure.code().code() : failure.reason();
      throw new NodeRpc.Failure(code, failure.getMessage());
    }
  }

  @FunctionalInterface
  private interface Handler<T> {
    T get();
  }
}
