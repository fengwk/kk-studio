package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** Product placement of Harness sessions and Canvas documents, including archived workspaces. */
public interface ResourceOwnership {
  enum Kind {
    SESSION,
    CANVAS
  }

  record Placement(UUID workspaceId, String workspaceTitle, boolean member) {}

  /** Unregistered IDs are omitted. A null user requests scope only, never membership. */
  Map<UUID, Placement> findPlacements(Kind kind, Collection<UUID> ids, @Nullable UUID userId);

  /** Holds the member row for share until the caller's transaction ends. */
  boolean lockMember(UUID workspaceId, UUID userId);
}
