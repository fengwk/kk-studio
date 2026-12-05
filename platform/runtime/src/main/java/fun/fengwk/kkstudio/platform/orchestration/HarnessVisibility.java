package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Placement;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Read visibility for Harness resources comes from membership in the Chat Space placing the root
 * session.
 */
@Service
public class HarnessVisibility {
  public record VisibleThread(ThreadRoot root, Placement placement) {}

  private final ChatSpaceAccess access;
  private final HarnessPlacementQuery harness;

  public HarnessVisibility(ChatSpaceAccess access, HarnessPlacementQuery harness) {
    this.access = access;
    this.harness = harness;
  }

  public void requireSession(StudioPrincipal principal, UUID sessionId) {
    if (access.visiblePlacement(principal.userId(), ItemKind.SESSION, sessionId).isEmpty()) {
      throw notFound();
    }
  }

  public void requireThread(StudioPrincipal principal, UUID threadId) {
    requireSession(principal, root(threadId).sessionId());
  }

  /** Locks the visible root placement before a read that acquires Harness row locks. */
  public void lockThread(StudioPrincipal principal, UUID threadId) {
    access.lockVisiblePlacement(principal.userId(), ItemKind.SESSION, root(threadId).sessionId());
  }

  private ThreadRoot root(UUID threadId) {
    return harness.threadRoots(List.of(threadId)).stream()
        .findFirst()
        .orElseThrow(HarnessVisibility::notFound);
  }

  public Map<UUID, VisibleThread> visibleThreads(
      StudioPrincipal principal, Collection<UUID> threadIds) {
    if (threadIds.isEmpty()) {
      return Map.of();
    }
    Map<UUID, VisibleThread> visible = new HashMap<>();
    Map<UUID, Optional<Placement>> placements = new HashMap<>();
    for (ThreadRoot root : harness.threadRoots(threadIds)) {
      var placement =
          placements.computeIfAbsent(
              root.sessionId(),
              session -> access.visiblePlacement(principal.userId(), ItemKind.SESSION, session));
      placement.ifPresent(value -> visible.put(root.threadId(), new VisibleThread(root, value)));
    }
    return visible;
  }

  /** Only visible execution roots can be named in interaction invalidations. */
  public boolean allowsInteractionRoot(StudioPrincipal principal, UUID rootThreadId) {
    VisibleThread visible = visibleThreads(principal, List.of(rootThreadId)).get(rootThreadId);
    return visible != null && visible.root().rootId().equals(rootThreadId);
  }

  public static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }
}
