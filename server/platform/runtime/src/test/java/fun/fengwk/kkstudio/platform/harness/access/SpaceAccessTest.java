package fun.fengwk.kkstudio.platform.harness.access;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.account.DirectShareRepository.Grant;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.Edge;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Member;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

class SpaceAccessTest {
  @Test
  void executionGrantsBatchSharedDelegationEdgesOnce() {
    var agents = mock(AgentAccessQuery.class);
    var access =
        new SpaceAccess(
            mock(SpaceRelations.class),
            mock(StudioUserLock.class),
            mock(JdbcClient.class),
            mock(EnvironmentAccessQuery.class),
            agents,
            mock(EnvironmentShareService.class),
            mock(AgentShareService.class));
    Long owner = nextTestId();
    Long space = nextTestId();
    Long root = nextTestId();
    Long middle = nextTestId();
    Long leaf = nextTestId();
    var parent =
        new TurnIdentity(
            nextTestId(),
            owner,
            space,
            new TurnIdentity.AgentRef(middle, owner, "builtin"),
            null,
            List.of(root));
    var child =
        new TurnIdentity(
            nextTestId(),
            owner,
            space,
            new TurnIdentity.AgentRef(leaf, owner, "builtin"),
            null,
            List.of(root, middle));

    access.executionGrants(
        List.of(new ExecutionGrants.Check(parent), new ExecutionGrants.Check(child)));

    verify(agents).activeOwners(Set.of(root, middle, leaf));
    verify(agents).delegations(Set.of(new Edge(root, middle), new Edge(middle, leaf)));
    verifyNoMoreInteractions(agents);
  }

  @Test
  void independentEnvironmentUsesOnlyCurrentRecipientGrantAfterParticipantAndAssetLocks() {
    var relations = mock(SpaceRelations.class);
    var users = mock(StudioUserLock.class);
    var jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var environments = mock(EnvironmentAccessQuery.class);
    var shares = mock(EnvironmentShareService.class);
    var access = new SpaceAccess(relations, users, jdbc, environments, null, shares, null);
    when(jdbc.sql(anyString()).param("id", 2L).query(Boolean.class).optional())
        .thenReturn(Optional.of(true));
    var state = Optional.of(new AssetAccessState(1L, false, true));
    when(environments.find(3L)).thenReturn(state);
    when(environments.lock(3L)).thenReturn(state);
    when(users.availability(Set.of(1L, 2L), true))
        .thenReturn(new StudioUserLock.Availability(false, null));
    assertFalse(access.canUseEnvironment(2L, 3L));
    when(shares.currentGrants(2L, Set.of(3L))).thenReturn(Set.of(3L));
    assertTrue(access.canUseEnvironment(2L, 3L));
    assertThrows(DomainException.class, () -> access.lockEnvironmentUse(2L, 3L));
    var order = inOrder(users, environments, shares);
    order.verify(users).availability(Set.of(1L, 2L), true);
    order.verify(environments).lock(3L);
    order.verify(shares).lockGrant(2L, 3L);
    when(shares.lockGrant(2L, 3L)).thenReturn(true);
    access.lockEnvironmentUse(2L, 3L);
    verifyNoInteractions(relations);
  }

  @Test
  void forkLocksSpacesByIdBeforeTargetAssetsAndRechecksSourceMembership() {
    var relations = mock(SpaceRelations.class);
    var users = mock(StudioUserLock.class);
    var jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var environments = mock(EnvironmentAccessQuery.class);
    var access = new SpaceAccess(relations, users, jdbc, environments, null, null, null);
    when(jdbc.sql(anyString()).param("id", 2L).query(Boolean.class).optional())
        .thenReturn(Optional.of(true));
    when(users.availability(Set.of(2L), true))
        .thenReturn(new StudioUserLock.Availability(false, null));
    when(relations.membership(4L, 2L)).thenReturn(true);
    when(relations.lockMembership(4L, 2L, true)).thenReturn(true);
    when(relations.lockMembership(9L, 2L, false)).thenReturn(true, false);
    var host = Optional.of(new AssetAccessState(2L, false, true));
    when(environments.find(7L)).thenReturn(host);
    when(environments.lock(7L)).thenReturn(host);
    when(relations.lockPlacement(9L, 8L))
        .thenReturn(Optional.of(new SpaceRelations.Placement(9L, 7L, "/source")));
    access.lockFork(2L, 9L, 8L, 4L, 7L);
    var order = inOrder(relations, environments);
    order.verify(relations).lockMembership(4L, 2L, true);
    order.verify(relations).lockMembership(9L, 2L, false);
    order.verify(environments).lock(7L);
    order.verify(relations).lockPlacement(9L, 8L);
    assertThrows(DomainException.class, () -> access.lockFork(2L, 9L, 8L, 4L, 7L));
    verify(environments).lock(7L);
  }

