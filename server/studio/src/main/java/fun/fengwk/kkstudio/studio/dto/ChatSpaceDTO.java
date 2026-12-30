package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

public record ChatSpaceDTO(
    Long id,
    String title,
    @Nullable Long defaultForUserId,
    @Nullable Instant archivedAt,
    String version) {}
