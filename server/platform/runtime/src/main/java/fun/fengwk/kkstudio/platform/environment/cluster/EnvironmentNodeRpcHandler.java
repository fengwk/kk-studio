package fun.fengwk.kkstudio.platform.environment.cluster;

import com.google.protobuf.ByteString;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.DaemonGrantRpc;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;

/** Registers the local owner handlers for typed Environment RPC procedures. */
final class EnvironmentNodeRpcHandler {

  private static final int MAX_CONTEXT_SKILLS = 128;
  private static final Set<String> LOCAL_INVENTORY_KINDS =
      Set.of("skills", "commands", "tools", "mcpServers", "models");

  private final EnvironmentUpdateService updates;
  private final EnvironmentOwnerRoutes nodes;
  private final EnvironmentDaemonServer daemonServer;
  private final EnvironmentHostRoutes hostRoutes;
  private final EnvironmentHostPreparationAdapter host;

  EnvironmentNodeRpcHandler(
      NodeRpc rpc,
      EnvironmentUpdateService updates,
      EnvironmentOwnerRoutes nodes,
      EnvironmentDaemonServer daemonServer,
      EnvironmentHostRoutes hostRoutes,
      EnvironmentHostPreparationAdapter host) {
    this.updates = updates;
    this.nodes = nodes;
    this.daemonServer = daemonServer;
    this.hostRoutes = hostRoutes;
    this.host = host;
    rpc.register(EnvironmentNodeRpc.RUNTIME_STATUS, (peer, request) -> runtimeStatus(request));
    rpc.register(DaemonGrantRpc.UPSERT, (peer, request) -> upsertGrant(request));
    rpc.register(DaemonGrantRpc.REVOKE, (peer, request) -> revokeGrant(request));
    rpc.register(DaemonGrantRpc.END_EXECUTION, (peer, request) -> endExecutionGrants(request));
    rpc.register(EnvironmentNodeRpc.START_UPDATE, (peer, request) -> startUpdate(request));
    rpc.register(EnvironmentNodeRpc.DIRECTORY, (peer, request) -> directory(request));
    rpc.register(EnvironmentNodeRpc.DIRECTORIES, (peer, request) -> directories(request));
    rpc.register(EnvironmentNodeRpc.AGENT_CONTEXT, (peer, request) -> agentContext(request));
    rpc.register(EnvironmentNodeRpc.LOCAL_RUNTIME, (peer, request) -> localRuntime(request));
    rpc.register(EnvironmentNodeRpc.LOCAL_MODELS, (peer, request) -> localModels(request));
    rpc.register(EnvironmentNodeRpc.LOCAL_INVENTORY, (peer, request) -> localInventory(request));
    rpc.register(EnvironmentNodeRpc.LOCAL_RUNTIMES, (peer, request) -> localRuntimes(request));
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
          validateContext(request.cwd(), request.skillIds(), request.builtinAgentsMdPaths());
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          var result =
              host.agentContext(
                  stamp,
                  request.cwd(),
                  request.skillIds(),
                  request.builtinAgentsMdPaths(),
                  request.skillsOnly(),
                  request.useProjectSkills());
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
                available.approvals(),
                available.compact(),
                available.nativeAgent(),
                available.steer());
          }
          return new EnvironmentNodeRpc.RuntimeResponse(false, "", false, false, false, false, "");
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

  EnvironmentNodeRpc.LocalInventoryResponse localInventory(
      EnvironmentNodeRpc.LocalInventoryRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          if (request.runtime() == null
              || request.runtime().isBlank()
              || request.runtime().length() > 128
              || !request.runtime().equals(request.runtime().strip())
              || request.runtime().codePoints().anyMatch(Character::isISOControl)
              || request.cwd() == null
              || request.cwd().isBlank()
              || request.cwd().length() > DaemonWorkdirSyntax.MAX_LENGTH
              || !request.cwd().equals(request.cwd().strip())
              || request.cwd().codePoints().anyMatch(Character::isISOControl)
              || !(request.cwd().startsWith("/")
                  || DaemonWorkdirSyntax.isAbsolutePath(
                      request.cwd(), DaemonOperatingSystem.WINDOWS))
              || request.kind() == null
              || !LOCAL_INVENTORY_KINDS.contains(request.kind())) {
            throw DomainException.validation(
                "request", "Local inventory query is incomplete or out of bounds");
          }
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          LocalInventoryResult result =
              host.inventory(stamp, request.runtime(), request.cwd(), request.kind());
          hostRoutes.requireLocal(stamp);
          return EnvironmentNodeRpc.LocalInventoryResponse.from(result);
        });
  }

  EnvironmentNodeRpc.LocalRuntimesResponse localRuntimes(
      EnvironmentNodeRpc.LocalRuntimesRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          HostStamp stamp = requireHost(request.environmentId(), request.daemonInstanceId());
          var result = host.localRuntimes(stamp);
          hostRoutes.requireLocal(stamp);
          return new EnvironmentNodeRpc.LocalRuntimesResponse(result);
        });
  }

  private DaemonGrantRpc.Ack endExecutionGrants(DaemonGrantRpc.EndExecutionRequest request)
      throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          if (request.owner() == null
              || (request.owner().userId() == null || request.owner().userId() <= 0)
              || !isPositiveId(request.owner().holderId())
              || Uuids.parseCanonicalOrNull(request.daemonInstanceId()) == null) {
            throw DomainException.validation("request", "Execution grant holder is invalid");
          }
          EnvironmentId environment = requireEnvironment(request.environmentId());
          DaemonGrantRegistry registry = daemonServer.grantRegistry();
          try {
            registry
                .endExecutionOwner(environment, request.daemonInstanceId(), request.owner())
                .toCompletableFuture()
                .join();
            return new DaemonGrantRpc.Ack(true);
          } catch (CompletionException | IllegalStateException unavailable) {
            return new DaemonGrantRpc.Ack(false);
          }
        });
  }

  private DaemonGrantRpc.Ack upsertGrant(DaemonGrantRpc.UpsertRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          validateGrantRequest(request);
          EnvironmentId environment = requireEnvironment(request.environmentId());
          DaemonGrantRegistry registry = requireLocalGrantRegistry(environment);
          GrantKey key =
              GrantKey.newBuilder()
                  .setSubjectKey(ByteString.copyFrom(request.subjectKey()))
                  .setStreamType(request.streamType())
                  .setReference(request.reference())
                  .build();
          Grant grant =
              Grant.newBuilder()
                  .setKey(key)
                  .setParams(ByteString.copyFrom(request.params()))
                  .build();
          try {
            registry
                .upsert(environment, request.daemonInstanceId(), request.owner(), grant)
                .toCompletableFuture()
                .join();
          } catch (CompletionException unavailable) {
            throw DomainException.unavailable(
                "DAEMON_GRANT_UNAVAILABLE", "Target Daemon did not apply the grant", unavailable);
          }
          return new DaemonGrantRpc.Ack(true);
        });
  }

  private DaemonGrantRpc.Ack revokeGrant(DaemonGrantRpc.RevokeRequest request) throws IOException {
    return execute(
        () -> {
          requireRequest(request);
          if (!validGrantReference(request.streamType(), request.holderId())
              || Uuids.parseCanonicalOrNull(request.daemonInstanceId()) == null
              || request.streamType() == null
              || (!request.streamType().equals("file") && !request.streamType().equals("exec"))
              || !validGrantReference(request.streamType(), request.reference())) {
            throw DomainException.validation("request", "Grant revocation is incomplete");
          }
          EnvironmentId environment = requireEnvironment(request.environmentId());
          DaemonGrantRegistry registry = requireLocalGrantRegistry(environment);
          try {
            registry
                .revoke(
                    environment,
                    request.daemonInstanceId(),
                    entry ->
                        entry.owner().holderId().equals(request.holderId())
                            && entry.grant().getKey().getStreamType().equals(request.streamType())
                            && entry.grant().getKey().getReference().equals(request.reference()))
                .toCompletableFuture()
                .join();
          } catch (CompletionException unavailable) {
            throw DomainException.unavailable(
                "DAEMON_GRANT_UNAVAILABLE",
                "Target Daemon did not apply the revocation",
                unavailable);
          }
          return new DaemonGrantRpc.Ack(true);
        });
  }

  private DaemonGrantRegistry requireLocalGrantRegistry(EnvironmentId environment) {
    requireLocal(nodes.route(environment), "READY owner");
    return daemonServer.grantRegistry();
  }

  private static void validateGrantRequest(DaemonGrantRpc.UpsertRequest request) {
    if (request.environmentId() == null
        || Uuids.parseCanonicalOrNull(request.daemonInstanceId()) == null
        || request.owner() == null
        || !validGrantReference(request.streamType(), request.owner().holderId())
        || request.subjectKey() == null
        || request.subjectKey().length != 32
        || request.streamType() == null
        || (!request.streamType().equals("file") && !request.streamType().equals("exec"))
        || !validGrantReference(request.streamType(), request.reference())
        || request.params() == null
        || request.params().length > 40_000) {
      throw DomainException.validation("request", "Grant upsert is incomplete or out of bounds");
    }
  }

  private static boolean validGrantReference(String streamType, String value) {
    return isPositiveId(value)
        || ("file".equals(streamType) && Uuids.parseCanonicalOrNull(value) != null);
  }

  private static boolean isPositiveId(String value) {
    try {
      DecimalLongs.parsePositive(value, "reference");
      return true;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static EnvironmentId requireEnvironment(Long environmentId) {
    if (environmentId == null || environmentId <= 0) {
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

  private static void validateContext(
      String cwd, List<Long> skillIds, List<String> builtinAgentsMdPaths) {
    if (cwd == null
        || cwd.isBlank()
        || cwd.length() > 8192
        || skillIds == null
        || skillIds.size() > MAX_CONTEXT_SKILLS
        || skillIds.stream().anyMatch(id -> id == null || id <= 0)
        || builtinAgentsMdPaths == null
        || builtinAgentsMdPaths.size() > 256
        || builtinAgentsMdPaths.stream()
            .anyMatch(path -> path == null || path.isBlank() || path.length() > 8192)) {
      throw DomainException.validation(
          "request", "Agent context query is incomplete or out of bounds");
    }
  }

  private HostStamp requireHost(Long environmentId, UUID daemonInstanceId) {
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
