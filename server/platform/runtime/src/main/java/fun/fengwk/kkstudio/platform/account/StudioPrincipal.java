package fun.fengwk.kkstudio.platform.account;

import fun.fengwk.kkstudio.platform.account.role.StudioRole;

import java.util.UUID;

public record StudioPrincipal(UUID userId, StudioRole role) {}
