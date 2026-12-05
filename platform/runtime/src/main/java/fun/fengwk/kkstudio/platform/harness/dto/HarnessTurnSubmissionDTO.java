package fun.fengwk.kkstudio.platform.harness.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO;

import java.util.List;

/** Either a head-bound start or a turn-bound append. The two field sets are exclusive. */
public record HarnessTurnSubmissionDTO(
    @Nullable String expectedHeadEntryId,
    @Nullable String agentId,
    @Nullable HarnessExecutionSelectionDTO modelOverride,
    @Nullable String turnId,
    List<HarnessUserMessageContentDTO> contents) {}
