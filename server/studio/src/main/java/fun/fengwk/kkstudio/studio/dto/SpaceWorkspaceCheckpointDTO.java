package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

public record SpaceWorkspaceCheckpointDTO(
    @Nullable String commit, @Nullable String unavailableReason) {}
