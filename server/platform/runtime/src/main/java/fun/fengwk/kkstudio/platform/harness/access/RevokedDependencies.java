package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** The grants invalidated by one product mutation, independent of execution kind. */
public record RevokedDependencies(
    @Nullable UUID account,
    @Nullable UUID space,
    @Nullable UUID member,
    List<UUID> agentAssets,
    List<UUID> environmentAssets,
    @Nullable UUID shareOwner,
    List<UUID> agentShares,
    List<UUID> environmentShares,
    List<SpaceAccess.Delegation> edges) {

  public static RevokedDependencies account(UUID user, List<UUID> environments) {
    return new RevokedDependencies(
        user, null, null, List.of(), environments, null, List.of(), List.of(), List.of());
  }

  public static RevokedDependencies asset(boolean environment, UUID asset) {
    return new RevokedDependencies(
        null,
        null,
        null,
        environment ? List.of() : List.of(asset),
        environment ? List.of(asset) : List.of(),
        null,
        List.of(),
        List.of(),
        List.of());
  }

  public static RevokedDependencies space(
      UUID space,
      @Nullable UUID member,
      UUID shareOwner,
      List<UUID> agents,
      List<UUID> environments) {
    return new RevokedDependencies(
        null, space, member, List.of(), List.of(), shareOwner, agents, environments, List.of());
  }

  public static RevokedDependencies delegation(UUID owner, UUID parent, List<UUID> children) {
    return new RevokedDependencies(
        null,
        null,
        null,
        List.of(),
        List.of(),
        null,
        List.of(),
        List.of(),
        children.stream().map(child -> new SpaceAccess.Delegation(owner, parent, child)).toList());
  }

  public @Nullable UUID actor() {
    return account != null ? account : member;
  }

  public boolean matches(TurnIdentity identity) {
    if (identity.actorId().equals(account)
        || identity.agent().ownerId().equals(account)
        || chainAgentIds(identity).stream().anyMatch(agentAssets::contains)
        || (identity.placement() != null
            && environmentAssets.contains(identity.placement().environmentId()))) {
      return true;
    }
    if (space != null && identity.actorId().equals(member) && space.equals(identity.spaceId())) {
      return true;
    }
    if (!edges.isEmpty()) {
      var identityEdges = HarnessTurnAuthorization.delegationEdges(identity);
      if (identityEdges.stream().anyMatch(edges::contains)) {
        return true;
      }
    }
    if (space == null || !space.equals(identity.spaceId())) {
      return false;
    }
    return matchesShare(
            HarnessTurnAuthorization.rootAgentId(identity),
            identity.agent().ownerId(),
            identity.actorId(),
            agentShares)
        || matchesEnvironmentShare(identity);
  }

  /** The share mutation supplies the immutable asset owner, not necessarily the frozen Actor. */
  public boolean matchesRemoteEnvironment(TurnIdentity identity, UUID environmentId) {
    return environmentAssets.contains(environmentId)
        || (environmentShares.contains(environmentId)
            && !identity.actorId().equals(shareOwner)
            && space != null
            && space.equals(identity.spaceId()));
  }

  private boolean matchesShare(UUID assetId, UUID ownerId, UUID actorId, List<UUID> ids) {
    return !ids.isEmpty()
        && shareOwner != null
        && ownerId.equals(shareOwner)
        && !ownerId.equals(actorId)
        && ids.contains(assetId);
  }

  private boolean matchesEnvironmentShare(TurnIdentity identity) {
    var placement = identity.placement();
    return placement != null
        && matchesShare(
            placement.environmentId(),
            placement.environmentOwnerId(),
            identity.actorId(),
            environmentShares);
  }

  private static List<UUID> chainAgentIds(TurnIdentity identity) {
    var chain = new ArrayList<UUID>(identity.delegationPath().size() + 1);
    chain.addAll(identity.delegationPath());
    chain.add(identity.agent().agentId());
    return chain;
  }
}
