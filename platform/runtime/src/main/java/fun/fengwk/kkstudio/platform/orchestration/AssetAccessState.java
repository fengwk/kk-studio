package fun.fengwk.kkstudio.platform.orchestration;

import java.util.UUID;

/** Minimum platform-owned facts needed to authorize direct use of an asset. */
public record AssetAccessState(UUID ownerUserId, boolean archived, boolean ownerEnabled) {}
