package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;

import java.util.List;
import java.util.UUID;

/** Serializes Session metadata changes with ChatSpace directory edits. */
@Service
public class ChatSpaceSessions {
  private record Placement(@Nullable UUID groupId, int position) {}

  private final ChatSpaceService spaces;
  private final JdbcClient jdbc;
  private final HarnessRuntime harness;
  private final SessionDeletionOrchestrator deletion;
  private final ThreadOperationAdmission threadOperations;

  public ChatSpaceSessions(
      ChatSpaceService spaces,
      JdbcClient jdbc,
      HarnessRuntime harness,
      SessionDeletionOrchestrator deletion,
      ThreadOperationAdmission threadOperations) {
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.harness = harness;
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
    String current =
        jdbc.sql("select title from harness_session where id = :id for update")
            .param("id", session)
            .query(String.class)
            .single();
    var rename = new RenameSessionCommand(session, command.value());
    if (current.equals(rename.name())) {
      return;
    }
    ChatSpaceDirectory.requireOriginal(current, command.expectedValue());
    harness.renameSession(rename);
    spaces.directoryChanged(space);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(UUID actor, UUID space, UUID session, @Nullable UUID expectedGroupId) {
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
