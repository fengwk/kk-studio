package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.util.List;

public record ChatSpaceSessionCreateDTO(
    String title,
    @Nullable Long groupId,
    Long environmentId,
    @Nullable String cwd,
    WorkspaceMode workspaceMode,
    Long agentId,
    @Nullable List<HarnessUserMessageContentDTO> contents) {}
