package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.util.List;

public record ChatSpaceBranchCreateDTO(
    String title,
    @Nullable Long expectedHeadEntryId,
    @Nullable Long turnEndEntryId,
    Long agentId,
    List<HarnessUserMessageContentDTO> contents,
    boolean useCurrentFiles) {}
