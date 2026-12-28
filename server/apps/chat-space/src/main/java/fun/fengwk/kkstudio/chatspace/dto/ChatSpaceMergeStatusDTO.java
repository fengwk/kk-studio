package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

public record ChatSpaceMergeStatusDTO(
    @Nullable ChatSpaceMergeDTO active, @Nullable ChatSpaceMergeDTO last) {}
