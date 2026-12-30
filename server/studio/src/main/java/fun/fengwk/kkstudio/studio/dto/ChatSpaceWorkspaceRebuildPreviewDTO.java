package fun.fengwk.kkstudio.studio.dto;

import java.util.List;
import java.util.UUID;

public record ChatSpaceWorkspaceRebuildPreviewDTO(
    UUID confirmation,
    Long threadId,
    Long sessionId,
    Long environmentId,
    String cwd,
    String reason,
    List<Long> threads) {}
