package fun.fengwk.kkstudio.platform.events;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Post-commit domain events emitted whenever account, asset, delegation, or scope access facts
 * shrink. Downstream layers subscribe in independent short transactions without holding
 * cross-module row locks during the primary state transition.
 */
public sealed interface PlatformAccessRevokedEvent {
  enum AssetType {
    ENVIRONMENT,
    AGENT
  }

  record UserDisabled(UUID userId) implements PlatformAccessRevokedEvent {
    public UserDisabled {
      Objects.requireNonNull(userId, "userId");
    }
  }

  record AssetUnavailable(AssetType type, UUID assetId, UUID ownerId, List<UUID> sharedSpaceIds)
      implements PlatformAccessRevokedEvent {
    public AssetUnavailable {
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(assetId, "assetId");
      Objects.requireNonNull(ownerId, "ownerId");
      sharedSpaceIds = List.copyOf(Objects.requireNonNull(sharedSpaceIds, "sharedSpaceIds"));
    }

    public AssetUnavailable(AssetType type, UUID assetId, UUID ownerId) {
      this(type, assetId, ownerId, List.of());
    }
  }

  record AgentDelegationRemoved(UUID ownerId, UUID parentAgentId, List<UUID> removedSubagentIds)
      implements PlatformAccessRevokedEvent {
    public AgentDelegationRemoved {
      Objects.requireNonNull(ownerId, "ownerId");
      Objects.requireNonNull(parentAgentId, "parentAgentId");
      removedSubagentIds =
          List.copyOf(Objects.requireNonNull(removedSubagentIds, "removedSubagentIds"));
    }
  }

  record ScopeAccessChanged(
      UUID scopeId,
      @Nullable UUID removedMemberId,
      @Nullable UUID assetOwnerId,
      List<UUID> revokedAgentIds,
      List<UUID> revokedEnvironmentIds)
      implements PlatformAccessRevokedEvent {
    public ScopeAccessChanged {
      Objects.requireNonNull(scopeId, "scopeId");
      revokedAgentIds = List.copyOf(Objects.requireNonNull(revokedAgentIds, "revokedAgentIds"));
      revokedEnvironmentIds =
          List.copyOf(Objects.requireNonNull(revokedEnvironmentIds, "revokedEnvironmentIds"));
    }
  }
}
