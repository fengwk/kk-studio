package fun.fengwk.kkstudio.canvas.infra.postgresql;

import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.canvas.CanvasFunctionResourcePin;
import fun.fengwk.kkstudio.canvas.CanvasResource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Canvas Resource owner、Function pin 与全局 Blob 引用的单一生命周期实现。
 *
 * <p>调用方必须已经锁定 {@code canvas_document} 行。Resource 行本身贡献一个 Blob 引用；pin 只决定无 owner Resource
 * 是否保留，不额外修改引用计数。宿主 Storage 的 Blob 引用释放通过 {@link CanvasBlobReleaser} 注入，因此本类不需要了解对象存储。
 */
@Repository
public class CanvasResourceLifecycle {

  private final PostgresqlCanvasResourceRepository resourceRepository;
  private final PostgresqlCanvasFunctionResourcePinRepository pinRepository;
  private final CanvasBlobReleaser blobReleaser;

  public CanvasResourceLifecycle(
      PostgresqlCanvasResourceRepository resourceRepository,
      PostgresqlCanvasFunctionResourcePinRepository pinRepository,
      CanvasBlobReleaser blobReleaser) {
    this.resourceRepository = Objects.requireNonNull(resourceRepository, "resourceRepository");
    this.pinRepository = Objects.requireNonNull(pinRepository, "pinRepository");
    this.blobReleaser = Objects.requireNonNull(blobReleaser, "blobReleaser");
  }

  /**
   * 计算移除给定 pin 并让给定资源失去 owner 后会被回收的 Blob。
   *
   * <p>pin 与 Resource 行都由调用方持有的 {@code canvas_document} 行锁保护，结果在本事务内不会变化。
   */
  public Set<UUID> reclaimableBlobIds(
      UUID canvasId,
      Collection<CanvasFunctionResourcePin> releasedPins,
      Collection<UUID> disownedResourceIds) {
    Map<UUID, Integer> releasedPinCounts = new LinkedHashMap<>();
    for (UUID resourceId : disownedResourceIds) {
      releasedPinCounts.put(resourceId, 0);
    }
    for (CanvasFunctionResourcePin pin : releasedPins) {
      releasedPinCounts.merge(pin.resourceId(), 1, Integer::sum);
    }
    Set<UUID> blobIds = new LinkedHashSet<>();
    for (Map.Entry<UUID, Integer> entry : releasedPinCounts.entrySet()) {
      UUID resourceId = entry.getKey();
      if (pinRepository.countByResource(canvasId, resourceId) > entry.getValue()) {
        continue;
      }
      resourceRepository
          .findById(canvasId, resourceId)
          .filter(
              resource ->
                  resource.ownerNodeId() == null || disownedResourceIds.contains(resourceId))
          .map(CanvasResource::blobId)
          .ifPresent(blobIds::add);
    }
    return blobIds;
  }

  /** 在首次改动引用前，按 ID 升序锁定本事务将要保留或释放的全部 Blob。 */
  public void lockBlobs(Collection<UUID> blobIds) {
    blobReleaser.lock(blobIds);
  }

  public void releaseRunPins(UUID canvasId, UUID nodeId, UUID requestId) {
    List<CanvasFunctionResourcePin> pins = pinRepository.findByRun(canvasId, nodeId, requestId);
    pinRepository.deleteByRun(canvasId, nodeId, requestId);
    collectUnowned(canvasId, pins);
  }

  public void releaseNodePins(UUID canvasId, UUID nodeId) {
    List<CanvasFunctionResourcePin> pins = pinRepository.findByNode(canvasId, nodeId);
    pinRepository.deleteByNode(canvasId, nodeId);
    collectUnowned(canvasId, pins);
  }

  public List<CanvasResource> replaceOwnedWithTargets(
      UUID canvasId, UUID nodeId, List<UUID> orderedTargetResourceIds) {
    Objects.requireNonNull(orderedTargetResourceIds, "orderedTargetResourceIds");
    if (orderedTargetResourceIds.isEmpty()) {
      throw new IllegalArgumentException("Function output plan must not be empty");
    }
    Set<UUID> distinct = new LinkedHashSet<>(orderedTargetResourceIds);
    if (distinct.size() != orderedTargetResourceIds.size() || distinct.contains(null)) {
      throw new IllegalArgumentException("Function output targets must be distinct Resources");
    }
    List<CanvasResource> targets = new ArrayList<>(orderedTargetResourceIds.size());
    for (UUID targetResourceId : orderedTargetResourceIds) {
      CanvasResource target =
          resourceRepository.findByIdForUpdate(canvasId, targetResourceId).orElse(null);
      if (target == null || target.ownerNodeId() != null || target.resourceIndex() != null) {
        throw new IllegalArgumentException(
            "Function target must be an unowned Resource in the same canvas");
      }
      targets.add(target);
    }
    // 先解除/删除旧 owned 资源，再按计划顺序挂接，避免 (canvas, owner, resource_index) 唯一槽位冲突。
    for (CanvasResource current : resourceRepository.findByOwnerNode(canvasId, nodeId)) {
      if (pinRepository.countByResource(canvasId, current.id()) > 0) {
        if (!resourceRepository.detachOwner(canvasId, current.id(), nodeId)) {
          throw new IllegalStateException(
              "detach replaced canvas resource failed: " + current.id());
        }
      } else {
        discardResource(canvasId, current.id());
      }
    }
    List<CanvasResource> attached = new ArrayList<>(targets.size());
    for (int index = 0; index < targets.size(); index++) {
      UUID targetResourceId = targets.get(index).id();
      if (!resourceRepository.attachOwner(canvasId, targetResourceId, nodeId, index)) {
        throw new IllegalStateException(
            "attach Function target Resource failed: " + targetResourceId);
      }
      attached.add(targets.get(index).withSlot(nodeId, index));
    }
    return List.copyOf(attached);
  }

  public void discardUnownedTargets(UUID canvasId, Collection<UUID> targetResourceIds) {
    Objects.requireNonNull(targetResourceIds, "targetResourceIds");
    for (UUID resourceId : new LinkedHashSet<>(targetResourceIds)) {
      if (resourceId == null) {
        continue;
      }
      resourceRepository
          .findByIdForUpdate(canvasId, resourceId)
          .filter(resource -> resource.ownerNodeId() == null)
          .ifPresent(resource -> discardResource(canvasId, resource.id()));
    }
  }

  public void discardResource(UUID canvasId, UUID resourceId) {
    CanvasResource resource =
        resourceRepository.findByIdForUpdate(canvasId, resourceId).orElse(null);
    if (resource == null) {
      return;
    }
    if (!resourceRepository.delete(canvasId, resourceId)) {
      throw new IllegalStateException("delete canvas resource failed: " + resourceId);
    }
    if (resource.blobId() != null) {
      blobReleaser.release(resource.blobId());
    }
  }

  /** 对刚释放的 pin 涉及的资源去重检查，仅回收既无剩余 pin 又无节点 owner 的历史资源。 */
  private void collectUnowned(UUID canvasId, List<CanvasFunctionResourcePin> pins) {
    Set<UUID> resourceIds = new LinkedHashSet<>();
    for (CanvasFunctionResourcePin pin : pins) {
      resourceIds.add(pin.resourceId());
    }
    for (UUID resourceId : resourceIds) {
      if (pinRepository.countByResource(canvasId, resourceId) > 0) {
        continue;
      }
      resourceRepository
          .findByIdForUpdate(canvasId, resourceId)
          .filter(resource -> resource.ownerNodeId() == null)
          .ifPresent(resource -> discardResource(canvasId, resource.id()));
    }
  }
}
