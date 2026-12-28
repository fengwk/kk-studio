package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.util.List;
import java.util.UUID;

public record ChatSpaceBranchCreateDTO(
    String title,
    @Nullable UUID expectedHeadEntryId,
    @Nullable UUID turnEndEntryId,
    UUID agentId,
    List<HarnessUserMessageContentDTO> contents,
    boolean useCurrentFiles) {}
