package fun.fengwk.kkstudio.canvas.infra.postgresql;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.canvas.CanvasCommand;
import fun.fengwk.kkstudio.canvas.CanvasCommandHash;
import fun.fengwk.kkstudio.canvas.CanvasCommandPlan;
import fun.fengwk.kkstudio.canvas.CanvasCommandPlanner;
import fun.fengwk.kkstudio.canvas.CanvasCommandResult;
import fun.fengwk.kkstudio.canvas.CanvasCommandResult.Accepted;
import fun.fengwk.kkstudio.canvas.CanvasCommandResult.Conflicted;
import fun.fengwk.kkstudio.canvas.CanvasDocument;
import fun.fengwk.kkstudio.canvas.CanvasFunctionResourcePin;
import fun.fengwk.kkstudio.canvas.CanvasGraph;
import fun.fengwk.kkstudio.canvas.CanvasMutation;
import fun.fengwk.kkstudio.canvas.CanvasPatch;
import fun.fengwk.kkstudio.canvas.CanvasResourceInput;
import fun.fengwk.kkstudio.canvas.CanvasResourceNode;
import fun.fengwk.kkstudio.canvas.CanvasUploadOwnership;
import fun.fengwk.kkstudio.canvas.CommandDedup;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.ItemKind;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Canvas typed command 的 PostgreSQL 事务实现。
 *
 * <p>所有写入都在 {@code canvas_document} 行锁内的短事务中完成，锁内不做上传、模型调用或任何其他外部 I/O。因此同一画布的写入按 document
 * 行锁串行提交：幂等判定、语义组前置条件校验、行级落库与 revision 前进要么整体成功，要么整体回滚。冲突不写入任何行，也不返回新基线。
 */
@Repository
public class CanvasCommandService {

  private final PostgresqlCanvasStore canvasStore;
  private final PostgresqlCanvasResourceRepository resourceRepository;
  private final PostgresqlCanvasFunctionResourcePinRepository pinRepository;
  private final PostgresqlCanvasFunctionRunRepository runRepository;
  private final CanvasResourceLifecycle resourceLifecycle;
  private final CanvasCommandPlanner planner;
  private final ObjectProvider<CanvasUploadOwnership> uploadOwnership;
  private final SpaceAccess chatSpaceAccess;

  public CanvasCommandService(
      PostgresqlCanvasStore canvasStore,
      PostgresqlCanvasResourceRepository resourceRepository,
      PostgresqlCanvasFunctionResourcePinRepository pinRepository,
      PostgresqlCanvasFunctionRunRepository runRepository,
      CanvasResourceLifecycle resourceLifecycle,
      CanvasCommandPlanner planner,
      ObjectProvider<CanvasUploadOwnership> uploadOwnership,
      SpaceAccess chatSpaceAccess) {
    this.canvasStore = Objects.requireNonNull(canvasStore, "canvasStore");
    this.resourceRepository = Objects.requireNonNull(resourceRepository, "resourceRepository");
    this.pinRepository = Objects.requireNonNull(pinRepository, "pinRepository");
    this.runRepository = Objects.requireNonNull(runRepository, "runRepository");
    this.resourceLifecycle = Objects.requireNonNull(resourceLifecycle, "resourceLifecycle");
    this.planner = Objects.requireNonNull(planner, "planner");
    this.uploadOwnership = Objects.requireNonNull(uploadOwnership, "uploadOwnership");
    this.chatSpaceAccess = Objects.requireNonNull(chatSpaceAccess, "chatSpaceAccess");
  }

