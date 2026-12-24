package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.SpaceAccess.Delegation;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.Placement;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

class HarnessExecutionLookupTest {
  private static final UUID ACTOR = new UUID(0, 1);
  private static final UUID SPACE = new UUID(0, 2);
  private static final UUID ROOT_SESSION = new UUID(0, 3);
  private static final UUID CHILD_SESSION = new UUID(0, 4);
  private static final UUID ROOT_THREAD = new UUID(0, 5);
  private static final UUID ENVIRONMENT = new UUID(0, 6);
  private static final UUID ROOT_AGENT = new UUID(0, 7);
  private static final UUID PARENT_AGENT = new UUID(0, 8);
  private static final UUID CHILD_AGENT = new UUID(0, 9);
  private static final UUID OWNER = new UUID(0, 10);
  private static final UUID ENVIRONMENT_OWNER = new UUID(0, 11);

  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final AgentAccessQuery agents = mock(AgentAccessQuery.class);
  private final HarnessPlacementQuery placements = mock(HarnessPlacementQuery.class);
  private final HarnessExecutionLookup lookup =
      new HarnessExecutionLookup(runtimes, access, agents, placements);

  @Test
  void delegatedExecutionUsesRootAgentAndFrozenChainEdges() {
    var chain =
        List.of(
            new Delegation(OWNER, ROOT_AGENT, PARENT_AGENT),
            new Delegation(OWNER, PARENT_AGENT, CHILD_AGENT));
    var turn =
        new TurnIdentity(
            new UUID(0, 12),
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(CHILD_AGENT, OWNER, "builtin"),
            new TurnIdentity.Placement(ENVIRONMENT, ENVIRONMENT_OWNER, "/work"),
            List.of(ROOT_AGENT, PARENT_AGENT),
            new UUID(0, 13),
            0);
    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.SUBAGENT)));
    when(access.visiblePlacement(ACTOR, ItemKind.SESSION, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/work")));
    when(access.canUseEnv(ACTOR, ENVIRONMENT, SPACE)).thenReturn(true);
    when(access.canUseDelegations(chain)).thenReturn(true);
    when(agents.find(ROOT_AGENT)).thenReturn(Optional.of(new AssetAccessState(OWNER, false, true)));
    when(access.canUseAgent(ACTOR, ROOT_AGENT, SPACE)).thenReturn(true);
    var active =
        new ActiveExecution(turn, CHILD_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT));

    var result = lookup.authorize(active);

    assertEquals(
        new Execution(
            turn.turnId(), ACTOR, CHILD_SESSION, ROOT_THREAD, SPACE, ENVIRONMENT, "/work"),
        result.orElseThrow());
    verify(access).canUseDelegations(chain);
    verify(agents).find(ROOT_AGENT);
  }

  @Test
  void delegatedExecutionRejectsMissingFrozenEdgeOrChangedSpace() {
    var chain = List.of(new Delegation(OWNER, ROOT_AGENT, PARENT_AGENT));
    var turn =
        new TurnIdentity(
            new UUID(0, 12),
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(PARENT_AGENT, OWNER, "builtin"),
            new TurnIdentity.Placement(ENVIRONMENT, ENVIRONMENT_OWNER, "/work"),
            List.of(ROOT_AGENT),
            new UUID(0, 13),
            0);
    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.SUBAGENT)));
    when(access.visiblePlacement(ACTOR, ItemKind.SESSION, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/work")));
    when(access.canUseEnv(ACTOR, ENVIRONMENT, SPACE)).thenReturn(true);
    when(access.canUseDelegations(chain)).thenReturn(false);
    var active =
        new ActiveExecution(turn, CHILD_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT));
    assertTrue(lookup.authorize(active).isEmpty());

    when(access.canUseDelegations(chain)).thenReturn(true);
    when(access.visiblePlacement(ACTOR, ItemKind.SESSION, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(new UUID(0, 14), ENVIRONMENT, "/work")));
    assertTrue(lookup.authorize(active).isEmpty());
  }
}
