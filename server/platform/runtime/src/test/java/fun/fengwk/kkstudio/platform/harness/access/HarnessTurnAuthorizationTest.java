package fun.fengwk.kkstudio.platform.harness.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Delegation;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Qualification;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Source;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;

import java.util.List;
import java.util.Optional;

class HarnessTurnAuthorizationTest {
  private static final Long ACTOR = 1L;
  private static final Long ROOT = 2L;
  private static final Long SESSION = 3L;
  private static final Long SPACE = 4L;
  private static final Long ENVIRONMENT = 5L;
  private static final Long AGENT = 6L;
  private static final Long AGENT_OWNER = 7L;
  private static final Asset AGENT_ASSET = new Asset(AssetKind.AGENT, AGENT);
  private static final Asset ENVIRONMENT_ASSET = new Asset(AssetKind.ENVIRONMENT, ENVIRONMENT);
  private static final Placement PLACEMENT = new Placement(SPACE, ENVIRONMENT, "/test");
  private static final Long ROOT_AGENT = 20L;
  private static final Long PARENT_AGENT = 21L;
  private static final Long CHILD_AGENT = 22L;
  private static final Asset ROOT_ASSET = new Asset(AssetKind.AGENT, ROOT_AGENT);
  private static final List<Delegation> DELEGATION_CHAIN =
      List.of(
          new Delegation(AGENT_OWNER, ROOT_AGENT, PARENT_AGENT),
          new Delegation(AGENT_OWNER, PARENT_AGENT, CHILD_AGENT));

  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final SpaceRelations relations = mock(SpaceRelations.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final HarnessTurnAuthorization authorization =
      new HarnessTurnAuthorization(harness, relations, access, workspaces);

  @BeforeEach
  void setUp() {
    when(harness.threadRoots(List.of(ROOT)))
        .thenReturn(List.of(new ThreadRoot(ROOT, ROOT, SESSION, ThreadKind.USER)));
    when(relations.placement(SESSION)).thenReturn(Optional.of(PLACEMENT));
    when(relations.lockPlacement(SPACE, SESSION)).thenReturn(Optional.of(PLACEMENT));
    when(workspaces.find(ROOT))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    SESSION, ENVIRONMENT, WorkspaceMode.EXISTING, "/test")));
    when(access.lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), false))
        .thenReturn(
            List.of(
                new Qualification(ENVIRONMENT_ASSET, ACTOR, Source.OWNED),
                new Qualification(AGENT_ASSET, AGENT_OWNER, Source.SHARED)));
  }

  /** Both qualifications precede the placement lock; owner and placement come from locked facts. */
  @Test
  void locksAssetsBeforePlacement() {
    var grant = authorization.lockStart(ACTOR, ROOT, AGENT);
    var order = inOrder(relations, access);
    order.verify(relations).placement(SESSION);
    order.verify(access).lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), false);
    order.verify(relations).lockPlacement(SPACE, SESSION);
    assertEquals(AGENT_OWNER, grant.agentOwnerId());
    assertEquals(SPACE, grant.spaceId());
    assertEquals(new TurnIdentity.Placement(ENVIRONMENT, ACTOR, "/test"), grant.placement());
  }

  @Test
  void threadScopedStartRequiresEnvironmentUseBeforeLockingPlacement() {
    var denied = DomainException.notFound("environment");
    when(access.lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET), false)).thenThrow(denied);

    assertEquals(
        denied, assertThrows(DomainException.class, () -> authorization.lockStart(ACTOR, ROOT)));
    var order = inOrder(relations, access);
    order.verify(relations).placement(SESSION);
    order.verify(access).lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET), false);
    order.verifyNoMoreInteractions();
  }

  /** Branch admission takes the exclusive space guard before assets and placement. */
  @Test
  void branchStartLocksExclusiveSpaceBeforePlacement() {
    when(access.lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), true))
        .thenReturn(
            List.of(
                new Qualification(ENVIRONMENT_ASSET, ACTOR, Source.OWNED),
                new Qualification(AGENT_ASSET, AGENT_OWNER, Source.SHARED)));

    authorization.lockBranchStart(ACTOR, ROOT, AGENT, SPACE);

    var order = inOrder(relations, access);
    order.verify(relations).placement(SESSION);
    order.verify(access).lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), true);
    order.verify(relations).lockPlacement(SPACE, SESSION);
  }

  @Test
  void grantRequiresPlacement() {
    // A successful grant cannot represent an unplaced turn.
    var error =
        assertThrows(
            NullPointerException.class,
            () -> new HarnessTurnAuthorization.Grant(AGENT_OWNER, null, SPACE));
    assertEquals("placement", error.getMessage());
  }

  @Test
  void advisoryGrantIncludesEnvironmentAndDisappearsWhenEnvironmentUseIsLost() {
    when(access.readQualification(ACTOR, AGENT_ASSET, SPACE))
        .thenReturn(Optional.of(new Qualification(AGENT_ASSET, AGENT_OWNER, Source.SHARED)));
    when(access.readQualification(ACTOR, ENVIRONMENT_ASSET, SPACE))
        .thenReturn(Optional.of(new Qualification(ENVIRONMENT_ASSET, ACTOR, Source.OWNED)));

    assertEquals(
        Optional.of(
            new HarnessTurnAuthorization.Grant(
                AGENT_OWNER, new TurnIdentity.Placement(ENVIRONMENT, ACTOR, "/test"), SPACE)),
        authorization.readStartGrant(ACTOR, ROOT, AGENT));

    when(access.readQualification(ACTOR, ENVIRONMENT_ASSET, SPACE)).thenReturn(Optional.empty());
    assertEquals(Optional.empty(), authorization.readStartGrant(ACTOR, ROOT, AGENT));

    when(relations.placement(SESSION)).thenReturn(Optional.empty());
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(DomainException.class, () -> authorization.readStartGrant(ACTOR, ROOT, AGENT))
            .reason());
  }

  /** A new share dependency must not replace the dependency frozen for the actor's turn. */
  @Test
  void rejectsAChangedGrantForTheSameAsset() {
    var grant = authorization.lockStart(ACTOR, ROOT, AGENT);
    var identity =
        new TurnIdentity(
            Long.valueOf(8),
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(AGENT, AGENT_OWNER, "builtin"),
            grant.placement(),
            List.of(),
            0);
    authorization.lockActive(ACTOR, ROOT, identity);
    when(access.lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), false))
        .thenReturn(
            List.of(
                new Qualification(ENVIRONMENT_ASSET, ACTOR, Source.OWNED),
                new Qualification(AGENT_ASSET, Long.valueOf(10), Source.SHARED)));
    var error =
        assertThrows(DomainException.class, () -> authorization.lockActive(ACTOR, ROOT, identity));
    assertEquals("TURN_AUTHORIZATION_CHANGED", error.reason());
  }

  @Test
  void localExecutionSeparatesArchiveFromRevocationOfOriginalGrant() {
    var target = identity(new TurnIdentity.AgentRef(AGENT, AGENT_OWNER, "local"), List.of());
    when(access.lockUseAllowingArchived(
            ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), false, List.of()))
        .thenReturn(
            List.of(
                new Qualification(ENVIRONMENT_ASSET, ACTOR, Source.OWNED),
                new Qualification(AGENT_ASSET, AGENT_OWNER, Source.SHARED)));
    when(relations.isActive(SPACE)).thenReturn(true, false);

    assertTrue(authorization.lockLocalExecution(ROOT, target));
    assertFalse(authorization.lockLocalExecution(ROOT, target));

    when(access.revoked(target)).thenReturn(true);
    assertEquals(
        "TURN_AUTHORIZATION_CHANGED",
        assertThrows(DomainException.class, () -> authorization.lockLocalExecution(ROOT, target))
            .reason());
    authorization.lockActiveForStop(ACTOR, ROOT, target);
  }

  /** A changed placement cannot be accepted using the old set of asset locks. */
  @Test
  void rejectsPlacementChangeWithoutTakingAdditionalAssetLocks() {
    when(relations.lockPlacement(SPACE, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, Long.valueOf(12), "/test")));
    var error =
        assertThrows(DomainException.class, () -> authorization.lockStart(ACTOR, ROOT, AGENT));
    assertEquals("TURN_PLACEMENT_CHANGED", error.reason());
  }

  @Test
  void rejectsChangedFrozenSpaceOrEnvironmentOwner() {
    var grant = authorization.lockStart(ACTOR, ROOT, AGENT);
    var changedSpace =
        new TurnIdentity(
            Long.valueOf(8),
            ACTOR,
            Long.valueOf(13),
            new TurnIdentity.AgentRef(AGENT, AGENT_OWNER, "builtin"),
            grant.placement(),
            List.of(),
            0);
    var changedOwner =
        new TurnIdentity(
            Long.valueOf(8),
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(AGENT, AGENT_OWNER, "builtin"),
            new TurnIdentity.Placement(ENVIRONMENT, Long.valueOf(13), "/test"),
            List.of(),
            0);
    assertEquals(
        "TURN_AUTHORIZATION_CHANGED",
        assertThrows(
                DomainException.class, () -> authorization.lockActive(ACTOR, ROOT, changedSpace))
            .reason());
    assertEquals(
        "TURN_AUTHORIZATION_CHANGED",
        assertThrows(
                DomainException.class, () -> authorization.lockActive(ACTOR, ROOT, changedOwner))
            .reason());
  }

  /** 不属于调用者的回合按不存在处理，且不取得任何锁。 */
  @Test
  void activeTurnOfAnotherActorIsNotFoundBeforeAnyLock() {
    var target = identity(new TurnIdentity.AgentRef(AGENT, AGENT_OWNER, "builtin"), List.of());

    var error =
        assertThrows(
            DomainException.class, () -> authorization.lockActive(Long.valueOf(14), ROOT, target));

    assertEquals("RESOURCE_NOT_FOUND", error.reason());
    verifyNoInteractions(access);
    verify(relations, never()).lockPlacement(any(), any());
  }

  @Test
  void delegatedActiveLocksRevalidateRootAgentAndEveryPathEdge() {
    stubDelegationGrants(ACTOR, AGENT_OWNER);
    var target =
        identity(
            new TurnIdentity.AgentRef(CHILD_AGENT, AGENT_OWNER, "builtin"),
            List.of(ROOT_AGENT, PARENT_AGENT));

    authorization.lockActive(ACTOR, ROOT, target);

    verify(access)
        .lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, ROOT_ASSET), false, DELEGATION_CHAIN);
  }

  @Test
  void delegationLockExtendsParentChainWithChildEdge() {
    stubDelegationGrants(ACTOR, AGENT_OWNER);

    authorization.lockDelegation(ROOT, delegatingParent(), CHILD_AGENT);

    verify(access)
        .lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, ROOT_ASSET), false, DELEGATION_CHAIN);
  }

  /** 重新取得的授权与父回合冻结的所有者不一致时，不能派生子回合。 */
  @Test
  void delegationRejectsAChangedAgentOrEnvironmentOwner() {
    var otherOwner = Long.valueOf(13);

    stubDelegationGrants(ACTOR, otherOwner);
    assertDelegationConflict("TURN_AUTHORIZATION_CHANGED");

    stubDelegationGrants(otherOwner, AGENT_OWNER);
    assertDelegationConflict("TURN_AUTHORIZATION_CHANGED");
  }

  /** 会话改换工作目录或空间后，父回合冻结的位置不再有效。 */
  @Test
  void delegationRejectsAMovedSession() {
    stubDelegationGrants(ACTOR, AGENT_OWNER);

    var otherDirectory = Optional.of(new Placement(SPACE, ENVIRONMENT, "/other"));
    when(relations.placement(SESSION)).thenReturn(otherDirectory);
    when(relations.lockPlacement(SPACE, SESSION)).thenReturn(otherDirectory);
    when(workspaces.find(ROOT))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    SESSION, ENVIRONMENT, WorkspaceMode.EXISTING, "/other")));
    assertDelegationConflict("TURN_AUTHORIZATION_CHANGED");

    when(relations.placement(SESSION))
        .thenReturn(Optional.of(new Placement(Long.valueOf(13), ENVIRONMENT, "/test")));
    assertDelegationConflict("RESOURCE_NOT_FOUND");
  }

  private void assertDelegationConflict(String reason) {
    var error =
        assertThrows(
            DomainException.class,
            () -> authorization.lockDelegation(ROOT, delegatingParent(), CHILD_AGENT));
    assertEquals(reason, error.reason());
  }

  private void stubDelegationGrants(Long environmentOwner, Long agentOwner) {
    when(access.lockUse(
            ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, ROOT_ASSET), false, DELEGATION_CHAIN))
        .thenReturn(
            List.of(
                new Qualification(ENVIRONMENT_ASSET, environmentOwner, Source.OWNED),
                new Qualification(ROOT_ASSET, agentOwner, Source.SHARED)));
  }

  private static TurnIdentity delegatingParent() {
    return identity(
        new TurnIdentity.AgentRef(PARENT_AGENT, AGENT_OWNER, "builtin"), List.of(ROOT_AGENT));
  }

  private static TurnIdentity identity(TurnIdentity.AgentRef agent, List<Long> delegationPath) {
    return new TurnIdentity(
        Long.valueOf(8),
        ACTOR,
        SPACE,
        agent,
        new TurnIdentity.Placement(ENVIRONMENT, ACTOR, "/test"),
        delegationPath,
        0);
  }
}
