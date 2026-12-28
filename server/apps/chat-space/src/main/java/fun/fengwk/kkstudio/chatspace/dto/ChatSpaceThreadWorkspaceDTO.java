package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

public record ChatSpaceThreadWorkspaceDTO(
    WorkspaceMode mode,
    String cwd,
    @Nullable String commit,
    @Nullable String unavailableReason,
    boolean rebuildable) {}
