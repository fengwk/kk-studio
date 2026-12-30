package fun.fengwk.kkstudio.platform.harness.access;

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
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, new UUID(0, 99), ROOT_SESSION, ThreadKind.USER)));
    assertTrue(lookup.authorize(active).isEmpty());

    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, new UUID(0, 98), ThreadKind.USER)));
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
        .thenReturn(Optional.of(new Placement(new UUID(0, 14), ENVIRONMENT, "/work")));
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

  private static TurnIdentity turn(List<UUID> delegationPath) {
    return new TurnIdentity(
        new UUID(0, 12),
        ACTOR,
        SPACE,
        new TurnIdentity.AgentRef(CHILD_AGENT, OWNER, "builtin"),
        new TurnIdentity.Placement(ENVIRONMENT, ENVIRONMENT_OWNER, "/work"),
        delegationPath,
        0);
  }
}
