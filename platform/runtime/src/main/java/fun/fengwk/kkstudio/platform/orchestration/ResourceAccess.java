package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Placement;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Product authorization uses Workspace membership or positive proof of a standalone plugin task.
 */
@Service
public class ResourceAccess {
  private final ObjectProvider<ResourceOwnership> ownership;
  private final HarnessPlacementQuery harness;
  private final StudioUserLock users;

  public ResourceAccess(
      ObjectProvider<ResourceOwnership> ownership,
      HarnessPlacementQuery harness,
      StudioUserLock users) {
    this.ownership = ownership;
    this.harness = harness;
    this.users = users;
  }

  /** Actorless placement describes scope, not permission. */
  public Optional<Placement> placement(Kind kind, UUID id) {
    var port = ownership.getIfAvailable();
    return port == null
        ? Optional.empty()
        : Optional.ofNullable(port.findPlacements(kind, List.of(id), null).get(id));
  }

  public boolean allows(StudioPrincipal principal, Kind kind, UUID id) {
    var port = ownership.getIfAvailable();
    if (port == null) {
      return false;
    }
    var placement = port.findPlacements(kind, List.of(id), principal.userId()).get(id);
    return placement != null
        ? placement.member()
        : principal.role() == StudioRole.ADMIN
            && kind == Kind.SESSION
            && harness.isPluginTaskSession(id);
  }

  public Optional<UUID> rootSession(UUID threadId) {
    return threadRoot(threadId).map(ThreadRoot::sessionId);
  }

  private Optional<ThreadRoot> threadRoot(UUID threadId) {
    return harness.threadRoots(List.of(threadId)).stream().findFirst();
  }

  /** A visible Thread with no placement has already passed the plugin-task exception. */
  public record VisibleThread(ThreadRoot root, @Nullable Placement placement) {}

  public Map<UUID, VisibleThread> visibleThreads(
      StudioPrincipal principal, Collection<UUID> threadIds) {
    var port = ownership.getIfAvailable();
    if (port == null || threadIds.isEmpty()) {
      return Map.of();
    }
    var roots = harness.threadRoots(threadIds);
    if (roots.isEmpty()) {
      return Map.of();
    }
    var placements =
        port.findPlacements(
            Kind.SESSION,
            roots.stream().map(ThreadRoot::sessionId).distinct().toList(),
            principal.userId());
    Map<UUID, VisibleThread> visible = new HashMap<>();
    for (var root : roots) {
      var placement = placements.get(root.sessionId());
      if (placement != null ? placement.member() : isPluginRoot(principal.role(), root)) {
        visible.put(root.threadId(), new VisibleThread(root, placement));
      }
    }
    return visible;
  }

  public boolean allowsThread(StudioPrincipal principal, UUID threadId) {
    return visibleThreads(principal, List.of(threadId)).containsKey(threadId);
  }

  public boolean allowInteractionRoot(StudioPrincipal principal, UUID rootThreadId) {
    var visible = visibleThreads(principal, List.of(rootThreadId)).get(rootThreadId);
    return visible != null && visible.root().rootId().equals(rootThreadId);
  }

  public void requireThread(StudioPrincipal principal, UUID threadId) {
    if (!allowsThread(principal, threadId)) {
      throw notFound();
    }
  }

  public void require(StudioPrincipal principal, Kind kind, UUID id) {
    if (!allows(principal, kind, id)) {
      throw notFound();
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void lock(StudioPrincipal principal, Kind kind, UUID id) {
    UUID userId = principal.userId();
    StudioRole role = lockEnabledUser(userId);
    lockPlacement(
        userId,
        kind,
        id,
        () -> role == StudioRole.ADMIN && kind == Kind.SESSION && harness.isPluginTaskSession(id));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void lockThread(StudioPrincipal principal, UUID threadId) {
    UUID userId = principal.userId();
    StudioRole role = lockEnabledUser(userId);
    var root = threadRoot(threadId).orElseThrow(ResourceAccess::notFound);
    lockPlacement(userId, Kind.SESSION, root.sessionId(), () -> isPluginRoot(role, root));
  }

  private StudioRole lockEnabledUser(UUID userId) {
    var account = users.shareAccess(userId);
    if (account == null || !account.enabled()) {
      throw notFound();
    }
    return account.role();
  }

  private void lockPlacement(UUID userId, Kind kind, UUID id, BooleanSupplier pluginTask) {
    var port = ownership.getIfAvailable();
    if (port == null) {
      throw notFound();
    }
    var placement = port.findPlacements(kind, List.of(id), userId).get(id);
    if (placement == null
        ? !pluginTask.getAsBoolean()
        : !placement.member() || !port.lockMember(placement.workspaceId(), userId)) {
      throw notFound();
    }
  }

  private static boolean isPluginRoot(StudioRole role, ThreadRoot root) {
    return role == StudioRole.ADMIN && root.kind() == ThreadKind.PLUGIN_TASK;
  }

  public static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }
}
