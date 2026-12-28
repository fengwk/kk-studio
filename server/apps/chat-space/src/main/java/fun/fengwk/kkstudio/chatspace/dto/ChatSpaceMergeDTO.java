package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceMergeDTO(
    UUID id,
    UUID sourceThreadId,
    UUID targetThreadId,
    ChatSpaceMergeStatus status,
    @Nullable String sourceCommit,
    @Nullable String targetBefore,
    @Nullable String targetAfter,
    @Nullable String reason) {}
