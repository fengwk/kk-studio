package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;

public record ChatSpaceMemberDTO(Long userId, Role role, @Nullable String username) {}