  /**
   * User command path: consume only READY uploads owned by that principal, in this Canvas
   * transaction.
   */
  @Transactional
  public CanvasCommandResult applyCommandsFromUploads(
      UUID canvasId, UUID idempotencyKey, List<CanvasCommand> commands, StudioPrincipal principal) {
    UUID userId = principal.userId();
    Objects.requireNonNull(canvasId, "canvasId");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    Objects.requireNonNull(commands, "commands");
    chatSpaceAccess.lockWritablePlacement(principal.userId(), ItemKind.CANVAS, canvasId);
    CanvasDocument document = canvasStore.requireLockedDocument(canvasId);
    String requestHash = CanvasCommandHash.of(commands);
    CommandDedup dedup = canvasStore.findCommandDedup(canvasId, idempotencyKey).orElse(null);
    if (dedup != null) {
      if (!dedup.requestHash().equals(requestHash)) {
        throw DomainException.conflict(
            "IDEMPOTENCY_CONFLICT", "idempotency key is bound to a different request");
      }
      return new Accepted(CanvasPatch.receipt(dedup.acceptedRevision()));
    }
    List<UUID> uploadIds = uploadIds(commands);
    if (!uploadIds.isEmpty()) {
      requireUploadOwnership().lockUploads(uploadIds);
    }
    List<CanvasCommand> resolved = new ArrayList<>(commands.size());
    Map<UUID, CanvasUploadOwnership.ReadyUpload> uploads = new LinkedHashMap<>();
    for (CanvasCommand command : commands) {
      resolved.add(resolveUploads(command, userId, uploads));
    }
    CanvasUploadOwnership owner = uploads.isEmpty() ? null : requireUploadOwnership();
    CanvasCommandPlan plan = planner.plan(loadGraph(canvasId), resolved);
    if (plan.isRejected()) {
      return new Conflicted(plan.conflicts());
    }
    long acceptedRevision = document.revision();
    if (plan.hasChanges()) {
      Set<UUID> blobIds = reclaimableBlobIds(canvasId, plan.mutations());
      uploads.values().forEach(upload -> blobIds.add(upload.blobId()));
      resourceLifecycle.lockBlobs(blobIds);
      applyMutations(canvasId, plan.mutations(), owner);
      acceptedRevision++;
      if (!canvasStore.advanceRevision(canvasId, document.revision(), acceptedRevision)) {
        throw new IllegalStateException("canvas revision CAS failed under document row lock");
      }
    }
    canvasStore.addCommandDedup(
        new CommandDedup(canvasId, idempotencyKey, requestHash, acceptedRevision));
    CanvasPatch patch = plan.toPatch(acceptedRevision);
    if (owner != null && !patch.isEmpty()) {
      for (UUID uploadId : uploads.keySet()) {
        owner.delete(uploadId, userId);
      }
    }
    return new Accepted(patch);
  }

  private static List<UUID> uploadIds(List<CanvasCommand> commands) {
    List<UUID> uploadIds = new ArrayList<>();
    for (CanvasCommand command : commands) {
      List<CanvasResourceInput> inputs =
          switch (command) {
            case CanvasCommand.CreateNode create -> create.resources();
            case CanvasCommand.SetNodeResources set -> set.resources();
            default -> List.of();
          };
      for (CanvasResourceInput input : inputs) {
        if (input instanceof CanvasResourceInput.Blob blob) {
          uploadIds.add(blob.blobId());
        }
      }
    }
    return uploadIds;
  }

  /** 汇总整批步骤中失去 owner 的资源与释放的 pin；重新挂接的资源仍被持有。 */
  private Set<UUID> reclaimableBlobIds(UUID canvasId, List<CanvasMutation> mutations) {
    Set<UUID> disowned = new LinkedHashSet<>();
    List<CanvasFunctionResourcePin> releasedPins = new ArrayList<>();
    for (CanvasMutation mutation : mutations) {
      switch (mutation) {
        case CanvasMutation.DetachResource detach -> disowned.add(detach.resourceId());
        case CanvasMutation.AttachResource attach -> disowned.remove(attach.resourceId());
        case CanvasMutation.DeleteResource delete -> disowned.add(delete.resourceId());
        case CanvasMutation.ReleaseNodePins release -> releasedPins.addAll(
            pinRepository.findByNode(canvasId, release.nodeId()));
        default -> {}
      }
    }
    return new LinkedHashSet<>(
        resourceLifecycle.reclaimableBlobIds(canvasId, releasedPins, disowned));
  }

  private CanvasCommand resolveUploads(
      CanvasCommand command, UUID userId, Map<UUID, CanvasUploadOwnership.ReadyUpload> uploads) {
    if (command instanceof CanvasCommand.CreateNode create) {
      return new CanvasCommand.CreateNode(
          create.nodeId(),
          create.name(),
          create.transform(),
          resolveInputs(create.resources(), userId, uploads));
    }
    if (command instanceof CanvasCommand.SetNodeResources set) {
      return new CanvasCommand.SetNodeResources(
          set.nodeId(), set.expectedResourceIds(), resolveInputs(set.resources(), userId, uploads));
    }
    return command;
  }

  private List<CanvasResourceInput> resolveInputs(
      List<CanvasResourceInput> inputs,
      UUID userId,
      Map<UUID, CanvasUploadOwnership.ReadyUpload> uploads) {
    List<CanvasResourceInput> resolved = new ArrayList<>(inputs.size());
    for (CanvasResourceInput input : inputs) {
      if (input instanceof CanvasResourceInput.Blob blob) {
        CanvasUploadOwnership owner = requireUploadOwnership();
        CanvasUploadOwnership.ReadyUpload ready =
            uploads.computeIfAbsent(blob.blobId(), uploadId -> owner.lockReady(uploadId, userId));
        resolved.add(new CanvasResourceInput.Blob(ready.filename(), ready.blobId()));
      } else {
        resolved.add(input);
      }
    }
    return List.copyOf(resolved);
  }

