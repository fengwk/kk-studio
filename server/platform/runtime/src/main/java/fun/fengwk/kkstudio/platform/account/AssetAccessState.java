package fun.fengwk.kkstudio.platform.account;

/** Minimum platform-owned facts needed to authorize direct use of an asset. */
public record AssetAccessState(Long ownerUserId, boolean deleted, boolean ownerEnabled) {}
