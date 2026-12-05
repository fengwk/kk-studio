package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Role;

import java.util.UUID;

public record ChatSpaceMemberDTO(UUID userId, Role role, @Nullable String username) {}
