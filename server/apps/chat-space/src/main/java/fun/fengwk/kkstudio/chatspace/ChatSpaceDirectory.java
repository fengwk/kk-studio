package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/** Reads and mutates the raw ChatSpace directory without consulting Harness state. */
@Service
public class ChatSpaceDirectory {

  private static final String GROUP_RESOURCE = "chat-space-group";
  private static final String SESSION_RESOURCE = "session";

  private final ChatSpaceService spaces;
  private final IdGenerator ids;
  private final JdbcClient jdbc;

  public ChatSpaceDirectory(ChatSpaceService spaces, JdbcClient jdbc, IdGenerator ids) {
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.ids = ids;
  }

  public record Group(Long id, @Nullable Long parentId, String name, int position) {}

  public record Session(
      Long id,
      @Nullable Long groupId,
      int position,
      Long environmentId,
      WorkspaceMode workspaceMode,
      @Nullable String cwd,
      Long createdByUserId) {}

  public record Directory(List<Group> groups, List<Session> sessions) {}

  public record CreateGroup(@Nullable Long parentId, String name) {}

  public record Rename(Long id, String value, String expectedValue) {}

  public record Move(
      Long id,
      @Nullable Long parentId,
      @Nullable Long expectedParentId,
      @Nullable Long beforeId,
      @Nullable Long afterId) {}

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Directory list(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    Long root = ChatSpaceGroups.root(jdbc, spaceId);
    return new Directory(
        groups(spaceId).stream()
            .map(
                group ->
                    root.equals(group.parentId())
                        ? new Group(group.id(), null, group.name(), group.position())
                        : group)
            .toList(),
        sessions(spaceId).stream()
            .map(
                session ->
                    root.equals(session.groupId())
                        ? new Session(
                            session.id(),
                            null,
                            session.position(),
                            session.environmentId(),
                            session.workspaceMode(),
                            session.cwd(),
                            session.createdByUserId())
                        : session)
            .toList());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Group createGroup(Long actor, Long spaceId, CreateGroup request) {
    spaces.lockDirectoryMember(actor, spaceId);
    requireRequest(request);
    Long parent = ChatSpaceGroups.resolve(jdbc, spaceId, request.parentId());
    lockParents(spaceId, parent, parent, false);
    ChatSpaceGroups.resolve(jdbc, spaceId, request.parentId());
    var allGroups = groups(spaceId);
    String name = validName(request.name());
    Long id = ids.nextId();
    int position = siblingGroups(allGroups, parent).size();
    try {
      jdbc.sql(
              """
              insert into chat_space_group (id, space_id, parent_group_id, name, position)
              values (:id, :space, :parent, :name, :position)
              """)
          .param("id", id)
          .param("space", spaceId)
          .param("parent", parent)
          .param("name", name)
          .param("position", position)
          .update();
    } catch (DuplicateKeyException ex) {
      throw nameExists(ex);
    }
    spaces.directoryChanged(spaceId);
    return new Group(id, request.parentId(), name, position);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void renameGroup(Long actor, Long spaceId, Rename command) {
    spaces.lockDirectoryMember(actor, spaceId);
    Long groupId = command.id();
    if (command.expectedValue() == null) {
      throw DomainException.validation("expectedName", "Original name is required");
    }
    lockGroups(spaceId, List.of(groupId));
    Group group = requireGroup(groups(spaceId), groupId);
    String name = validName(command.value());
    if (group.name().equals(name)) {
      return;
    }
    requireOriginal(group.name(), command.expectedValue());
    try {
      jdbc.sql(
              "update chat_space_group set updated_at = current_timestamp, name = :name where space_id = :space and id = :id")
          .param("name", name)
          .param("space", spaceId)
          .param("id", groupId)
          .update();
    } catch (DuplicateKeyException ex) {
      throw nameExists(ex);
    }
    spaces.directoryChanged(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void moveGroup(Long actor, Long spaceId, Move command) {
    spaces.lockDirectoryMember(actor, spaceId);
    Long groupId = command.id();
    Long expected = ChatSpaceGroups.resolve(jdbc, spaceId, command.expectedParentId());
    Long parentId = ChatSpaceGroups.resolve(jdbc, spaceId, command.parentId());
    boolean sameParent = expected.equals(parentId);
    lockParents(spaceId, expected, parentId, !sameParent);
    ChatSpaceGroups.resolve(jdbc, spaceId, command.parentId());
    var allGroups = groups(spaceId);
    Group source = requireGroup(allGroups, groupId);
    requireOriginal(source.parentId(), expected);
    if (!sameParent) {
      requireAcyclic(allGroups, groupId, parentId);
    }
    var sourceSiblings = siblingGroups(allGroups, expected);
    var destinationSiblings = sameParent ? sourceSiblings : siblingGroups(allGroups, parentId);
    sourceSiblings.remove(groupId);
    int position = destinationPosition(command, destinationSiblings);
    if (sameParent && source.position() == position) {
      return;
    }
    destinationSiblings.add(position, groupId);
    if (!sameParent) {
      try {
        jdbc.sql(
                "update chat_space_group set updated_at = current_timestamp, parent_group_id = :parent where space_id = :space and id = :id")
            .param("parent", parentId)
            .param("space", spaceId)
            .param("id", groupId)
            .update();
      } catch (DuplicateKeyException ex) {
        throw nameExists(ex);
      }
      reorderGroups(spaceId, source.parentId(), sourceSiblings);
    }
    reorderGroups(spaceId, parentId, destinationSiblings);
    spaces.directoryChanged(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void deleteGroup(Long actor, Long spaceId, Long groupId) {
    spaces.lockDirectoryMember(actor, spaceId);
    Group observed = requireGroup(groups(spaceId), groupId);
    lockParents(spaceId, observed.parentId(), groupId, false);
    var allGroups = groups(spaceId);
    Group group = requireGroup(allGroups, groupId);
    requireOriginal(group.parentId(), observed.parentId());
    boolean hasChildren = allGroups.stream().anyMatch(child -> groupId.equals(child.parentId()));
    boolean hasSessions =
        jdbc.sql(
                "select exists(select 1 from chat_space_session where space_id = :space and group_id = :group)")
            .param("space", spaceId)
            .param("group", groupId)
            .query(Boolean.class)
            .single();
    boolean hasSchedules =
        jdbc.sql(
                "select exists(select 1 from chat_space_schedule where space_id = :space and group_id = :group)")
            .param("space", spaceId)
            .param("group", groupId)
            .query(Boolean.class)
            .single();
    if (hasChildren || hasSessions || hasSchedules) {
      throw DomainException.conflict(
          "GROUP_NOT_EMPTY", "The group still contains directory entries or schedule targets");
    }
    var siblings = siblingGroups(allGroups, group.parentId());
    jdbc.sql("delete from chat_space_group where space_id = :space and id = :id")
        .param("space", spaceId)
        .param("id", groupId)
        .update();
    siblings.remove(groupId);
    reorderGroups(spaceId, group.parentId(), siblings);
    spaces.directoryChanged(spaceId);
  }

  /** Moves an existing placement without changing any session, environment, or cwd data. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void moveSession(Long actor, Long spaceId, Move command) {
    spaces.lockDirectoryMember(actor, spaceId);
    Long sessionId = command.id();
    Long expected = ChatSpaceGroups.resolve(jdbc, spaceId, command.expectedParentId());
    Long groupId = ChatSpaceGroups.resolve(jdbc, spaceId, command.parentId());
    lockParents(spaceId, expected, groupId, false);
    ChatSpaceGroups.resolve(jdbc, spaceId, command.parentId());
    var allSessions = sessions(spaceId);
    Session source = requireSession(allSessions, sessionId);
    requireOriginal(source.groupId(), expected);
    boolean sameGroup = expected.equals(groupId);
    var sourceSessions = siblingSessions(allSessions, expected);
    var destinationSessions = sameGroup ? sourceSessions : siblingSessions(allSessions, groupId);
    sourceSessions.remove(sessionId);
    int position = destinationPosition(command, destinationSessions);
    if (sameGroup && source.position() == position) {
      return;
    }
    lockPlacements(spaceId, sessionId, sourceSessions, destinationSessions);
    destinationSessions.add(position, sessionId);
    if (!sameGroup) {
      jdbc.sql(
              "update chat_space_session set updated_at = current_timestamp, group_id = :group where space_id = :space and session_id = :id")
          .param("group", groupId)
          .param("space", spaceId)
          .param("id", sessionId)
          .update();
      reorderSessions(spaceId, source.groupId(), sourceSessions);
    }
    reorderSessions(spaceId, groupId, destinationSessions);
    spaces.directoryChanged(spaceId);
  }

  private List<Group> groups(Long spaceId) {
    return jdbc.sql(
            "select id, parent_group_id, name, position from chat_space_group where space_id = :space and kind = 'NORMAL' order by (parent_group_id = :root) desc, parent_group_id, position, id")
        .param("root", ChatSpaceGroups.root(jdbc, spaceId))
        .param("space", spaceId)
        .query(
            (rs, row) ->
                new Group(
                    rs.getObject("id", Long.class),
                    rs.getObject("parent_group_id", Long.class),
                    rs.getString("name"),
                    rs.getInt("position")))
        .list();
  }

  private List<Session> sessions(Long spaceId) {
    return jdbc.sql(
            """
            select session_id, group_id, position, environment_id, workspace_mode, cwd,
                   created_by_user_id
            from chat_space_session where space_id = :space and group_id <> :trash
            order by (group_id = :root) desc, group_id, position, session_id
            """)
        .param("root", ChatSpaceGroups.root(jdbc, spaceId))
        .param("trash", ChatSpaceGroups.trash(jdbc, spaceId))
        .param("space", spaceId)
        .query(
            (rs, row) ->
                new Session(
                    rs.getObject("session_id", Long.class),
                    rs.getObject("group_id", Long.class),
                    rs.getInt("position"),
                    rs.getObject("environment_id", Long.class),
                    WorkspaceMode.valueOf(rs.getString("workspace_mode")),
                    rs.getString("cwd"),
                    rs.getObject("created_by_user_id", Long.class)))
        .list();
  }

  private static Group requireGroup(List<Group> groups, Long id) {
    return groups.stream()
        .filter(group -> group.id().equals(id))
        .findFirst()
        .orElseThrow(() -> notFound(GROUP_RESOURCE));
  }

  private static Session requireSession(List<Session> sessions, Long id) {
    return sessions.stream()
        .filter(session -> session.id().equals(id))
        .findFirst()
        .orElseThrow(() -> notFound(SESSION_RESOURCE));
  }

  private static void requireAcyclic(List<Group> groups, Long groupId, @Nullable Long parentId) {
    var parents = new HashMap<Long, @Nullable Long>();
    for (Group group : groups) {
      parents.put(group.id(), group.parentId());
    }
    for (Long ancestor = parentId; ancestor != null; ancestor = parents.get(ancestor)) {
      if (ancestor.equals(groupId)) {
        throw DomainException.conflict("GROUP_CYCLE", "A group cannot be moved below itself");
      }
    }
  }

  private static List<Long> siblingGroups(List<Group> groups, @Nullable Long parentId) {
    var ids = new ArrayList<Long>();
    for (Group group : groups) {
      if (Objects.equals(parentId, group.parentId())) {
        ids.add(group.id());
      }
    }
    return ids;
  }

  private static List<Long> siblingSessions(List<Session> sessions, @Nullable Long groupId) {
    var ids = new ArrayList<Long>();
    for (Session session : sessions) {
      if (Objects.equals(groupId, session.groupId())) {
        ids.add(session.id());
      }
    }
    return ids;
  }

  private void lockGroups(Long spaceId, List<Long> ids) {
    jdbc.sql(
            "select id from chat_space_group where space_id = :space and id in (:ids) order by id for update")
        .param("space", spaceId)
        .param("ids", ids)
        .query(Long.class)
        .list();
  }

  private void reorderGroups(Long spaceId, @Nullable Long parentId, List<Long> ids) {
    if (ids.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            update chat_space_group g set updated_at = current_timestamp, position = o.ordinal - 1
            from unnest(:ids::bigint[]) with ordinality as o(id, ordinal)
            where g.space_id = :space and g.parent_group_id is not distinct from :parent
                and g.id = o.id and g.position <> o.ordinal - 1
            """)
        .param("space", spaceId)
        .param("parent", parentId)
        .param("ids", new SqlArrayValue("bigint", ids.toArray()))
        .update();
  }

  private void reorderSessions(Long spaceId, @Nullable Long groupId, List<Long> ids) {
    if (ids.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            update chat_space_session i set updated_at = current_timestamp, position = o.ordinal - 1
            from unnest(:ids::bigint[]) with ordinality as o(id, ordinal)
            where i.space_id = :space and i.group_id is not distinct from :group
                and i.session_id = o.id and i.position <> o.ordinal - 1
            """)
        .param("space", spaceId)
        .param("group", groupId)
        .param("ids", new SqlArrayValue("bigint", ids.toArray()))
        .update();
  }

  static void requireOriginal(@Nullable Object actual, @Nullable Object expected) {
    if (!Objects.equals(actual, expected)) {
      throw DomainException.conflict("DIRECTORY_CHANGED", "The original value no longer matches");
    }
  }

  private static int destinationPosition(Move command, List<Long> siblings) {
    if (command.beforeId() != null && command.afterId() != null) {
      throw DomainException.validation("position", "Specify either beforeId or afterId");
    }
    Long anchor = command.beforeId() == null ? command.afterId() : command.beforeId();
    if (anchor == null) {
      return siblings.size();
    }
    if (anchor <= 0) {
      throw DomainException.validation("position", "Expected a positive sibling ID");
    }
    int index = siblings.indexOf(anchor);
    if (index < 0) {
      throw DomainException.conflict(
          "DIRECTORY_ANCHOR_CHANGED", "Anchor is not a destination sibling");
    }
    return command.beforeId() == null ? index + 1 : index;
  }

  void lockParents(Long spaceId, Long first, Long second, boolean cycleGuard) {
    Long root = ChatSpaceGroups.root(jdbc, spaceId);
    if (cycleGuard || root.equals(first) || root.equals(second)) {
      lockGroups(spaceId, List.of(root));
    }
    // List locks are separate from their member rows: renaming, or updating the
    // position of a group that owns another list, does not take that list's lock.
    for (Long id : Stream.of(first, second).distinct().sorted().toList()) {
      if (!id.equals(root)) {
        jdbc.sql(
                "select true from pg_advisory_xact_lock(hashtextextended('directory-list:' || cast(:id as text), 0))")
            .param("id", id)
            .query(Boolean.class)
            .single();
      }
    }
  }

  private void lockPlacements(
      Long spaceId, Long moving, List<Long> source, List<Long> destination) {
    var ids = new ArrayList<Long>();
    ids.add(moving);
    ids.addAll(source);
    if (source != destination) {
      ids.addAll(destination);
    }
    jdbc.sql(
            "select session_id from chat_space_session where space_id = :space and session_id in (:ids) order by session_id for update")
        .param("space", spaceId)
        .param("ids", ids)
        .query(Long.class)
        .list();
  }

  private static String validName(String requested) {
    String name = requested == null ? "" : requested.strip();
    if (name.isEmpty()
        || name.codePointCount(0, name.length()) > 256
        || name.chars().anyMatch(Character::isISOControl)) {
      throw DomainException.validation(
          "name", "Expected a nonblank name of at most 256 characters without controls");
    }
    return name;
  }

  private static void requireRequest(@Nullable CreateGroup request) {
    if (request == null) {
      throw DomainException.validation("request", "A group creation request is required");
    }
  }

  private static DomainException nameExists(Throwable cause) {
    return DomainException.duplicate(
        GROUP_RESOURCE, "A group with this sibling name already exists", cause);
  }

  private static DomainException notFound(String resource) {
    return DomainException.notFound(resource, "RESOURCE_NOT_FOUND", "Resource not found");
  }
}
