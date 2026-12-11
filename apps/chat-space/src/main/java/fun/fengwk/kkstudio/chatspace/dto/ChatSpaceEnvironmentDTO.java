package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCapabilityDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ChatSpaceEnvironmentDTO(
    UUID id,
    String name,
    UUID ownerId,
    boolean sharedInSpace,
    EnvironmentStatus status,
    boolean ready,
    @Nullable Instant statusExpiresAt,
    List<EnvironmentCapabilityDTO> capabilities) {}
