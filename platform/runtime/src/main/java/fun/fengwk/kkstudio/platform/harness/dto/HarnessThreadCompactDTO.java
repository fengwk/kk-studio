package fun.fengwk.kkstudio.platform.harness.dto;

import org.jspecify.annotations.Nullable;

/** Manual compaction targets exactly one idle head or active turn. */
public record HarnessThreadCompactDTO(
    @Nullable String expectedHeadEntryId, @Nullable String turnId) {}
