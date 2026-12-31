package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.SpaceTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection.Key;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.PublicThread;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceThreadHeads;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceThreadHeads.Head;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs.Environment;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO;

import java.util.List;
import java.util.Map;

class SpaceTreeProjectionTest {
  @Test
  void loadsAllManagedDirectoriesForSpaceOnceAndUsesSharedCwdWithoutWorkspaceQueries() {
    var directory = mock(SpaceDirectory.class);
    var harness = mock(HarnessPlacementQuery.class);
    var workspaces = mock(SpaceThreadWorkspaces.class);
    var actor = nextId();
    var space = nextId();
    var folder = nextId();
    var environment = nextId();
    var creator = nextId();
    var firstManaged = nextId();
    var secondManaged = nextId();
    var shared = nextId();
    var firstRoot = nextId();
    var firstBranch = nextId();
    var secondRoot = nextId();
    var secondBranch = nextId();
    var sharedBranch = nextId();
    when(directory.list(actor, space))
        .thenReturn(
            new SpaceDirectory.Directory(
                List.of(new SpaceDirectory.Folder(folder, null, "Project", 0)),
                List.of(
                    new SpaceDirectory.Session(
                        firstManaged, folder, 0, environment, WorkspaceMode.MANAGED, null, creator),
                    new SpaceDirectory.Session(
                        secondManaged,
                        folder,
                        1,
                        environment,
                        WorkspaceMode.MANAGED,
                        null,
                        creator),
                    new SpaceDirectory.Session(
                        shared,
                        folder,
                        2,
                        environment,
                        WorkspaceMode.EXISTING,
                        "/shared",
                        actor))));
    var ids = List.of(firstManaged, secondManaged, shared);
    when(harness.sessions(ids))
        .thenReturn(
            List.of(
                new SessionTitle(shared, "Shared"),
                new SessionTitle(secondManaged, "Second managed"),
                new SessionTitle(firstManaged, "First managed")));
    when(harness.threads(ids))
        .thenReturn(
            List.of(
                new PublicThread(firstRoot, firstManaged, firstRoot, "First root"),
                new PublicThread(firstBranch, firstManaged, firstBranch, "First branch"),
                new PublicThread(secondRoot, secondManaged, secondRoot, "Second root"),
                new PublicThread(secondBranch, secondManaged, secondBranch, "Second branch"),
                new PublicThread(sharedBranch, shared, sharedBranch, "Shared branch")));
    when(workspaces.findManagedCwds(space))
        .thenReturn(
            Map.of(
                firstRoot, "/managed/first-root",
                firstBranch, "/managed/first-branch",
                secondRoot, "/managed/second-root",
                secondBranch, "/managed/second-branch"));

    var heads = mock(WorkspaceThreadHeads.class);
    var agents = mock(HarnessThreadTreeActorQuery.class);
    var assets = mock(WorkbenchAssets.class);
    var roots = List.of(firstRoot, firstBranch, secondRoot, secondBranch, sharedBranch);
    when(heads.findThreads(roots))
        .thenReturn(roots.stream().map(id -> new Head(id, id + 1)).toList());
    when(agents.currentAgentIds(List.of(firstRoot, firstBranch, secondRoot, secondBranch)))
        .thenReturn(Map.of(firstRoot, 1L, firstBranch, 2L, secondRoot, 3L));
    when(assets.environments(actor))
        .thenReturn(List.of(new Environment(environment, "test", creator)));
    var shell = new Key(actor, 1L);
    var noRead = new Key(creator, 2L);
    var noShell = new Key(actor, 3L);
    when(assets.agents(actor)).thenReturn(List.of(shell, noRead, noShell));
    when(assets.canReadWithCli(actor, shell)).thenReturn(true);
    var tree =
        new SpaceTreeProjection(directory, harness, workspaces, heads, agents, assets)
            .project(actor, space);

    assertEquals(List.of(new SpaceTreeDTO.Folder(folder, null, "Project", 0)), tree.folders());
    assertEquals(
        List.of(
            new SpaceTreeDTO.Session(
                firstManaged,
                folder,
                0,
                "First managed",
                List.of(
                    new SpaceTreeDTO.Thread(
                        firstRoot, "First root", "/managed/first-root", firstRoot + 1, true),
                    new SpaceTreeDTO.Thread(
                        firstBranch,
                        "First branch",
                        "/managed/first-branch",
                        firstBranch + 1,
                        false)),
                environment,
                WorkspaceMode.MANAGED,
                null,
                creator),
            new SpaceTreeDTO.Session(
                secondManaged,
                folder,
                1,
                "Second managed",
                List.of(
                    new SpaceTreeDTO.Thread(
                        secondRoot, "Second root", "/managed/second-root", secondRoot + 1, false),
                    new SpaceTreeDTO.Thread(
                        secondBranch,
                        "Second branch",
                        "/managed/second-branch",
                        secondBranch + 1,
                        false)),
                environment,
                WorkspaceMode.MANAGED,
                null,
                creator),
            new SpaceTreeDTO.Session(
                shared,
                folder,
                2,
                "Shared",
                List.of(
                    new SpaceTreeDTO.Thread(
                        sharedBranch, "Shared branch", "/shared", sharedBranch + 1, false)),
                environment,
                WorkspaceMode.EXISTING,
                "/shared",
                actor)),
        tree.sessions());
    verify(workspaces, times(1)).findManagedCwds(space);
    verifyNoMoreInteractions(workspaces);
  }
}
