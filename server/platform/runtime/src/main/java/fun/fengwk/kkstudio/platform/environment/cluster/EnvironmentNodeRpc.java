package fun.fengwk.kkstudio.platform.environment.cluster;

import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryItem;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModel;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/** Typed procedures for single-hop Environment runtime and read-only host preparation. */
public final class EnvironmentNodeRpc {

  private static final int RUNTIME_BYTES = 64 * 1024;
  private static final int HOST_BYTES = 2 * 1024 * 1024;
  private static final int SKILLS_BYTES = 4 * 1024 * 1024;
  private static final Duration SKILLS_INCOMING_TIMEOUT = Duration.ofSeconds(120);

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

  static final NodeRpc.Procedure<LocalModelsRequest, LocalModelsResponse> LOCAL_MODELS =
      procedure(
          "environment.host.local-models",
          LocalModelsRequest.class,
          LocalModelsResponse.class,
          HOST_BYTES,
          HOST_BYTES);

  static final NodeRpc.Procedure<LocalInventoryRequest, LocalInventoryResponse> LOCAL_INVENTORY =
      procedure(
          "environment.host.local-inventory",
          LocalInventoryRequest.class,
          LocalInventoryResponse.class,
          HOST_BYTES,
          HOST_BYTES);

  static final NodeRpc.Procedure<LocalRuntimesRequest, LocalRuntimesResponse> LOCAL_RUNTIMES =
      procedure(
          "environment.host.local-runtimes",
          LocalRuntimesRequest.class,
          LocalRuntimesResponse.class,
          HOST_BYTES,
          HOST_BYTES);

  static final NodeRpc.Procedure<SkillsRequest, SkillsResponse> SKILLS =
      new NodeRpc.Procedure<>(
          "environment.skills.execute",
          SkillsRequest.class,
          SkillsResponse.class,
          SKILLS_BYTES,
          SKILLS_BYTES,
          SKILLS_INCOMING_TIMEOUT);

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
      List<String> builtinAgentsMdPaths,
      boolean skillsOnly) {}

  public record LocalRuntimeRequest(UUID environmentId, UUID daemonInstanceId, String runtime) {}

  public record LocalModelsRequest(
      UUID environmentId, UUID daemonInstanceId, String runtime, String cwd) {}

  public record LocalRuntimesRequest(UUID environmentId, UUID daemonInstanceId) {}

  public record LocalRuntimesResponse(List<EnvironmentLocalRuntimeDTO> runtimes) {
    public LocalRuntimesResponse {
      if (runtimes == null) {
        throw new IllegalArgumentException("runtimes is required");
      }
      runtimes = List.copyOf(runtimes);
    }
  }

  public record SkillsRequest(UUID environmentId, UUID daemonInstanceId, String requestJson) {}

  public record SkillsResponse(String resultJson) {
    public SkillsResponse {
      if (resultJson == null) {
        throw new IllegalArgumentException("resultJson is required");
      }
    }
  }

  public record LocalModelsResponse(String kind, List<LocalModelResponse> models, String detail) {
    static LocalModelsResponse from(LocalModelList source) {
      return new LocalModelsResponse(
          source.getKind().name(),
          source.getModelsList().stream().map(LocalModelResponse::from).toList(),
          source.getDetail());
    }

    LocalModelList toProtocol() {
      var builder = LocalModelList.newBuilder().setKind(LocalModelList.Kind.valueOf(kind));
      models.forEach(model -> builder.addModels(model.toProtocol()));
      return builder.setDetail(detail).build();
    }
  }

  public record LocalInventoryRequest(
      UUID environmentId, UUID daemonInstanceId, String runtime, String cwd, String kind) {}

  public record LocalInventoryResponse(
      String kind, boolean partial, List<LocalInventoryItemResponse> items) {
    static LocalInventoryResponse from(LocalInventoryResult source) {
      return new LocalInventoryResponse(
          source.getKind().name(),
          source.getPartial(),
          source.getItemsList().stream().map(LocalInventoryItemResponse::from).toList());
    }

    LocalInventoryResult toProtocol() {
      var builder =
          LocalInventoryResult.newBuilder()
              .setKind(LocalInventoryResult.Kind.valueOf(kind))
              .setPartial(partial);
      items.forEach(item -> builder.addItems(item.toProtocol()));
      return builder.build();
    }
  }

  public record LocalInventoryItemResponse(String name, String description) {
    static LocalInventoryItemResponse from(LocalInventoryItem source) {
      return new LocalInventoryItemResponse(source.getName(), source.getDescription());
    }

    LocalInventoryItem toProtocol() {
      return LocalInventoryItem.newBuilder().setName(name).setDescription(description).build();
    }
  }

  public record LocalModelResponse(
      String id,
      String displayName,
      String providerId,
      String providerName,
      List<String> effortLevels,
      String defaultEffort,
      boolean isDefault,
      String disabledReason) {
    static LocalModelResponse from(LocalModel source) {
      return new LocalModelResponse(
          source.getId(),
          source.getDisplayName(),
          source.getProviderId(),
          source.getProviderName(),
          source.getEffortLevelsList(),
          source.getDefaultEffort(),
          source.getIsDefault(),
          source.getDisabledReason());
    }

    LocalModel toProtocol() {
      return LocalModel.newBuilder()
          .setId(id)
          .setDisplayName(displayName)
          .setProviderId(providerId)
          .setProviderName(providerName)
          .addAllEffortLevels(effortLevels)
          .setDefaultEffort(defaultEffort)
          .setIsDefault(isDefault)
          .setDisabledReason(disabledReason)
          .build();
    }
  }

  public record RuntimeResponse(
      boolean supported,
      String version,
      boolean answer,
      boolean compact,
      boolean nativeAgent,
      String steer) {}
}
