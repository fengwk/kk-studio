package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Qualification;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Source;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Placement;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

class HarnessTurnAuthorizationTest {
  private static final UUID ACTOR = new UUID(0, 1);
  private static final UUID ROOT = new UUID(0, 2);
  private static final UUID SESSION = new UUID(0, 3);
  private static final UUID SPACE = new UUID(0, 4);
  private static final UUID ENVIRONMENT = new UUID(0, 5);
  private static final UUID AGENT = new UUID(0, 6);
  private static final UUID AGENT_OWNER = new UUID(0, 7);
  private static final Asset AGENT_ASSET = new Asset(AssetKind.AGENT, AGENT);
  private static final Asset ENVIRONMENT_ASSET = new Asset(AssetKind.ENVIRONMENT, ENVIRONMENT);
  private static final Placement PLACEMENT = new Placement(SPACE, ENVIRONMENT, "/test");

  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final ChatSpaceRelations relations = mock(ChatSpaceRelations.class);
  private final ChatSpaceAccess access = mock(ChatSpaceAccess.class);
  private final HarnessTurnAuthorization authorization =
      new HarnessTurnAuthorization(harness, relations, access);

  @BeforeEach
  void setUp() {
    when(harness.threadRoots(List.of(ROOT)))
        .thenReturn(List.of(new ThreadRoot(ROOT, ROOT, SESSION, ThreadKind.USER)));
    when(relations.placement(ItemKind.SESSION, SESSION)).thenReturn(Optional.of(PLACEMENT));
    when(relations.lockPlacement(SPACE, ItemKind.SESSION, SESSION))
        .thenReturn(Optional.of(PLACEMENT));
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
    order.verify(relations).placement(ItemKind.SESSION, SESSION);
    order.verify(access).lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), false);
    order.verify(relations).lockPlacement(SPACE, ItemKind.SESSION, SESSION);
    assertEquals(AGENT_OWNER, grant.agentOwnerId());
    assertEquals(new TurnIdentity.Placement(ENVIRONMENT, "/test"), grant.placement());
  }

  @Test
  void threadScopedStartRequiresEnvironmentUseBeforeLockingPlacement() {
    var denied = DomainException.notFound("environment");
    when(access.lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET), false)).thenThrow(denied);

    assertEquals(
        denied, assertThrows(DomainException.class, () -> authorization.lockStart(ACTOR, ROOT)));
    var order = inOrder(relations, access);
    order.verify(relations).placement(ItemKind.SESSION, SESSION);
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
    order.verify(relations).placement(ItemKind.SESSION, SESSION);
    order.verify(access).lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), true);
    order.verify(relations).lockPlacement(SPACE, ItemKind.SESSION, SESSION);
  }

  /**
   * A placed session can execute without an Environment, while retaining its space and Agent grant.
   */
  @Test
  void locksOnlyAgentWhenPlacementHasNoEnvironment() {
    var placement = Optional.of(new Placement(SPACE, null, null));
    when(relations.placement(ItemKind.SESSION, SESSION)).thenReturn(placement);
    when(relations.lockPlacement(SPACE, ItemKind.SESSION, SESSION)).thenReturn(placement);
    when(access.lockUse(ACTOR, SPACE, List.of(AGENT_ASSET), false))
        .thenReturn(List.of(new Qualification(AGENT_ASSET, AGENT_OWNER, Source.SHARED)));
    var grant = authorization.lockStart(ACTOR, ROOT, AGENT);
    var order = inOrder(access, relations);
    order.verify(access).lockUse(ACTOR, SPACE, List.of(AGENT_ASSET), false);
    order.verify(relations).lockPlacement(SPACE, ItemKind.SESSION, SESSION);
    assertEquals(AGENT_OWNER, grant.agentOwnerId());
    assertNull(grant.placement());
  }

  /** A new share dependency must not replace the dependency frozen for the actor's turn. */
  @Test
  void rejectsAChangedGrantForTheSameAsset() {
    var grant = authorization.lockStart(ACTOR, ROOT, AGENT);
    var identity =
        new TurnIdentity(
            new UUID(0, 8),
            ACTOR,
            new TurnIdentity.AgentSnapshot(
                AGENT, AGENT_OWNER, "1", "builtin", branchSettings(), "{}"),
            grant.placement(),
            grant.authorizationSource(),
            new UUID(0, 9));
    authorization.lockActive(ACTOR, ROOT, identity);
    when(access.lockUse(ACTOR, SPACE, List.of(ENVIRONMENT_ASSET, AGENT_ASSET), false))
        .thenReturn(
            List.of(
                new Qualification(ENVIRONMENT_ASSET, ACTOR, Source.OWNED),
                new Qualification(AGENT_ASSET, new UUID(0, 10), Source.SHARED)));
    var error =
        assertThrows(DomainException.class, () -> authorization.lockActive(ACTOR, ROOT, identity));
    assertEquals("TURN_AUTHORIZATION_CHANGED", error.reason());
  }

  /** A changed placement cannot be accepted using the old set of asset locks. */
  @Test
  void rejectsPlacementChangeWithoutTakingAdditionalAssetLocks() {
    when(relations.lockPlacement(SPACE, ItemKind.SESSION, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, new UUID(0, 12), "/test")));
    var error =
        assertThrows(DomainException.class, () -> authorization.lockStart(ACTOR, ROOT, AGENT));
    assertEquals("TURN_PLACEMENT_CHANGED", error.reason());
  }
}
