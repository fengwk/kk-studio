package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;

import java.util.ArrayList;
import java.util.List;

/** The grants invalidated by one product mutation, independent of execution kind. */
public record RevokedDependencies(
    @Nullable Long account,
    @Nullable Long space,
    @Nullable Long member,
    List<Long> agentAssets,
    List<Long> environmentAssets,
    @Nullable DirectShareRevoked share,
    List<SpaceAccess.Delegation> edges) {

  public static RevokedDependencies account(Long user, List<Long> environments) {
    return new RevokedDependencies(user, null, null, List.of(), environments, null, List.of());
  }

  public static RevokedDependencies asset(boolean environment, Long asset) {
    return new RevokedDependencies(
        null,
        null,
        null,
        environment ? List.of() : List.of(asset),
        environment ? List.of(asset) : List.of(),
        null,
        List.of());
  }

  public static RevokedDependencies space(Long space, Long member) {
    return new RevokedDependencies(null, space, member, List.of(), List.of(), null, List.of());
  }

  public static RevokedDependencies share(DirectShareRevoked event) {
    return new RevokedDependencies(
        null,
        null,
        null,
        event.type() == AssetType.AGENT ? List.of(event.assetId()) : List.of(),
        event.type() == AssetType.ENVIRONMENT ? List.of(event.assetId()) : List.of(),
        event,
        List.of());
  }

  public static RevokedDependencies delegation(Long owner, Long parent, List<Long> children) {
    return new RevokedDependencies(
        null,
        null,
        null,
        List.of(),
        List.of(),
        null,
        children.stream().map(child -> new SpaceAccess.Delegation(owner, parent, child)).toList());
  }

  private boolean recipient(TurnIdentity identity) {
    return share != null
        && identity.actorId().equals(share.userId())
        && !identity.actorId().equals(share.ownerId());
  }

  public boolean matches(TurnIdentity identity) {
    if (share != null) {
      if (!recipient(identity)) {
        return false;
      }
      return switch (share.type()) {
        case AGENT -> identity.agent().ownerId().equals(share.ownerId())
            && HarnessTurnAuthorization.rootAgentId(identity).equals(share.assetId());
        case ENVIRONMENT -> identity.placement() != null
            && identity.placement().environmentOwnerId().equals(share.ownerId())
            && identity.placement().environmentId().equals(share.assetId());
      };
    }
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
    return !edges.isEmpty()
        && HarnessTurnAuthorization.delegationEdges(identity).stream().anyMatch(edges::contains);
  }

  public boolean matchesRemoteEnvironment(TurnIdentity identity, Long environmentId) {
    return environmentAssets.contains(environmentId) && (share == null || recipient(identity));
  }

  private static List<Long> chainAgentIds(TurnIdentity identity) {
    var chain = new ArrayList<Long>(identity.delegationPath().size() + 1);
    chain.addAll(identity.delegationPath());
    chain.add(identity.agent().agentId());
    return chain;
  }
}