  @Test
  void actorAloneNeedsMembershipAndOnlyRootAndEnvironmentNeedDirectGrants() {
    var relations = mock(SpaceRelations.class);
    var users = mock(StudioUserLock.class);
    var jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var agents = mock(AgentAccessQuery.class);
    var environments = mock(EnvironmentAccessQuery.class);
    var agentShares = mock(AgentShareService.class);
    var environmentShares = mock(EnvironmentShareService.class);
    var access =
        new SpaceAccess(
            relations, users, jdbc, environments, agents, environmentShares, agentShares);
    when(jdbc.sql(anyString()).param("id", 2L).query(Boolean.class).optional())
        .thenReturn(Optional.of(true));
    when(relations.membership(4L, 2L)).thenReturn(true);
    when(relations.lockMembership(4L, 2L, false)).thenReturn(true);
    when(users.availability(Set.of(1L, 2L, 3L), true))
        .thenReturn(new StudioUserLock.Availability(false, null));
    var host = Optional.of(new AssetAccessState(3L, false, true));
    when(environments.find(7L)).thenReturn(host);
    when(environments.lock(7L)).thenReturn(host);
    var agent = Optional.of(new AssetAccessState(1L, false, true));
    for (var id : List.of(5L, 6L)) {
      when(agents.find(id)).thenReturn(agent);
      when(agents.lock(id)).thenReturn(agent);
    }
    when(agents.lockDelegation(1L, 6L, 5L)).thenReturn(true);
    when(environmentShares.lockGrant(2L, 7L)).thenReturn(true);
    when(agentShares.lockGrant(2L, 6L)).thenReturn(true);
    var root = new SpaceAccess.Asset(SpaceRelations.AssetKind.AGENT, 6L);
    var environment = new SpaceAccess.Asset(SpaceRelations.AssetKind.ENVIRONMENT, 7L);
    access.lockUse(
        2L, 4L, List.of(root, environment), false, List.of(new SpaceAccess.Delegation(1L, 6L, 5L)));
    var order = inOrder(users, relations, environments, agents, agentShares, environmentShares);
    order.verify(users).availability(Set.of(1L, 2L, 3L), true);
    order.verify(relations).lockMembership(4L, 2L, false);
    order.verify(environments).lock(7L);
    order.verify(agents).lock(5L);
    order.verify(agents).lock(6L);
    order.verify(agents).lockDelegation(1L, 6L, 5L);
    order.verify(environmentShares).lockGrant(2L, 7L);
    order.verify(agentShares).lockGrant(2L, 6L);
    verifyNoMoreInteractions(agentShares, environmentShares);
  }

