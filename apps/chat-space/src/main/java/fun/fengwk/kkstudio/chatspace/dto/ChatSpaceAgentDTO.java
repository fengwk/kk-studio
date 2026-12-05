package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceAgentDTO(
    UUID id, String name, @Nullable String description, String driver, @Nullable String runtime) {}
