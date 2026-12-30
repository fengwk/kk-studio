package fun.fengwk.kkstudio.platform.harness.access;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Read visibility for Harness resources comes from membership in the Chat Space placing the root
 * session.
 */
@Service
public class HarnessVisibility {
  public record VisibleThread(ThreadRoot root, Placement placement) {}

  private final SpaceAccess access;
  private final HarnessPlacementQuery harness;

  public HarnessVisibility(SpaceAccess access, HarnessPlacementQuery harness) {
    this.access = access;
    this.harness = harness;
  }

  public void requireSession(StudioPrincipal principal, Long sessionId) {
    if (access.visiblePlacement(principal.userId(), sessionId).isEmpty()) {
      throw notFound();
    }
  }

  public void requireThread(StudioPrincipal principal, Long threadId) {
    requireSession(principal, root(threadId).sessionId());
  }

  /** Unlike the Web tree view, an execution command can address only a public root in its space. */
  public Placement requirePublicPlacement(Long actor, Long threadId, Long spaceId) {
    ThreadRoot root = root(threadId);
    if (!root.threadId().equals(threadId)
        || !root.rootId().equals(threadId)
        || root.kind() != ThreadKind.USER) {
      throw notFound();
    }
    return access
        .visiblePlacement(actor, root.sessionId())
        .filter(placement -> spaceId.equals(placement.spaceId()))
        .orElseThrow(HarnessVisibility::notFound);
  }

  /** Locks the visible root placement before a read that acquires Harness row locks. */
  public void lockThread(StudioPrincipal principal, Long threadId) {
    access.lockVisiblePlacement(principal.userId(), root(threadId).sessionId());
  }

  private ThreadRoot root(Long threadId) {
    return harness.threadRoots(List.of(threadId)).stream()
        .findFirst()
        .orElseThrow(HarnessVisibility::notFound);
  }

  public Map<Long, VisibleThread> visibleThreads(
      StudioPrincipal principal, Collection<Long> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    var roots = harness.threadRoots(threadIds);
    var placements =
        access.visiblePlacements(
            principal.userId(), roots.stream().map(ThreadRoot::sessionId).distinct().toList());
    Map<Long, VisibleThread> visible = new HashMap<>();
    for (ThreadRoot root : roots) {
      var placement = placements.get(root.sessionId());
      if (placement != null) {
        visible.put(root.threadId(), new VisibleThread(root, placement));
      }
    }
    return visible;
  }

  /** Root-scoped event hints must pass the same live placement and membership check as reads. */
  public boolean canReadExecutionRoot(StudioPrincipal principal, Long rootThreadId) {
    VisibleThread visible = visibleThreads(principal, List.of(rootThreadId)).get(rootThreadId);
    return visible != null && visible.root().rootId().equals(rootThreadId);
  }

  public static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }
}
