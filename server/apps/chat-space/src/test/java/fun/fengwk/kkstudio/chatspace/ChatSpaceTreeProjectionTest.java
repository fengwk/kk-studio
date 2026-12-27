package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.PublicThread;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

class ChatSpaceTreeProjectionTest {
  @Test
  void preservesDirectoryOrderAndAttachesOnlyRootBranchesToTheirSession() {
    var directory = mock(ChatSpaceDirectory.class);
    var harness = mock(HarnessPlacementQuery.class);
    var actor = UUID.randomUUID();
    var space = UUID.randomUUID();
    var group = UUID.randomUUID();
    var environment = UUID.randomUUID();
    var creator = UUID.randomUUID();
    var active = UUID.randomUUID();
    var empty = UUID.randomUUID();
    var main = UUID.randomUUID();
    var alternative = UUID.randomUUID();
    var workspaces = mock(ThreadWorkspaces.class);
    when(workspaces.find(main))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    active, environment, WorkspaceMode.EXISTING, "/app")));
    when(workspaces.find(alternative))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    active, environment, WorkspaceMode.EXISTING, "/app2")));
    when(directory.list(actor, space))
        .thenReturn(
            new ChatSpaceDirectory.Directory(
                42,
                List.of(new ChatSpaceDirectory.Group(group, null, "Project", 0)),
                List.of(
                    new ChatSpaceDirectory.Session(
                        active, group, 0, environment, WorkspaceMode.EXISTING, "/app", creator),
                    new ChatSpaceDirectory.Session(
                        empty, group, 1, environment, WorkspaceMode.EXISTING, "/docs", actor))));
    var ids = List.of(active, empty);
    when(harness.sessions(ids))
        .thenReturn(List.of(new SessionTitle(empty, "Docs"), new SessionTitle(active, "Build")));
    when(harness.threads(ids))
        .thenReturn(
            List.of(
                new PublicThread(main, active, main, "Main"),
                new PublicThread(UUID.randomUUID(), active, main, "Continuation"),
                new PublicThread(alternative, active, alternative, "Alternative")));

    var tree = new ChatSpaceTreeProjection(directory, harness, workspaces).project(actor, space);

    assertEquals("42", tree.treeVersion());
    assertEquals(List.of(new ChatSpaceTreeDTO.Group(group, null, "Project", 0)), tree.groups());
    var branches =
        List.of(
            new ChatSpaceTreeDTO.Branch(main, "Main", "/app"),
            new ChatSpaceTreeDTO.Branch(alternative, "Alternative", "/app2"));
    assertEquals(
        List.of(
            new ChatSpaceTreeDTO.Session(
                active,
                group,
                0,
                "Build",
                branches,
                environment,
                WorkspaceMode.EXISTING,
                "/app",
                creator),
            new ChatSpaceTreeDTO.Session(
                empty,
                group,
                1,
                "Docs",
                List.of(),
                environment,
                WorkspaceMode.EXISTING,
                "/docs",
                actor)),
        tree.sessions());
  }
}
