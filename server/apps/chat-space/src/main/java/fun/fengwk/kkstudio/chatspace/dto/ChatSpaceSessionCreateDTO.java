package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.util.List;
import java.util.UUID;

public record ChatSpaceSessionCreateDTO(
    String title,
    @Nullable UUID groupId,
    UUID environmentId,
    @Nullable String cwd,
    WorkspaceMode workspaceMode,
    UUID agentId,
    @Nullable List<HarnessUserMessageContentDTO> contents) {}
