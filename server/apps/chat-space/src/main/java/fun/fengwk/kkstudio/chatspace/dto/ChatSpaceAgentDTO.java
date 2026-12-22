package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceAgentDTO(
    UUID id,
    UUID ownerId,
    boolean sharedInSpace,
    String name,
    @Nullable String description,
    String driver,
    @Nullable String runtime,
    @Nullable UUID environmentId,
    @Nullable String environmentName,
    @Nullable Boolean environmentReady,
    @Nullable String lastModel) {}
