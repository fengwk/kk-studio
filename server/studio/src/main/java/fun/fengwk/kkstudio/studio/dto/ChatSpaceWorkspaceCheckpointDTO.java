package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

public record ChatSpaceWorkspaceCheckpointDTO(
    @Nullable String commit, @Nullable String unavailableReason) {}
