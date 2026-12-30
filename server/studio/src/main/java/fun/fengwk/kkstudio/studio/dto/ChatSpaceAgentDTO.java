package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;

public record ChatSpaceAgentDTO(
    Long id,
    Long ownerId,
    boolean cliAvailable,
    List<String> cliPermissions,
    String name,
    @Nullable String description,
    String driver,
    @Nullable String runtime,
    @Nullable Long environmentId,
    @Nullable String environmentName,
    @Nullable Boolean environmentReady) {}
