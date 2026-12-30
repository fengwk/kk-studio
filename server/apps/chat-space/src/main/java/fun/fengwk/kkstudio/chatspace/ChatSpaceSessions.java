package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime.DeletionScope;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime.DeletionThread;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationGuard;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Serializes Session metadata changes with ChatSpace directory edits. */
@Service
public class ChatSpaceSessions {
  private record Placement(UUID sessionId, UUID groupId, int position) {}

  public record Remove(UUID sessionId, @Nullable UUID expectedGroupId) {}

  public record ConfirmedDelete(UUID sessionId, UUID confirmation) {}

  public record DeletePreview(
      UUID confirmation, List<SessionTitle> sessions, List<DeletionThread> threads) {}

  public record TrashItem(UUID sessionId, String title, int position) {}

  public record Restore(UUID sessionId, @Nullable UUID parentId) {}

  private final ChatSpaceService spaces;
  private final ChatSpaceDirectory directory;
  private final JdbcClient jdbc;
  private final HarnessRuntime harness;
  private final HarnessPlacementQuery harnessQueries;
  private final SessionDeletionOrchestrator deletion;
  private final ThreadOperationGuard threadOperations;

  public ChatSpaceSessions(
      ChatSpaceService spaces,
      ChatSpaceDirectory directory,
      JdbcClient jdbc,
      HarnessRuntime harness,
      HarnessPlacementQuery harnessQueries,
      SessionDeletionOrchestrator deletion,
      ThreadOperationGuard threadOperations) {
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
    movePlacement(command.sessionId(), trash, target, lockPosition(command.sessionId(), trash));
    jdbc.sql(
            """
        delete from chat_space_trash_confirmation where space_id = :space
          and :session = any(placed_session_ids)
        """)
        .param("space", space)
        .param("session", command.sessionId())
        .update();
    spaces.directoryChanged(space);
    spaces.trashChanged(space);
  }

  private int lockPosition(UUID session, UUID source) {
    return jdbc.sql(
            """
        select position from chat_space_session where session_id = :session and group_id = :source
        for update
        """)
        .param("session", session)
        .param("source", source)
        .query(Integer.class)
        .optional()
        .orElseThrow(ChatSpaceService::notFound);
  }

