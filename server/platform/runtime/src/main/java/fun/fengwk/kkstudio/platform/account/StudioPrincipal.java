package fun.fengwk.kkstudio.platform.account;

import fun.fengwk.kkstudio.platform.account.role.StudioRole;

public record StudioPrincipal(Long userId, StudioRole role) {}
