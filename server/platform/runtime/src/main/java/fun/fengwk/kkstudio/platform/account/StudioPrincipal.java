package fun.fengwk.kkstudio.platform.account;

import fun.fengwk.kkstudio.platform.account.dto.StudioRole;

import java.util.UUID;

public record StudioPrincipal(UUID userId, String username, StudioRole role) {}