  @Test
  void sameSpaceAndDelegationDoNotTransferGrantsBetweenActors() {
    var relations = mock(SpaceRelations.class);
    var users = mock(StudioUserLock.class);
    var agents = mock(AgentAccessQuery.class);
    var environments = mock(EnvironmentAccessQuery.class);
    var agentShares = mock(AgentShareService.class);
    var environmentShares = mock(EnvironmentShareService.class);
    var access =
        new SpaceAccess(
            relations, users, null, environments, agents, environmentShares, agentShares);
    var enabled = new StudioUserLock.Availability(false, null);
    when(users.availabilityByUser(Set.of(1L, 2L, 3L)))
        .thenReturn(Map.of(1L, enabled, 2L, enabled, 3L, enabled));
    var members = Set.of(new Member(4L, 2L), new Member(4L, 3L));
    when(relations.memberships(members)).thenReturn(members);
    when(agents.activeOwners(Set.of(5L, 6L))).thenReturn(Map.of(5L, 1L, 6L, 1L));
    when(agents.delegations(Set.of(new Edge(5L, 6L)))).thenReturn(Set.of(new Edge(5L, 6L)));
    when(environments.activeOwners(Set.of(7L, 8L))).thenReturn(Map.of(7L, 1L, 8L, 1L));
    var roots = Set.of(new Grant(2L, 5L), new Grant(3L, 5L));
    when(agentShares.currentGrants(roots)).thenReturn(Set.of(new Grant(2L, 5L)));
    var endpoints = Set.of(new Grant(2L, 7L), new Grant(3L, 7L), new Grant(2L, 8L));
    when(environmentShares.currentGrants(endpoints))
        .thenReturn(Set.of(new Grant(2L, 7L), new Grant(3L, 7L)));
    var child = new TurnIdentity.AgentRef(6L, 1L, "builtin");
    var placement = new TurnIdentity.Placement(7L, 1L, "/work");
    var first =
        new ExecutionGrants.Check(new TurnIdentity(9L, 2L, 4L, child, placement, List.of(5L)));
    var second =
        new ExecutionGrants.Check(new TurnIdentity(10L, 3L, 4L, child, placement, List.of(5L)));
    var remote = new ExecutionGrants.Check(first.turn(), List.of(8L));
    var grants = access.executionGrants(List.of(first, second, remote));
    assertFalse(grants.revoked(first));
    assertTrue(grants.revoked(second));
    assertTrue(grants.revoked(remote));
    verify(agentShares).currentGrants(roots);
    verify(environmentShares).currentGrants(endpoints);
    var revoked = RevokedDependencies.share(new DirectShareRevoked(AssetType.AGENT, 5L, 1L, 2L));
    assertTrue(revoked.matches(first.turn()));
    assertFalse(revoked.matches(second.turn()));
    var endpoint =
        RevokedDependencies.share(new DirectShareRevoked(AssetType.ENVIRONMENT, 8L, 1L, 2L));
    assertTrue(endpoint.matchesRemoteEnvironment(first.turn(), 8L));
    assertFalse(endpoint.matchesRemoteEnvironment(second.turn(), 8L));
  }

  @Test
  void emptyDelegationBatchDoesNotQuery() {
    var jdbc = mock(JdbcClient.class);
    assertTrue(new AgentAccessQuery(jdbc).delegations(Set.of()).isEmpty());
    verifyNoInteractions(jdbc);
  }

  @Test
  void evenPersonalEnvironmentUploadsRequireActiveMembershipAndAvailableAsset() {
    Long actor = nextTestId();
    Long environment = nextTestId();
    Long space = nextTestId();
    var relations = mock(SpaceRelations.class);
    var environments = mock(EnvironmentAccessQuery.class);
    var jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var access = new SpaceAccess(relations, null, jdbc, environments, null, null, null);
    when(jdbc.sql(anyString()).param("id", actor).query(Boolean.class).optional())
        .thenReturn(Optional.of(true));
    when(environments.find(environment))
        .thenReturn(Optional.of(new AssetAccessState(actor, false, true)));
    assertFalse(access.canUploadTemp(actor, environment, space));
    when(relations.membership(space, actor)).thenReturn(true);
    assertTrue(access.canUploadTemp(actor, environment, space));
    when(relations.membership(space, actor)).thenReturn(false);
    assertFalse(access.canUploadTemp(actor, environment, space));
    assertTrue(access.canUseEnvironment(actor, environment));
    when(relations.membership(space, actor)).thenReturn(true);
    when(environments.find(environment))
        .thenReturn(Optional.of(new AssetAccessState(actor, true, true)));
    assertFalse(access.canUploadTemp(actor, environment, space));
  }
}
