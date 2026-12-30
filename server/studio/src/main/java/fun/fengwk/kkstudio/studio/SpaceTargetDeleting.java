package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;

/** Synchronous, under the space lock. Null folderId denotes the space itself. */
public record SpaceTargetDeleting(Long spaceId, @Nullable Long folderId) {}
