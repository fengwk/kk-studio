package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

public record ChatSpaceMergeStateDTO(
    @Nullable ChatSpaceMergeDTO active, @Nullable ChatSpaceMergeDTO last) {}
