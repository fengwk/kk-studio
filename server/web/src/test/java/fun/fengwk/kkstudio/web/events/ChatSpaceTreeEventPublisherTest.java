package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Group;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Session;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.UUID;

class ChatSpaceTreeEventPublisherTest {
  private static final UUID ACTOR = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID GROUP = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID ADDED_GROUP = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID REMOVED_GROUP = UUID.fromString("66666666-6666-6666-6666-666666666666");

  @Test
  void emitsOnlyChangedGroupsAndRemovedIds() {
    var unchanged = group(new UUID(0, 9), "Unchanged");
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
    UUID environment = new UUID(0, 1);
    Session before =
        new Session(
            new UUID(0, 2),
            null,
            0,
            "Before",
            List.of(),
            environment,
            WorkspaceMode.EXISTING,
            "/work",
            ACTOR);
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
            new UUID(0, 3),
            null,
            1,
            "Removed",
            List.of(),
            environment,
            WorkspaceMode.EXISTING,
            "/work",
            ACTOR);
    var delta =
        ChatSpaceTreeEventPublisher.diff(
            tree(List.of(), List.of(before, removed)), tree(List.of(), List.of(changed)));
    assertEquals(List.of(changed), delta.sessions());
    assertEquals(List.of(removed.id()), delta.removedSessionIds());
  }

  @Test
  void deltaIncludesSessionsWhosePublicThreadsChanged() {
    UUID environment = new UUID(0, 1);
    UUID threadId = new UUID(0, 4);
    Session before =
        new Session(
            new UUID(0, 2),
            null,
            0,
            "Session",
            List.of(new ChatSpaceTreeDTO.Thread(threadId, "main", "/work")),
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
            List.of(new ChatSpaceTreeDTO.Thread(threadId, "Review", "/work")),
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

  private static Group group(UUID id, String name) {
    return new Group(id, null, name, 0);
  }

  static ChatSpaceTreeDTO tree(List<Group> groups, List<Session> sessions) {
    ChatSpaceTreeDTO dto = mock(ChatSpaceTreeDTO.class);
    when(dto.groups()).thenReturn(groups);
    when(dto.sessions()).thenReturn(sessions);
    return dto;
  }
}
