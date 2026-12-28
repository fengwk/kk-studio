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
import java.util.UUID;

class ChatSpaceTreeProjectionTest {
  @Test
  void loadsManagedDirectoriesOncePerSessionAndUsesSharedCwdWithoutWorkspaceQueries() {
    var directory = mock(ChatSpaceDirectory.class);
    var harness = mock(HarnessPlacementQuery.class);
    var workspaces = mock(ChatSpaceThreadWorkspaces.class);
    var actor = UUID.randomUUID();
    var space = UUID.randomUUID();
    var group = UUID.randomUUID();
    var environment = UUID.randomUUID();
    var creator = UUID.randomUUID();
    var active = UUID.randomUUID();
    var shared = UUID.randomUUID();
    var main = UUID.randomUUID();
    var alternative = UUID.randomUUID();
    var sharedBranch = UUID.randomUUID();
    when(directory.list(actor, space))
        .thenReturn(
            new ChatSpaceDirectory.Directory(
                42,
                List.of(new ChatSpaceDirectory.Group(group, null, "Project", 0)),
                List.of(
                    new ChatSpaceDirectory.Session(
                        active, group, 0, environment, WorkspaceMode.MANAGED, null, creator),
                    new ChatSpaceDirectory.Session(
                        shared, group, 1, environment, WorkspaceMode.EXISTING, "/shared", actor))));
    var ids = List.of(active, shared);
    when(harness.sessions(ids))
        .thenReturn(List.of(new SessionTitle(shared, "Shared"), new SessionTitle(active, "Build")));
    when(harness.threads(ids))
        .thenReturn(
            List.of(
                new PublicThread(main, active, main, "Main"),
                new PublicThread(UUID.randomUUID(), active, main, "Continuation"),
                new PublicThread(alternative, active, alternative, "Alternative"),
                new PublicThread(sharedBranch, shared, sharedBranch, "Shared branch")));
    when(workspaces.findManagedCwds(active))
        .thenReturn(Map.of(main, "/managed/main", alternative, "/managed/alternative"));

    var tree = new ChatSpaceTreeProjection(directory, harness, workspaces).project(actor, space);

    assertEquals("42", tree.treeVersion());
    assertEquals(List.of(new ChatSpaceTreeDTO.Group(group, null, "Project", 0)), tree.groups());
    assertEquals(
        List.of(
            new ChatSpaceTreeDTO.Session(
                active,
                group,
                0,
                "Build",
                List.of(
                    new ChatSpaceTreeDTO.Branch(main, "Main", "/managed/main"),
                    new ChatSpaceTreeDTO.Branch(
                        alternative, "Alternative", "/managed/alternative")),
                environment,
                WorkspaceMode.MANAGED,
                null,
                creator),
            new ChatSpaceTreeDTO.Session(
                shared,
                group,
                1,
                "Shared",
                List.of(new ChatSpaceTreeDTO.Branch(sharedBranch, "Shared branch", "/shared")),
                environment,
                WorkspaceMode.EXISTING,
                "/shared",
                actor)),
        tree.sessions());
    verify(workspaces, times(1)).findManagedCwds(active);
    verifyNoMoreInteractions(workspaces);
  }
}
