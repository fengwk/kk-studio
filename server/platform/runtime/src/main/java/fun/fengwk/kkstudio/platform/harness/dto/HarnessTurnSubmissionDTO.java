package fun.fengwk.kkstudio.platform.harness.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;

/** Either a head-bound start or a turn-bound append. The two field sets are exclusive. */
public record HarnessTurnSubmissionDTO(
    @Nullable String expectedHeadEntryId,
    @Nullable String agentId,
    @Nullable HarnessModelOverrideDTO modelOverride,
    @Nullable String controlId,
    List<HarnessUserMessageContentDTO> contents) {}
