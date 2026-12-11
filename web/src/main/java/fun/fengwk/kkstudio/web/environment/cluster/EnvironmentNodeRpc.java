package fun.fengwk.kkstudio.web.environment.cluster;

import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.harness.task.HostAgentContext;

import java.util.List;
import java.util.UUID;

/** Typed procedures for single-hop Environment runtime and read-only host preparation. */
public final class EnvironmentNodeRpc {

  private static final int RUNTIME_BYTES = 64 * 1024;
  private static final int HOST_BYTES = 2 * 1024 * 1024;

  public static final NodeRpc.Procedure<EnvironmentRequest, EnvironmentRuntimeStatusDTO>
      RUNTIME_STATUS =
          procedure(
              "environment.runtime-status",
              EnvironmentRequest.class,
              EnvironmentRuntimeStatusDTO.class,
              128,
              RUNTIME_BYTES);
  public static final NodeRpc.Procedure<EnvironmentRequest, EnvironmentUpdateStartDTO>
      START_UPDATE =
          procedure(
              "environment.start-update",
              EnvironmentRequest.class,
              EnvironmentUpdateStartDTO.class,
              128,
              RUNTIME_BYTES);
  static final NodeRpc.Procedure<DirectoryRequest, Boolean> DIRECTORY =
      procedure(
          "environment.host.directory", DirectoryRequest.class, Boolean.class, HOST_BYTES, 16);
  static final NodeRpc.Procedure<DirectoriesRequest, HostDirectoryPage> DIRECTORIES =
      procedure(
          "environment.host.directories",
          DirectoriesRequest.class,
          HostDirectoryPage.class,
          HOST_BYTES,
          HOST_BYTES);
  static final NodeRpc.Procedure<AgentContextRequest, HostAgentContext> AGENT_CONTEXT =
      procedure(
          "environment.host.agent-context",
          AgentContextRequest.class,
          HostAgentContext.class,
          HOST_BYTES,
          HOST_BYTES);
  static final NodeRpc.Procedure<LocalRuntimeRequest, RuntimeResponse> LOCAL_RUNTIME =
      procedure(
          "environment.host.local-runtime",
          LocalRuntimeRequest.class,
          RuntimeResponse.class,
          HOST_BYTES,
          HOST_BYTES);

  private EnvironmentNodeRpc() {}

  private static <Q, R> NodeRpc.Procedure<Q, R> procedure(
      String name, Class<Q> request, Class<R> response, int maxRequestBytes, int maxResponseBytes) {
    return new NodeRpc.Procedure<>(name, request, response, maxRequestBytes, maxResponseBytes);
  }

  public record EnvironmentRequest(UUID environmentId) {}

  public record DirectoryRequest(
      UUID environmentId, UUID daemonInstanceId, String cwd, DirectoryUse use) {}

  public record DirectoriesRequest(
      UUID environmentId, UUID daemonInstanceId, HostDirectoryQuery query) {}

  public record AgentContextRequest(
      UUID environmentId,
      UUID daemonInstanceId,
      String cwd,
      List<String> skillNames,
      String builtinAgentsMdPath) {}

  public record LocalRuntimeRequest(UUID environmentId, UUID daemonInstanceId, String runtime) {}

  public record RuntimeResponse(
      boolean supported,
      String version,
      boolean answer,
      boolean compact,
      boolean nativeAgent,
      String steer) {}
}
