package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO.Group;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO.Session;

import java.util.List;

class ChatSpaceTreeEventPublisherTest {
  private static final Long ACTOR = 18764998447377L;
  private static final Long GROUP = 75059993789508L;
  private static final Long ADDED_GROUP = 93824992236885L;
  private static final Long REMOVED_GROUP = 112589990684262L;

  @Test
  void emitsOnlyChangedGroupsAndRemovedIds() {
    var unchanged = group(9L, "Unchanged");
    var before =
        tree(
            List.of(group(GROUP, "Before"), group(REMOVED_GROUP, "Removed"), unchanged), List.of());
    var after =
        tree(List.of(group(GROUP, "After"), group(ADDED_GROUP, "Added"), unchanged), List.of());
    var delta = ChatSpaceTreeEventPublisher.diff(before, after);
    assertEquals(List.of(group(GROUP, "After"), group(ADDED_GROUP, "Added")), delta.groups());
    assertTrue(delta.sessions().isEmpty());
    assertEquals(List.of(REMOVED_GROUP), delta.removedGroupIds());
    assertNull(ChatSpaceTreeEventPublisher.diff(after, after));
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
        ChatSpaceTreeEventPublisher.diff(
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
            List.of(new ChatSpaceTreeDTO.Thread(threadId, "main", "/work", 42L, false)),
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
            List.of(new ChatSpaceTreeDTO.Thread(threadId, "Review", "/work", 42L, false)),
            environment,
            WorkspaceMode.EXISTING,
            "/work",
            ACTOR);
    assertEquals(
        List.of(renamed),
        ChatSpaceTreeEventPublisher.diff(
                tree(List.of(), List.of(before)), tree(List.of(), List.of(renamed)))
            .sessions());
  }

  private static Group group(Long id, String name) {
    return new Group(id, null, name, 0);
  }

  static ChatSpaceTreeDTO tree(List<Group> groups, List<Session> sessions) {
    ChatSpaceTreeDTO dto = mock(ChatSpaceTreeDTO.class);
    when(dto.groups()).thenReturn(groups);
    when(dto.sessions()).thenReturn(sessions);
    return dto;
  }
}
