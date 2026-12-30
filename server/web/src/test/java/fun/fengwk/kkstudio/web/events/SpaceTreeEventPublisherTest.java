package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO.Folder;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO.Session;

import java.util.List;

class SpaceTreeEventPublisherTest {
  private static final Long ACTOR = 18764998447377L;
  private static final Long FOLDER = 75059993789508L;
  private static final Long ADDED_FOLDER = 93824992236885L;
  private static final Long REMOVED_FOLDER = 112589990684262L;

  @Test
  void emitsOnlyChangedFoldersAndRemovedIds() {
    var unchanged = folder(9L, "Unchanged");
    var before =
        tree(
            List.of(folder(FOLDER, "Before"), folder(REMOVED_FOLDER, "Removed"), unchanged),
            List.of());
    var after =
        tree(List.of(folder(FOLDER, "After"), folder(ADDED_FOLDER, "Added"), unchanged), List.of());
    var delta = SpaceTreeEventPublisher.diff(before, after);
    assertEquals(List.of(folder(FOLDER, "After"), folder(ADDED_FOLDER, "Added")), delta.folders());
    assertTrue(delta.sessions().isEmpty());
    assertEquals(List.of(REMOVED_FOLDER), delta.removedFolderIds());
    assertNull(SpaceTreeEventPublisher.diff(after, after));
  }

  @Test
  void deltaIdentifiesChangedAndRemovedSessionsBySessionId() {
    Long environment = 1L;
    Session before =
        new Session(
            2L, null, 0, "Before", List.of(), environment, WorkspaceMode.EXISTING, "/work", ACTOR);
    Session changed =
        new Session(
            before.id(),
            null,
            0,
            "After",
            List.of(),
            environment,
            WorkspaceMode.EXISTING,
            "/work",
            ACTOR);
    Session removed =
        new Session(
            3L, null, 1, "Removed", List.of(), environment, WorkspaceMode.EXISTING, "/work", ACTOR);
    var delta =
        SpaceTreeEventPublisher.diff(
            tree(List.of(), List.of(before, removed)), tree(List.of(), List.of(changed)));
    assertEquals(List.of(changed), delta.sessions());
    assertEquals(List.of(removed.id()), delta.removedSessionIds());
  }

  @Test
  void deltaIncludesSessionsWhosePublicThreadsChanged() {
    Long environment = 1L;
    Long threadId = 4L;
    Session before =
        new Session(
            2L,
            null,
            0,
            "Session",
            List.of(new SpaceTreeDTO.Thread(threadId, "main", "/work", 42L, false)),
            environment,
            WorkspaceMode.EXISTING,
            "/work",
            ACTOR);
    Session renamed =
        new Session(
            before.id(),
            null,
            0,
            "Session",
            List.of(new SpaceTreeDTO.Thread(threadId, "Review", "/work", 42L, false)),
            environment,
            WorkspaceMode.EXISTING,
            "/work",
            ACTOR);
    assertEquals(
        List.of(renamed),
        SpaceTreeEventPublisher.diff(
                tree(List.of(), List.of(before)), tree(List.of(), List.of(renamed)))
            .sessions());
  }

  private static Folder folder(Long id, String name) {
    return new Folder(id, null, name, 0);
  }

  static SpaceTreeDTO tree(List<Folder> folders, List<Session> sessions) {
    SpaceTreeDTO dto = mock(SpaceTreeDTO.class);
    when(dto.folders()).thenReturn(folders);
    when(dto.sessions()).thenReturn(sessions);
    return dto;
  }
}