  private CanvasUploadOwnership requireUploadOwnership() {
    CanvasUploadOwnership owner = uploadOwnership.getIfAvailable();
    if (owner == null) {
      throw new IllegalStateException("Canvas upload references require platform Storage");
    }
    return owner;
  }

  /** 读取 document 行锁内的权威快照，作为命令前沿的判定基础。 */
  private CanvasGraph loadGraph(UUID canvasId) {
    List<CanvasResourceNode> nodes =
        CanvasNodeProjection.project(
            canvasStore.listNodes(canvasId),
            resourceRepository.findByCanvasId(canvasId),
            runRepository.findByCanvasId(canvasId));
    Set<UUID> pinnedResourceIds = new LinkedHashSet<>();
    for (CanvasFunctionResourcePin pin : pinRepository.findByCanvas(canvasId)) {
      pinnedResourceIds.add(pin.resourceId());
    }
    return new CanvasGraph(canvasId, nodes, canvasStore.listGroups(canvasId), pinnedResourceIds);
  }

  /** 按规划顺序执行行级步骤；任何一步不满足都抛出，使整个事务回滚。 */
  private void applyMutations(
      UUID canvasId, List<CanvasMutation> mutations, CanvasUploadOwnership uploadOwner) {
    for (CanvasMutation mutation : mutations) {
      switch (mutation) {
        case CanvasMutation.InsertNode insert -> canvasStore.addNode(toRecord(canvasId, insert));
        case CanvasMutation.UpdateNode update -> {
          if (!canvasStore.updateNode(toRecord(canvasId, update))) {
            throw new IllegalStateException("update canvas node failed: " + update.nodeId());
          }
        }
        case CanvasMutation.DeleteNode delete -> {
          if (!canvasStore.deleteNode(canvasId, delete.nodeId())) {
            throw new IllegalStateException("delete canvas node failed: " + delete.nodeId());
          }
        }
        case CanvasMutation.InsertResource insert -> {
          if (uploadOwner != null && insert.resource().blobId() != null) {
            uploadOwner.retain(insert.resource().blobId());
          }
          resourceRepository.add(insert.resource());
        }
        case CanvasMutation.AttachResource attach -> {
          if (!resourceRepository.attachOwner(
              canvasId, attach.resourceId(), attach.nodeId(), attach.resourceIndex())) {
            throw new IllegalStateException(
                "attach canvas resource failed: " + attach.resourceId());
          }
        }
        case CanvasMutation.DetachResource detach -> {
          if (!resourceRepository.detachOwner(canvasId, detach.resourceId(), detach.nodeId())) {
            throw new IllegalStateException(
                "detach canvas resource failed: " + detach.resourceId());
          }
        }
        case CanvasMutation.DeleteResource delete -> resourceLifecycle.discardResource(
            canvasId, delete.resourceId());
        case CanvasMutation.InsertGroup insert -> canvasStore.addGroup(insert.group());
        case CanvasMutation.UpdateGroup update -> {
          if (!canvasStore.updateGroup(update.group())) {
            throw new IllegalStateException("update canvas group failed: " + update.group().id());
          }
        }
        case CanvasMutation.DeleteGroup delete -> {
          if (!canvasStore.deleteGroup(canvasId, delete.groupId())) {
            throw new IllegalStateException("delete canvas group failed: " + delete.groupId());
          }
        }
        case CanvasMutation.ReleaseNodePins release -> resourceLifecycle.releaseNodePins(
            canvasId, release.nodeId());
        case CanvasMutation.DeleteFunctionRun delete -> runRepository.deleteByNodeId(
            delete.nodeId());
      }
    }
  }

  private static NodeRecord toRecord(UUID canvasId, CanvasMutation.InsertNode insert) {
    return new NodeRecord(
        insert.nodeId(),
        canvasId,
        insert.name(),
        insert.transform(),
        insert.groupId(),
        insert.function());
  }

  private static NodeRecord toRecord(UUID canvasId, CanvasMutation.UpdateNode update) {
    return new NodeRecord(
        update.nodeId(),
        canvasId,
        update.name(),
        update.transform(),
        update.groupId(),
        update.function());
  }
}
