package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

public record ChatSpaceMergeDTO(
    Long id,
    Long sourceThreadId,
    Long targetThreadId,
    ChatSpaceMergeStatus status,
    @Nullable String sourceCommit,
    @Nullable String targetBefore,
    @Nullable String targetAfter,
    @Nullable String reason) {}
