package fun.fengwk.kkstudio.platform.environment.cluster;

import tools.jackson.databind.JsonNode;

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
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.util.List;
import java.util.UUID;

/** Typed procedures for single-hop Environment runtime, host preparation and managed workspace. */
public final class EnvironmentNodeRpc {

  private static final int RUNTIME_BYTES = 64 * 1024;
  private static final int HOST_BYTES = 2 * 1024 * 1024;
  private static final int WORKSPACE_REQUEST_BYTES = 64 * 1024;
  private static final int WORKSPACE_SMALL_RESPONSE_BYTES = 16 * 1024;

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

  static final NodeRpc.Procedure<WorkspaceHostRequest, Boolean> WORKSPACE_AVAILABLE =
      procedure(
          "environment.host.workspace.available",
          WorkspaceHostRequest.class,
          Boolean.class,
          WORKSPACE_REQUEST_BYTES,
          16);
  static final NodeRpc.Procedure<WorkspaceTargetRequest, HostWorkspace.Checkout> WORKSPACE_PREPARE =
      procedure(
          "environment.host.workspace.prepare",
          WorkspaceTargetRequest.class,
          HostWorkspace.Checkout.class,
          WORKSPACE_REQUEST_BYTES,
          WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceForkRequest, HostWorkspace.Checkout> WORKSPACE_FORK =
      procedure(
          "environment.host.workspace.fork",
          WorkspaceForkRequest.class,
          HostWorkspace.Checkout.class,
          WORKSPACE_REQUEST_BYTES,
          WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceTargetRequest, HostWorkspace.Status> WORKSPACE_INSPECT =
      procedure(
          "environment.host.workspace.inspect",
          WorkspaceTargetRequest.class,
          HostWorkspace.Status.class,
          WORKSPACE_REQUEST_BYTES,
          WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceSnapshotRequest, WorkspaceCommitResponse>
      WORKSPACE_SNAPSHOT =
          procedure(
              "environment.host.workspace.snapshot",
              WorkspaceSnapshotRequest.class,
              WorkspaceCommitResponse.class,
              WORKSPACE_REQUEST_BYTES,
              WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceSnapshotRequest, WorkspaceCommitResponse>
      WORKSPACE_CAPTURE_READ_ONLY =
          procedure(
              "environment.host.workspace.capture-read-only",
              WorkspaceSnapshotRequest.class,
              WorkspaceCommitResponse.class,
              WORKSPACE_REQUEST_BYTES,
              WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceTargetRequest, WorkspaceTicketResponse>
      WORKSPACE_ARM_REBUILD =
          procedure(
              "environment.host.workspace.arm-rebuild",
              WorkspaceTargetRequest.class,
              WorkspaceTicketResponse.class,
              WORKSPACE_REQUEST_BYTES,
              WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceRebuildRequest, WorkspaceCommitResponse>
      WORKSPACE_REBUILD =
          procedure(
              "environment.host.workspace.rebuild",
              WorkspaceRebuildRequest.class,
              WorkspaceCommitResponse.class,
              WORKSPACE_REQUEST_BYTES,
              WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceDeleteRequest, Boolean> WORKSPACE_DELETE_MANAGED =
      procedure(
          "environment.host.workspace.delete-managed",
          WorkspaceDeleteRequest.class,
          Boolean.class,
          WORKSPACE_REQUEST_BYTES,
          16);
  static final NodeRpc.Procedure<WorkspaceTargetRequest, Boolean> WORKSPACE_FENCE_REBUILD =
      procedure(
          "environment.host.workspace.fence-rebuild",
          WorkspaceTargetRequest.class,
          Boolean.class,
          WORKSPACE_REQUEST_BYTES,
          16);
  static final NodeRpc.Procedure<WorkspaceMergeBaseRequest, WorkspaceMergeBaseResponse>
      WORKSPACE_MERGE_BASE =
          procedure(
              "environment.host.workspace.merge-base",
              WorkspaceMergeBaseRequest.class,
              WorkspaceMergeBaseResponse.class,
              WORKSPACE_REQUEST_BYTES,
              WORKSPACE_SMALL_RESPONSE_BYTES);
  static final NodeRpc.Procedure<WorkspaceDiffRequest, WorkspaceChangesResponse> WORKSPACE_DIFF =
      procedure(
          "environment.host.workspace.diff",
          WorkspaceDiffRequest.class,
          WorkspaceChangesResponse.class,
          WORKSPACE_REQUEST_BYTES,
          HOST_BYTES);
  static final NodeRpc.Procedure<WorkspaceReadRequest, WorkspaceReadResponse> WORKSPACE_READ =
      procedure(
          "environment.host.workspace.read",
          WorkspaceReadRequest.class,
          WorkspaceReadResponse.class,
          WORKSPACE_REQUEST_BYTES,
          HOST_BYTES);

  public record WorkspaceHostRequest(Long environmentId, UUID daemonInstanceId) {}

  public record WorkspaceTargetRequest(
      Long environmentId, UUID daemonInstanceId, Long sessionId, Long threadId) {}

  public record WorkspaceDeleteRequest(
      Long environmentId,
      UUID daemonInstanceId,
      Long sessionId,
      Long threadId,
      Boolean lastSession) {}

  public record WorkspaceForkRequest(
      Long environmentId, UUID daemonInstanceId, Long sessionId, Long threadId, String commit) {}

  public record WorkspaceSnapshotRequest(
      Long environmentId, UUID daemonInstanceId, Long sessionId, Long threadId, UUID operationId) {}

  public record WorkspaceRebuildRequest(
      Long environmentId, UUID daemonInstanceId, Long sessionId, Long threadId, UUID ticket) {}

  public record WorkspaceTicketResponse(UUID ticket) {
    public WorkspaceTicketResponse {
      if (ticket == null) {
        throw new IllegalArgumentException("ticket is required");
      }
    }
  }

  public record WorkspaceMergeBaseRequest(
      Long environmentId, UUID daemonInstanceId, Long sessionId, String source, String target) {}

  public record WorkspaceDiffRequest(
      Long environmentId, UUID daemonInstanceId, Long sessionId, String from, String to) {}

  public record WorkspaceReadRequest(
      Long environmentId,
      UUID daemonInstanceId,
      Long sessionId,
      String commit,
      String path,
      int maxBytes) {}

  public record WorkspaceCommitResponse(String commit) {
    public WorkspaceCommitResponse {
      if (commit == null || commit.isBlank()) {
        throw new IllegalArgumentException("commit is required");
      }
    }
  }

  public record WorkspaceMergeBaseResponse(JsonNode commit) {}

  public record WorkspaceChangesResponse(List<HostWorkspace.Change> changes) {
    public WorkspaceChangesResponse {
      if (changes == null) {
        throw new IllegalArgumentException("changes is required");
      }
      changes = List.copyOf(changes);
    }
  }

  public record WorkspaceReadResponse(byte[] data) {
    public WorkspaceReadResponse {
      if (data == null) {
        throw new IllegalArgumentException("data is required");
      }
      data = data.clone();
    }
  }

  private EnvironmentNodeRpc() {}

  private static <Q, R> NodeRpc.Procedure<Q, R> procedure(
      String name, Class<Q> request, Class<R> response, int maxRequestBytes, int maxResponseBytes) {
    return new NodeRpc.Procedure<>(name, request, response, maxRequestBytes, maxResponseBytes);
  }

  public record EnvironmentRequest(Long environmentId) {}

  public record DirectoryRequest(
      Long environmentId, UUID daemonInstanceId, String cwd, DirectoryUse use) {}

  public record DirectoriesRequest(
      Long environmentId, UUID daemonInstanceId, HostDirectoryQuery query) {}

  public record AgentContextRequest(
      Long environmentId,
      UUID daemonInstanceId,
      String cwd,
      List<Long> skillIds,
      List<String> builtinAgentsMdPaths,
      boolean skillsOnly,
      boolean useProjectSkills) {}

  public record LocalRuntimeRequest(Long environmentId, UUID daemonInstanceId, String runtime) {}

  public record LocalModelsRequest(
      Long environmentId, UUID daemonInstanceId, String runtime, String cwd) {}

  public record LocalRuntimesRequest(Long environmentId, UUID daemonInstanceId) {}

  public record LocalRuntimesResponse(List<EnvironmentLocalRuntimeDTO> runtimes) {
    public LocalRuntimesResponse {
      if (runtimes == null) {
        throw new IllegalArgumentException("runtimes is required");
      }
      runtimes = List.copyOf(runtimes);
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
      Long environmentId, UUID daemonInstanceId, String runtime, String cwd, String kind) {}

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
      boolean approvals,
      boolean compact,
      boolean nativeAgent,
      String steer) {}
}
