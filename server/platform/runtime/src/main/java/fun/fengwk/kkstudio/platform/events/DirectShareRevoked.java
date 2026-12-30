package fun.fengwk.kkstudio.platform.events;

import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;

public record DirectShareRevoked(AssetType type, Long assetId, Long ownerId, Long userId) {}
