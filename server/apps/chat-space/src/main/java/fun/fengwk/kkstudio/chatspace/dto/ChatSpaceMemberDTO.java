package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;

import java.util.UUID;

public record ChatSpaceMemberDTO(UUID userId, Role role, @Nullable String username) {}
