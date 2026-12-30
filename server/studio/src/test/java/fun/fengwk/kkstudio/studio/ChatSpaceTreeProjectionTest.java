package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.ChatSpaceTestIds.nextId;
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
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.MergeThread;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs.Environment;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO;

import java.util.List;
import java.util.Map;

class ChatSpaceTreeProjectionTest {
  @Test
  void loadsAllManagedDirectoriesForSpaceOnceAndUsesSharedCwdWithoutWorkspaceQueries() {
    var directory = mock(ChatSpaceDirectory.class);
    var harness = mock(HarnessPlacementQuery.class);
    var workspaces = mock(ChatSpaceThreadWorkspaces.class);
    var actor = nextId();
    var space = nextId();
    var group = nextId();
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
            new ChatSpaceDirectory.Directory(
                List.of(new ChatSpaceDirectory.Group(group, null, "Project", 0)),
                List.of(
                    new ChatSpaceDirectory.Session(
                        firstManaged, group, 0, environment, WorkspaceMode.MANAGED, null, creator),
                    new ChatSpaceDirectory.Session(
                        secondManaged, group, 1, environment, WorkspaceMode.MANAGED, null, creator),
                    new ChatSpaceDirectory.Session(
                        shared, group, 2, environment, WorkspaceMode.EXISTING, "/shared", actor))));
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

    var heads = mock(WorkspaceMergeRuntimeQuery.class);
    var agents = mock(HarnessThreadTreeActorQuery.class);
    var shares = mock(ChatSpaceShares.class);
    var roots = List.of(firstRoot, firstBranch, secondRoot, secondBranch, sharedBranch);
    when(heads.findThreads(roots))
        .thenReturn(
            roots.stream()
                .map(id -> new MergeThread(id, null, null, id, null, id + 1, null))
                .toList());
    when(agents.currentAgentIds(List.of(firstRoot, firstBranch, secondRoot, secondBranch)))
        .thenReturn(Map.of(firstRoot, 1L, firstBranch, 2L, secondRoot, 3L));
    when(shares.environments(actor))
        .thenReturn(List.of(new Environment(environment, "test", creator)));
    var shell = new Key(actor, 1L);
    var noRead = new Key(creator, 2L);
    var noShell = new Key(actor, 3L);
    when(shares.agents(actor)).thenReturn(List.of(shell, noRead, noShell));
    when(shares.canReadWithCli(actor, shell)).thenReturn(true);
    var tree =
        new ChatSpaceTreeProjection(directory, harness, workspaces, heads, agents, shares)
            .project(actor, space);

    assertEquals(List.of(new ChatSpaceTreeDTO.Group(group, null, "Project", 0)), tree.groups());
    assertEquals(
        List.of(
            new ChatSpaceTreeDTO.Session(
                firstManaged,
                group,
                0,
                "First managed",
                List.of(
                    new ChatSpaceTreeDTO.Thread(
                        firstRoot, "First root", "/managed/first-root", firstRoot + 1, true),
                    new ChatSpaceTreeDTO.Thread(
                        firstBranch,
                        "First branch",
                        "/managed/first-branch",
                        firstBranch + 1,
                        false)),
                environment,
                WorkspaceMode.MANAGED,
                null,
                creator),
            new ChatSpaceTreeDTO.Session(
                secondManaged,
                group,
                1,
                "Second managed",
                List.of(
                    new ChatSpaceTreeDTO.Thread(
                        secondRoot, "Second root", "/managed/second-root", secondRoot + 1, false),
                    new ChatSpaceTreeDTO.Thread(
                        secondBranch,
                        "Second branch",
                        "/managed/second-branch",
                        secondBranch + 1,
                        false)),
                environment,
                WorkspaceMode.MANAGED,
                null,
                creator),
            new ChatSpaceTreeDTO.Session(
                shared,
                group,
                2,
                "Shared",
                List.of(
                    new ChatSpaceTreeDTO.Thread(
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
