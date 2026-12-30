package fun.fengwk.kkstudio.platform.harness.access;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Delegation;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.util.List;
import java.util.Optional;

class HarnessExecutionLookupTest {
  private static final Long ACTOR = id(1);
  private static final Long SPACE = id(2);
  private static final Long ROOT_SESSION = id(3);
  private static final Long CHILD_SESSION = id(4);
  private static final Long ROOT_THREAD = id(5);
  private static final Long ENVIRONMENT = id(6);
  private static final Long ROOT_AGENT = id(7);
  private static final Long PARENT_AGENT = id(8);
  private static final Long CHILD_AGENT = id(9);
  private static final Long OWNER = id(10);
  private static final Long ENVIRONMENT_OWNER = id(11);

  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final HarnessPlacementQuery placements = mock(HarnessPlacementQuery.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final HarnessExecutionLookup lookup =
      new HarnessExecutionLookup(runtimes, access, placements, workspaces);

  @BeforeEach
  void setUp() {
    when(workspaces.find(ROOT_THREAD))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    ROOT_SESSION, ENVIRONMENT, WorkspaceMode.EXISTING, "/work")));
  }

  @Test
  void delegatedExecutionKeepsChildSessionAndTargetsPublicRootTemp() {
    var chain =
        List.of(
            new Delegation(OWNER, ROOT_AGENT, PARENT_AGENT),
            new Delegation(OWNER, PARENT_AGENT, CHILD_AGENT));
    var turn = turn(List.of(ROOT_AGENT, PARENT_AGENT));
    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.USER)));
    when(access.visiblePlacement(ACTOR, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/work")));
    var active =
        new ActiveExecution(turn, CHILD_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT));

    var result = lookup.authorize(active);

    Execution execution =
        new Execution(
            turn.controlId(),
            ACTOR,
            CHILD_SESSION,
            ROOT_SESSION,
            ROOT_THREAD,
            SPACE,
            ENVIRONMENT,
            "/work",
            CHILD_AGENT);
    assertEquals(Optional.of(execution), result);
    assertEquals(
        new TempExecutionTarget(ACTOR, SPACE, ROOT_SESSION, ROOT_THREAD, ENVIRONMENT, "/work"),
        result.orElseThrow().tempTarget());
    verify(access, never()).visiblePlacement(ACTOR, CHILD_SESSION);
    assertEquals(chain, HarnessTurnAuthorization.delegationEdges(turn));
    assertEquals(ROOT_AGENT, HarnessTurnAuthorization.rootAgentId(turn));
    verify(access).revoked(turn);
  }

  @Test
  void rejectsNonPublicOrMismatchedRootIdentity() {
    var turn = turn(List.of(ROOT_AGENT, PARENT_AGENT));
    when(access.visiblePlacement(ACTOR, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/work")));
    var active =
        new ActiveExecution(turn, CHILD_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT));

    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.SUBAGENT)));
    assertTrue(lookup.authorize(active).isEmpty());

    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(List.of(new ThreadRoot(ROOT_THREAD, id(99), ROOT_SESSION, ThreadKind.USER)));
    assertTrue(lookup.authorize(active).isEmpty());

    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, id(98), ThreadKind.USER)));
    assertTrue(lookup.authorize(active).isEmpty());

    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.USER)));
    when(workspaces.find(ROOT_THREAD))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    CHILD_SESSION, ENVIRONMENT, WorkspaceMode.EXISTING, "/work")));
    assertTrue(lookup.authorize(active).isEmpty());

    when(workspaces.find(ROOT_THREAD)).thenReturn(Optional.empty());
    assertTrue(lookup.authorize(active).isEmpty());
  }

  @Test
  void delegatedExecutionRejectsMissingFrozenEdgeOrChangedSpace() {
    var turn = turn(List.of(ROOT_AGENT));
    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.USER)));
    when(access.visiblePlacement(ACTOR, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/work")));
    when(access.revoked(turn)).thenReturn(true);
    var active =
        new ActiveExecution(turn, CHILD_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT));
    assertTrue(lookup.authorize(active).isEmpty());

    when(access.revoked(turn)).thenReturn(false);
    when(access.visiblePlacement(ACTOR, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(id(14), ENVIRONMENT, "/work")));
    assertTrue(lookup.authorize(active).isEmpty());
  }

  @Test
  void undelegatedRootRejectsSessionMismatch() {
    var turn = turn(List.of());
    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.USER)));
    when(access.visiblePlacement(ACTOR, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/work")));
    var active =
        new ActiveExecution(turn, CHILD_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT));
    assertTrue(lookup.authorize(active).isEmpty());
  }

  private static TurnIdentity turn(List<Long> delegationPath) {
    return new TurnIdentity(
        id(12),
        ACTOR,
        SPACE,
        new TurnIdentity.AgentRef(CHILD_AGENT, OWNER, "builtin"),
        new TurnIdentity.Placement(ENVIRONMENT, ENVIRONMENT_OWNER, "/work"),
        delegationPath,
        0);
  }
}
