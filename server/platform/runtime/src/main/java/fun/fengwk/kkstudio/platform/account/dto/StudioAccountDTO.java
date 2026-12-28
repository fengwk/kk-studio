package fun.fengwk.kkstudio.platform.account.dto;

import fun.fengwk.kkstudio.platform.account.role.StudioRole;

import java.util.UUID;

public record StudioAccountDTO(UUID id, String username, StudioRole role) {}
