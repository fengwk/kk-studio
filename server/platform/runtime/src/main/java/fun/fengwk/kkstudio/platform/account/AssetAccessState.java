package fun.fengwk.kkstudio.platform.account;

import java.util.UUID;

/** Minimum platform-owned facts needed to authorize direct use of an asset. */
public record AssetAccessState(UUID ownerUserId, boolean deleted, boolean ownerEnabled) {}
