package fun.fengwk.kkstudio.platform.events;

import java.util.List;
import java.util.Objects;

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

  record UserDisabled(Long userId) implements PlatformAccessRevokedEvent {
    public UserDisabled {
      Objects.requireNonNull(userId, "userId");
    }
  }

  record AssetUnavailable(AssetType type, Long assetId, Long ownerId)
      implements PlatformAccessRevokedEvent {
    public AssetUnavailable {
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(assetId, "assetId");
      Objects.requireNonNull(ownerId, "ownerId");
    }
  }

  record AgentDelegationRemoved(Long ownerId, Long parentAgentId, List<Long> removedSubagentIds)
      implements PlatformAccessRevokedEvent {
    public AgentDelegationRemoved {
      Objects.requireNonNull(ownerId, "ownerId");
      Objects.requireNonNull(parentAgentId, "parentAgentId");
      removedSubagentIds =
          List.copyOf(Objects.requireNonNull(removedSubagentIds, "removedSubagentIds"));
    }
  }

  record ScopeAccessChanged(Long scopeId, Long removedMemberId)
      implements PlatformAccessRevokedEvent {
    public ScopeAccessChanged {
      Objects.requireNonNull(scopeId, "scopeId");
      Objects.requireNonNull(removedMemberId, "removedMemberId");
    }
  }
}
