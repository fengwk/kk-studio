package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Group;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Session;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.UUID;

class ChatSpaceTreeEventPublisherTest {
  private static final UUID ACTOR = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID OTHER_ACTOR = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID SPACE = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID GROUP = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID ADDED_GROUP = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID REMOVED_GROUP = UUID.fromString("66666666-6666-6666-6666-666666666666");

  @Test
  void emitsNetDiffFromTheKnownCursorAcrossMissedHints() {
    ChatSpaceTreeProjection projection = mock(ChatSpaceTreeProjection.class);
    when(projection.project(ACTOR, SPACE))
        .thenReturn(tree(10, group(GROUP, "Before"), group(REMOVED_GROUP, "Removed")))
        .thenReturn(tree(13, group(GROUP, "After"), group(ADDED_GROUP, "Added")));
    ChatSpaceTreeEventPublisher publisher =
        new ChatSpaceTreeEventPublisher(projection, mock(ChatSpaceService.class));

    publisher.initialize(ACTOR, SPACE, null);
    ChatSpaceTreeEventPublisher.Initial resumed = publisher.initialize(ACTOR, SPACE, "10");

    assertFalse(resumed.resync());
    assertNull(resumed.snapshot());
    assertEquals("13", resumed.delta().cursor());
    assertEquals("10", resumed.delta().fromCursor());
    assertEquals(
        List.of(group(GROUP, "After"), group(ADDED_GROUP, "Added")), resumed.delta().groups());
    assertTrue(resumed.delta().sessions().isEmpty());
    assertEquals(List.of(REMOVED_GROUP), resumed.delta().removedGroupIds());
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
    ChatSpaceTreeProjection projection = mock(ChatSpaceTreeProjection.class);
    when(projection.project(ACTOR, SPACE))
        .thenReturn(new ChatSpaceTreeDTO("10", List.of(), List.of(before, removed)))
        .thenReturn(new ChatSpaceTreeDTO("11", List.of(), List.of(changed)));
    ChatSpaceTreeEventPublisher publisher =
        new ChatSpaceTreeEventPublisher(projection, mock(ChatSpaceService.class));

    publisher.initialize(ACTOR, SPACE, null);
    var delta = publisher.initialize(ACTOR, SPACE, "10").delta();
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
    ChatSpaceTreeProjection projection = mock(ChatSpaceTreeProjection.class);
    when(projection.project(ACTOR, SPACE))
        .thenReturn(new ChatSpaceTreeDTO("10", List.of(), List.of(before)))
        .thenReturn(new ChatSpaceTreeDTO("11", List.of(), List.of(renamed)));
    ChatSpaceTreeEventPublisher publisher =
        new ChatSpaceTreeEventPublisher(projection, mock(ChatSpaceService.class));

    publisher.initialize(ACTOR, SPACE, null);
    assertEquals(List.of(renamed), publisher.initialize(ACTOR, SPACE, "10").delta().sessions());
  }

  @Test
  void unknownActorCursorRequiresResync() {
    ChatSpaceTreeProjection projection = mock(ChatSpaceTreeProjection.class);
    when(projection.project(ACTOR, SPACE)).thenReturn(tree(4));
    when(projection.project(OTHER_ACTOR, SPACE)).thenReturn(tree(9));
    ChatSpaceTreeEventPublisher publisher =
        new ChatSpaceTreeEventPublisher(projection, mock(ChatSpaceService.class));

    publisher.initialize(ACTOR, SPACE, null);
    ChatSpaceTreeEventPublisher.Initial resumed = publisher.initialize(OTHER_ACTOR, SPACE, "4");

    assertTrue(resumed.resync());
    assertEquals("9", resumed.current().treeVersion());
  }

  @Test
  void unchangedVersionIsANoopAndVersionRegressionRequiresResync() {
    ChatSpaceTreeProjection projection = mock(ChatSpaceTreeProjection.class);
    when(projection.project(ACTOR, SPACE)).thenReturn(tree(8));
    ChatSpaceService spaces = mock(ChatSpaceService.class);
    when(spaces.requireMember(ACTOR, SPACE)).thenReturn(space(8), space(7));
    ChatSpaceTreeEventPublisher publisher = new ChatSpaceTreeEventPublisher(projection, spaces);

    ChatSpaceTreeDTO baseline = publisher.initialize(ACTOR, SPACE, null).snapshot();
    ChatSpaceTreeEventPublisher.State state = publisher.state(ACTOR, SPACE, baseline);
    ChatSpaceTreeEventPublisher.Advance unchanged = publisher.advance(state);
    ChatSpaceTreeEventPublisher.Advance regressed = publisher.advance(state);

    assertNull(unchanged.delta());
    assertFalse(unchanged.resync());
    verify(projection, times(1)).project(ACTOR, SPACE);
    assertNull(regressed.delta());
    assertTrue(regressed.resync());
  }

  private static ChatSpaceService.Space space(long treeVersion) {
    return new ChatSpaceService.Space(SPACE, "space", null, null, 0, treeVersion);
  }

  private static Group group(UUID id, String name) {
    return new Group(id, null, name, 0);
  }

  private static ChatSpaceTreeDTO tree(long version, Group... groups) {
    return new ChatSpaceTreeDTO(Long.toString(version), List.of(groups), List.of());
  }
}
