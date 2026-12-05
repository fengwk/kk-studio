package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;

import java.util.UUID;

/** Serializes Session metadata changes with ChatSpace directory edits. */
@Service
public class ChatSpaceSessions {
  private record Placement(@Nullable UUID groupId, int position) {}

  private final ChatSpaceService spaces;
  private final JdbcClient jdbc;
  private final HarnessRuntime harness;
  private final SessionDeletionOrchestrator deletion;

  public ChatSpaceSessions(
      ChatSpaceService spaces,
      JdbcClient jdbc,
      HarnessRuntime harness,
      SessionDeletionOrchestrator deletion) {
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.harness = harness;
    this.deletion = deletion;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long rename(UUID actor, UUID space, UUID session, String title, long expectedTreeVersion) {
    requireVersion(spaces.lockMember(actor, space), expectedTreeVersion);
    jdbc.sql(
            """
        select id from chat_space_item where chat_space_id = :space
          and harness_session_id = :session for update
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
        select group_id, position from chat_space_item
        where chat_space_id = :space and harness_session_id = :session
        """)
            .param("space", space)
            .param("session", session)
            .query(Placement.class)
            .optional()
            .orElseThrow(ChatSpaceService::notFound);
    jdbc.sql(
            """
        select id from chat_space_item where chat_space_id = :space
          and group_id is not distinct from :group and position >= :position
        order by id for update
        """)
        .param("space", space)
        .param("group", placement.groupId())
        .param("position", placement.position())
        .query(UUID.class)
        .list();
    if (jdbc.sql(
            """
        select exists(select 1 from chat_space_schedule where chat_space_id = :space
          and harness_session_id = :session)
        """)
        .param("space", space)
        .param("session", session)
        .query(Boolean.class)
        .single()) {
      throw DomainException.conflict(
          "SESSION_SCHEDULE_TARGET",
          "Remove or change schedules targeting the session before deleting it");
    }
    deletion.deleteSession(
        session,
        ids -> {
          jdbc.sql(
                  "delete from chat_space_item where chat_space_id = :space and harness_session_id = :session")
              .param("space", space)
              .param("session", session)
              .update();
          jdbc.sql(
                  """
          update chat_space_item set position = position - 1 where chat_space_id = :space
            and group_id is not distinct from :group and position > :position
          """)
              .param("space", space)
              .param("group", placement.groupId())
              .param("position", placement.position())
              .update();
        });
    return spaces.advanceTree(space);
  }

  private static void requireVersion(ChatSpaceService.Space space, long expected) {
    if (space.treeVersion() != expected) {
      throw DomainException.versionConflict("chat-space-tree", expected, space.treeVersion());
    }
  }
}
