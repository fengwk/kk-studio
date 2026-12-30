package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Serializes Session metadata changes with ChatSpace directory edits. */
@Service
public class ChatSpaceSessions {
  private record Placement(@Nullable UUID groupId, int position) {}

  public record TrashItem(UUID sessionId, String title, int position) {}

  public record Restore(UUID sessionId, @Nullable UUID parentId) {}

  private final ChatSpaceService spaces;
  private final ChatSpaceDirectory directory;
  private final JdbcClient jdbc;
  private final HarnessRuntime harness;
  private final HarnessPlacementQuery harnessQueries;
  private final SessionDeletionOrchestrator deletion;
  private final ThreadOperationAdmission threadOperations;

  public ChatSpaceSessions(
      ChatSpaceService spaces,
      ChatSpaceDirectory directory,
      JdbcClient jdbc,
      HarnessRuntime harness,
      HarnessPlacementQuery harnessQueries,
      SessionDeletionOrchestrator deletion,
      ThreadOperationAdmission threadOperations) {
    this.spaces = spaces;
    this.directory = directory;
    this.jdbc = jdbc;
    this.harness = harness;
    this.harnessQueries = harnessQueries;
    this.deletion = deletion;
    this.threadOperations = threadOperations;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void rename(UUID actor, UUID space, ChatSpaceDirectory.Rename command) {
    spaces.lockDirectoryMember(actor, space);
    UUID session = command.id();
    if (command.expectedValue() == null) {
      throw DomainException.validation("expectedTitle", "Original title is required");
    }
    jdbc.sql(
            """
        select i.session_id from chat_space_session i join chat_space_group g on g.id = i.group_id
          where i.space_id = :space and i.session_id = :session and g.kind <> 'TRASH' for update of i
        """)
        .param("space", space)
        .param("session", session)
        .query(UUID.class)
        .optional()
        .orElseThrow(ChatSpaceService::notFound);
    String current = harnessQueries.lockSessionTitle(session);
    RenameSessionCommand rename;
    try {
      rename = new RenameSessionCommand(session, command.value());
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation("title", invalid.getMessage());
    }
    if (current.equals(rename.name())) {
      return;
    }
    ChatSpaceDirectory.requireOriginal(current, command.expectedValue());
    harness.renameSession(rename);
    spaces.directoryChanged(space);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<TrashItem> trash(UUID actor, UUID space, @Nullable UUID from, int limit) {
    spaces.requireTrashOwner(actor, space);
    if (limit < 1 || limit > 100) {
      throw DomainException.validation("limit", "Expected a limit between 1 and 100");
    }
    UUID trash = ChatSpaceGroups.trash(jdbc, space);
    int after =
        from == null
            ? -1
            : jdbc.sql(
                    """
        select position from chat_space_session where group_id = :trash and session_id = :from
        """)
                .param("trash", trash)
                .param("from", from)
                .query(Integer.class)
                .optional()
                .orElseThrow(ChatSpaceService::notFound);
    record Item(UUID sessionId, int position) {}
    var items =
        jdbc.sql(
                """
        select session_id, position from chat_space_session
        where group_id = :trash and position > :after order by position limit :limit
        """)
            .param("trash", trash)
            .param("after", after)
            .param("limit", limit)
            .query(Item.class)
            .list();
    var titles =
        harnessQueries.sessions(items.stream().map(Item::sessionId).toList()).stream()
            .collect(Collectors.toMap(SessionTitle::id, SessionTitle::title));
    return items.stream()
        .map(item -> new TrashItem(item.sessionId(), titles.get(item.sessionId()), item.position()))
        .toList();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void restore(UUID actor, UUID space, Restore command) {
    spaces.lockTrashOwner(actor, space);
    UUID trash = ChatSpaceGroups.trash(jdbc, space);
    UUID target = ChatSpaceGroups.resolve(jdbc, space, command.parentId());
    directory.lockParents(space, trash, target, false);
    ChatSpaceGroups.resolve(jdbc, space, command.parentId());
    movePlacement(command.sessionId(), trash, target);
    spaces.directoryChanged(space);
    spaces.trashChanged(space);
  }

  private void movePlacement(UUID session, UUID source, UUID target) {
    int previous =
        jdbc.sql(
                """
        select position from chat_space_session where session_id = :session and group_id = :source
        for update
        """)
            .param("session", session)
            .param("source", source)
            .query(Integer.class)
            .optional()
            .orElseThrow(ChatSpaceService::notFound);
    jdbc.sql(
            """
        update chat_space_session set updated_at = current_timestamp, group_id = :target,
          position = (select coalesce(max(position) + 1, 0) from chat_space_session where group_id = :target)
        where session_id = :session
        """)
        .param("target", target)
        .param("session", session)
        .update();
    compact(source, previous);
  }

  private void compact(UUID group, int after) {
    jdbc.sql(
            """
        update chat_space_session set updated_at = current_timestamp, position = position - 1
        where group_id = :group and position > :after
        """)
        .param("group", group)
        .param("after", after)
        .update();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  void delete(UUID actor, UUID space, UUID session, @Nullable UUID expectedGroupId) {
    spaces.lockMember(actor, space);
    var placement =
        jdbc.sql(
                """
        select group_id, position from chat_space_session
        where space_id = :space and session_id = :session
        """)
            .param("space", space)
            .param("session", session)
            .query(Placement.class)
            .optional()
            .orElseThrow(ChatSpaceService::notFound);
    ChatSpaceDirectory.requireOriginal(
        placement.groupId(), ChatSpaceGroups.resolve(jdbc, space, expectedGroupId));
    jdbc.sql(
            """
        select session_id from chat_space_session where space_id = :space
          and group_id is not distinct from :group and position >= :position
        order by session_id for update
        """)
        .param("space", space)
        .param("group", placement.groupId())
        .param("position", placement.position())
        .query(UUID.class)
        .list();
    if (jdbc.sql(
            """
        select exists(select 1 from chat_space_schedule where space_id = :space
          and session_id = :session)
        """)
        .param("space", space)
        .param("session", session)
        .query(Boolean.class)
        .single()) {
      throw DomainException.conflict(
          "SESSION_SCHEDULE_TARGET",
          "Remove or change schedules targeting the session before deleting it");
    }
    threadOperations.requireFreeSession(session);
    deletion.deleteSession(session, ids -> deletePlacements(space, ids));
    spaces.directoryChanged(space);
  }

  private void deletePlacements(UUID space, List<UUID> sessionIds) {
    if (sessionIds.isEmpty()) {
      return;
    }
    var placements =
        jdbc.sql(
                """
        select group_id, position from chat_space_session
        where space_id = :space and session_id in (:sessions)
        order by group_id nulls first, position desc
        """)
            .param("space", space)
            .param("sessions", sessionIds)
            .query(Placement.class)
            .list();
    jdbc.sql("delete from chat_space_thread_workspace where session_id in (:sessions)")
        .param("sessions", sessionIds)
        .update();
    jdbc.sql("delete from chat_space_session where space_id = :space and session_id in (:sessions)")
        .param("space", space)
        .param("sessions", sessionIds)
        .update();
    for (Placement removed : placements) {
      jdbc.sql(
              """
          update chat_space_session set updated_at = current_timestamp, position = position - 1 where space_id = :space
            and group_id is not distinct from :group and position > :position
          """)
          .param("space", space)
          .param("group", removed.groupId())
          .param("position", removed.position())
          .update();
    }
  }
}
