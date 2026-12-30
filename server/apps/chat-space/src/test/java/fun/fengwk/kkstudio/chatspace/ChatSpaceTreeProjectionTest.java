package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.PublicThread;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Map;

class ChatSpaceTreeProjectionTest {
  @Test
  void loadsAllManagedDirectoriesForSpaceOnceAndUsesSharedCwdWithoutWorkspaceQueries() {
    var directory = mock(ChatSpaceDirectory.class);
    var harness = mock(HarnessPlacementQuery.class);
    var workspaces = mock(ChatSpaceThreadWorkspaces.class);
    var actor = ChatSpaceTestIds.nextId();
    var space = ChatSpaceTestIds.nextId();
    var group = ChatSpaceTestIds.nextId();
    var environment = ChatSpaceTestIds.nextId();
    var creator = ChatSpaceTestIds.nextId();
    var firstManaged = ChatSpaceTestIds.nextId();
    var secondManaged = ChatSpaceTestIds.nextId();
    var shared = ChatSpaceTestIds.nextId();
    var firstRoot = ChatSpaceTestIds.nextId();
    var firstBranch = ChatSpaceTestIds.nextId();
    var secondRoot = ChatSpaceTestIds.nextId();
    var secondBranch = ChatSpaceTestIds.nextId();
    var sharedBranch = ChatSpaceTestIds.nextId();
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

    var tree = new ChatSpaceTreeProjection(directory, harness, workspaces).project(actor, space);

    assertEquals(List.of(new ChatSpaceTreeDTO.Group(group, null, "Project", 0)), tree.groups());
    assertEquals(
        List.of(
            new ChatSpaceTreeDTO.Session(
                firstManaged,
                group,
                0,
                "First managed",
                List.of(
                    new ChatSpaceTreeDTO.Thread(firstRoot, "First root", "/managed/first-root"),
                    new ChatSpaceTreeDTO.Thread(
                        firstBranch, "First branch", "/managed/first-branch")),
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
                    new ChatSpaceTreeDTO.Thread(secondRoot, "Second root", "/managed/second-root"),
                    new ChatSpaceTreeDTO.Thread(
                        secondBranch, "Second branch", "/managed/second-branch")),
                environment,
                WorkspaceMode.MANAGED,
                null,
                creator),
            new ChatSpaceTreeDTO.Session(
                shared,
                group,
                2,
                "Shared",
                List.of(new ChatSpaceTreeDTO.Thread(sharedBranch, "Shared branch", "/shared")),
                environment,
                WorkspaceMode.EXISTING,
                "/shared",
                actor)),
        tree.sessions());
    verify(workspaces, times(1)).findManagedCwds(space);
    verifyNoMoreInteractions(workspaces);
  }
}
