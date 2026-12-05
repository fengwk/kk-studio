package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

public record ChatSpaceDTO(
    UUID id,
    String title,
    @Nullable UUID defaultForUserId,
    @Nullable Instant archivedAt,
    String version,
    String treeVersion) {}
