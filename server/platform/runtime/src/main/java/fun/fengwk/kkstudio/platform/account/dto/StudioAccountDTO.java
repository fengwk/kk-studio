package fun.fengwk.kkstudio.platform.account.dto;

import fun.fengwk.kkstudio.platform.account.role.StudioRole;

public record StudioAccountDTO(Long id, String username, StudioRole role) {}
