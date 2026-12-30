package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCapabilityDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;

import java.time.Instant;
import java.util.List;

public record ChatSpaceEnvironmentDTO(
    Long id,
    String name,
    Long ownerId,
    boolean sharedInSpace,
    EnvironmentStatus status,
    @Nullable Instant statusExpiresAt,
    List<EnvironmentCapabilityDTO> capabilities) {}
