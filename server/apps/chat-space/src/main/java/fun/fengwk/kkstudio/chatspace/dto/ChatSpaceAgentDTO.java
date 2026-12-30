package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

public record ChatSpaceAgentDTO(
    Long id,
    Long ownerId,
    boolean sharedInSpace,
    String name,
    @Nullable String description,
    String driver,
    @Nullable String runtime,
    @Nullable Long environmentId,
    @Nullable String environmentName,
    @Nullable Boolean environmentReady) {}