  private void movePlacement(UUID session, UUID source, UUID target, int previous) {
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
  public void remove(UUID actor, UUID space, Remove command) {
    spaces.lockDirectoryMember(actor, space);
    UUID source = ChatSpaceGroups.resolve(jdbc, space, command.expectedGroupId());
    UUID trash = ChatSpaceGroups.trash(jdbc, space);
    directory.lockParents(space, source, trash, false);
    UUID session = command.sessionId();
    var current =
        jdbc.sql(
                """
        select session_id, group_id, position from chat_space_session where space_id = :space
          and session_id = :session and group_id <> :trash for update
        """)
            .param("space", space)
            .param("session", session)
            .param("trash", trash)
            .query(Placement.class)
            .optional()
            .orElseThrow(ChatSpaceService::notFound);
    ChatSpaceDirectory.requireOriginal(current.groupId(), source);
    harness.withSettledSessionDeletionScope(
        session,
        scope -> {
          var placed = checkScope(scope);
          if (placed.size() != 1) {
            throw scopeConflict();
          }
          movePlacement(session, source, trash, current.position());
          return null;
        });
    spaces.directoryChanged(space);
    spaces.trashChanged(space);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public DeletePreview prepareDelete(UUID actor, UUID space, UUID session) {
    UUID trash = lockTrashForDeletion(actor, space);
    lockPosition(session, trash);
    return harness.withSettledSessionDeletionScope(
        session,
        scope -> {
          var placed = requireTrashScope(scope, trash);
          var titles = titles(scope);
          UUID token = UUID.randomUUID();
          jdbc.sql(
                  """
          insert into chat_space_trash_confirmation
            (space_id, actor_id, session_id, token, scope_hash, placed_session_ids)
          values (:space, :actor, :session, :token, :hash, :placed)
          on conflict (space_id, actor_id, session_id) do update
            set updated_at = current_timestamp, token = excluded.token, scope_hash = excluded.scope_hash,
                placed_session_ids = excluded.placed_session_ids
          """)
              .param("space", space)
              .param("actor", actor)
              .param("session", session)
              .param("token", token)
              .param("hash", scopeHash(trash, scope, titles, placed))
              .param(
                  "placed",
                  new SqlArrayValue("uuid", placed.stream().map(Placement::sessionId).toArray()))
              .update();
          return new DeletePreview(token, titles, scope.threads());
        });
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void deletePermanently(UUID actor, UUID space, ConfirmedDelete command) {
    UUID trash = lockTrashForDeletion(actor, space);
    UUID session = command.sessionId();
    lockPosition(session, trash);
    String expected =
        jdbc.sql(
                """
        select scope_hash from chat_space_trash_confirmation where space_id = :space
          and actor_id = :actor and session_id = :session and token = :token
        """)
            .param("space", space)
            .param("actor", actor)
            .param("session", session)
            .param("token", command.confirmation())
            .query(String.class)
            .optional()
            .orElseThrow(ChatSpaceSessions::confirmationRequired);
    deletion.deleteConfirmedSession(
        session,
        scope -> {
          var placed = requireTrashScope(scope, trash);
          if (!expected.equals(scopeHash(trash, scope, titles(scope), placed))) {
            throw confirmationRequired();
          }
        },
        ids -> deletePlacements(trash, ids));
    spaces.trashChanged(space);
  }

  private UUID lockTrashForDeletion(UUID actor, UUID space) {
    spaces.lockTrashOwner(actor, space);
    UUID trash = ChatSpaceGroups.trash(jdbc, space);
    directory.lockParents(space, trash, trash, false);
    // Hold placement locks before taking any execution-tree locks.
    jdbc.sql(
            "select session_id from chat_space_session where group_id = :trash order by session_id for update")
        .param("trash", trash)
        .query(UUID.class)
        .list();
    return trash;
  }

  private List<Placement> checkScope(DeletionScope scope) {
    scope.threads().stream()
        .map(DeletionThread::rootId)
        .distinct()
        .forEach(threadOperations::requireFree);
    if (jdbc.sql("select exists(select 1 from chat_space_schedule where session_id in (:ids))")
        .param("ids", scope.sessions())
        .query(Boolean.class)
        .single()) {
      throw DomainException.conflict(
          "SESSION_SCHEDULE_TARGET", "Remove or change schedules targeting this session first");
    }
    return jdbc.sql(
            """
        select session_id, group_id, position from chat_space_session where session_id in (:ids)
        order by session_id
        """)
        .param("ids", scope.sessions())
        .query(Placement.class)
        .list();
  }

  private List<Placement> requireTrashScope(DeletionScope scope, UUID trash) {
    var placed = checkScope(scope);
    if (placed.stream().anyMatch(placement -> !trash.equals(placement.groupId()))) {
      throw scopeConflict();
    }
    return placed;
  }

  private List<SessionTitle> titles(DeletionScope scope) {
    return harnessQueries.sessions(scope.sessions()).stream()
        .sorted(Comparator.comparing(SessionTitle::id))
        .toList();
  }

  private static String scopeHash(
      UUID trash, DeletionScope scope, List<SessionTitle> titles, List<Placement> placed) {
    var text = new StringBuilder(trash.toString()).append(scope.threads()).append('|');
    for (var item : titles) {
      text.append(item.id())
          .append(':')
          .append(item.title().length())
          .append(':')
          .append(item.title());
    }
    return ChatSpaceSessionCreation.sha256(
        text.append('|').append(placed.stream().map(Placement::sessionId).toList()).toString());
  }

  private static DomainException confirmationRequired() {
    return DomainException.conflict(
        "TRASH_CONFIRMATION_REQUIRED", "Confirm the current deletion scope");
  }

  private static DomainException scopeConflict() {
    return DomainException.conflict(
        "SESSION_DELETION_SCOPE", "Deletion scope includes another independently placed session");
  }

  private void deletePlacements(UUID trash, List<UUID> sessionIds) {
    var positions =
        jdbc.sql(
                """
        select position from chat_space_session where group_id = :trash and session_id in (:ids)
        order by position desc
        """)
            .param("trash", trash)
            .param("ids", sessionIds)
            .query(Integer.class)
            .list();
    jdbc.sql("delete from chat_space_thread_workspace where session_id in (:ids)")
        .param("ids", sessionIds)
        .update();
    jdbc.sql("delete from chat_space_session where group_id = :trash and session_id in (:ids)")
        .param("trash", trash)
        .param("ids", sessionIds)
        .update();
    for (int position : positions) {
      compact(trash, position);
    }
  }
}
