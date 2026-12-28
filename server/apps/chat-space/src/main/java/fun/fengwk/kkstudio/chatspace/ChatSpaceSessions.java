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
  public long rename(UUID actor, UUID space, UUID session, String title, long expectedTreeVersion) {
    requireVersion(spaces.lockMember(actor, space), expectedTreeVersion);
    jdbc.sql(
            """
        select session_id from chat_space_session where space_id = :space
          and session_id = :session for update
        """)
        .param("space", space)
        .param("session", session)
        .query(UUID.class)
        .optional()
        .orElseThrow(ChatSpaceService::notFound);
    harness.renameSession(new RenameSessionCommand(session, title));
    return spaces.advanceTree(space);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long delete(UUID actor, UUID space, UUID session, long expectedTreeVersion) {
    requireVersion(spaces.lockMember(actor, space), expectedTreeVersion);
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
    return spaces.advanceTree(space);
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

  private static void requireVersion(ChatSpaceService.Space space, long expected) {
    if (space.treeVersion() != expected) {
      throw DomainException.versionConflict("chat-space-tree", expected, space.treeVersion());
    }
  }
}
