package fun.fengwk.kkstudio.platform.harness.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
  private static final Long ACTOR = 1L;
  private static final Long SPACE = 2L;
  private static final Long ROOT_SESSION = 3L;
  private static final Long CHILD_SESSION = 4L;
  private static final Long ROOT_THREAD = 5L;
  private static final Long ENVIRONMENT = 6L;
  private static final Long ROOT_AGENT = 7L;
  private static final Long PARENT_AGENT = 8L;
  private static final Long CHILD_AGENT = 9L;
  private static final Long OWNER = 10L;
  private static final Long ENVIRONMENT_OWNER = 11L;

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
        .thenReturn(List.of(new ThreadRoot(ROOT_THREAD, 99L, ROOT_SESSION, ThreadKind.USER)));
    assertTrue(lookup.authorize(active).isEmpty());

    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, 98L, ThreadKind.USER)));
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
        .thenReturn(Optional.of(new Placement(14L, ENVIRONMENT, "/work")));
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

  @Test
  void ownershipRequiresMatchingLiveExecutionAndUnrevokedActor() {
    var runtime = mock(HarnessRuntime.class);
    when(runtimes.getObject()).thenReturn(runtime);
    when(placements.threadRoots(List.of(ROOT_THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(ROOT_THREAD, ROOT_THREAD, ROOT_SESSION, ThreadKind.USER)));
    when(access.visiblePlacement(ACTOR, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/work")));
    var owner = turn(List.of(), ACTOR);
    var shared = turn(List.of());
    when(runtime.findActiveExecution(201L))
        .thenReturn(
            Optional.of(
                new ActiveExecution(
                    owner, ROOT_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT))));
    when(runtime.findActiveExecution(202L))
        .thenReturn(
            Optional.of(
                new ActiveExecution(
                    shared, ROOT_SESSION, ROOT_THREAD, EnvironmentId.of(ENVIRONMENT))));
    assertTrue(lookup.ownsEnvironment(201L, owner.controlId(), ENVIRONMENT));
    assertFalse(lookup.ownsEnvironment(202L, shared.controlId(), ENVIRONMENT));
    assertFalse(lookup.ownsEnvironment(203L, owner.controlId(), ENVIRONMENT));
    assertFalse(lookup.ownsEnvironment(201L, 99L, ENVIRONMENT));
    assertFalse(lookup.ownsEnvironment(201L, owner.controlId(), 99L));
    when(access.revoked(owner)).thenReturn(true);
    assertFalse(lookup.ownsEnvironment(201L, owner.controlId(), ENVIRONMENT));
  }

  private static TurnIdentity turn(List<Long> delegationPath) {
    return turn(delegationPath, ENVIRONMENT_OWNER);
  }

  private static TurnIdentity turn(List<Long> delegationPath, Long environmentOwner) {
    return new TurnIdentity(
        12L,
        ACTOR,
        SPACE,
        new TurnIdentity.AgentRef(CHILD_AGENT, OWNER, "builtin"),
        new TurnIdentity.Placement(ENVIRONMENT, environmentOwner, "/work"),
        delegationPath,
        0);
  }
}
