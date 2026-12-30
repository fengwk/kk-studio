package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.util.List;

public record SpaceSessionCreateDTO(
    String title,
    @Nullable Long folderId,
    Long environmentId,
    @Nullable String cwd,
    WorkspaceMode workspaceMode,
    Long agentId,
    @Nullable List<HarnessUserMessageContentDTO> contents) {}
