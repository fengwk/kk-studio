package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Reads and mutates the raw ChatSpace directory without consulting Harness state. */
@Service
public class ChatSpaceDirectory {

  private static final String GROUP_RESOURCE = "chat-space-group";
  private static final String SESSION_RESOURCE = "session";

  private final ChatSpaceService spaces;
  private final JdbcClient jdbc;

  public ChatSpaceDirectory(ChatSpaceService spaces, JdbcClient jdbc) {
    this.spaces = spaces;
    this.jdbc = jdbc;
  }

  public record Group(UUID id, @Nullable UUID parentId, String name, int position) {}

  public record Session(
      UUID id,
      @Nullable UUID groupId,
      int position,
      UUID environmentId,
      WorkspaceMode workspaceMode,
      @Nullable String cwd,
      UUID createdByUserId) {}

  public record Directory(long treeVersion, List<Group> groups, List<Session> sessions) {}

  public record CreateGroup(@Nullable UUID parentId, String name, long expectedTreeVersion) {}

  public record CreatedGroup(Group group, long treeVersion) {}

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Directory list(UUID actor, UUID spaceId) {
    var space = spaces.requireMember(actor, spaceId);
    UUID root = ChatSpaceGroups.root(jdbc, spaceId);
    return new Directory(
        space.treeVersion(),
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
  public CreatedGroup createGroup(UUID actor, UUID spaceId, CreateGroup request) {
    var space = spaces.lockMember(actor, spaceId);
    requireRequest(request);
    requireTreeVersion(space, request.expectedTreeVersion());
    var allGroups = groups(spaceId);
    UUID parent = ChatSpaceGroups.resolve(jdbc, spaceId, request.parentId());
    String name = validName(request.name());
    UUID id = UUID.randomUUID();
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
    long version = spaces.advanceTree(spaceId);
    return new CreatedGroup(new Group(id, request.parentId(), name, position), version);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long renameGroup(
      UUID actor, UUID spaceId, UUID groupId, String requestedName, long expectedTreeVersion) {
    var space = spaces.lockMember(actor, spaceId);
    requireTreeVersion(space, expectedTreeVersion);
    Group group = requireGroup(groups(spaceId), groupId);
    String name = validName(requestedName);
    if (group.name().equals(name)) {
      return space.treeVersion();
    }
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
    return spaces.advanceTree(spaceId);
  }

  /** Moves a group to the requested parent and zero-based sibling index. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long moveGroup(
      UUID actor,
      UUID spaceId,
      UUID groupId,
      @Nullable UUID requestedParent,
      int position,
      long expectedTreeVersion) {
    var space = spaces.lockMember(actor, spaceId);
    requireTreeVersion(space, expectedTreeVersion);
    var allGroups = groups(spaceId);
    Group source = requireGroup(allGroups, groupId);
    UUID parentId = ChatSpaceGroups.resolve(jdbc, spaceId, requestedParent);
    requireAcyclic(allGroups, groupId, parentId);

    boolean sameParent = Objects.equals(source.parentId(), parentId);
    var sourceSiblings = siblingGroups(allGroups, source.parentId());
    var destinationSiblings = sameParent ? sourceSiblings : siblingGroups(allGroups, parentId);
    int destinationSize = destinationSiblings.size() - (sameParent ? 1 : 0);
    requirePosition(position, destinationSize);
    if (sameParent && source.position() == position) {
      return space.treeVersion();
    }

    var affected = new ArrayList<>(sourceSiblings);
    if (!sameParent) {
      affected.addAll(destinationSiblings);
      if (parentId != null && !affected.contains(parentId)) {
        affected.add(parentId);
      }
    }
    lockGroups(spaceId, affected);
    sourceSiblings.remove(groupId);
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
    return spaces.advanceTree(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long deleteGroup(UUID actor, UUID spaceId, UUID groupId, long expectedTreeVersion) {
    var space = spaces.lockMember(actor, spaceId);
    requireTreeVersion(space, expectedTreeVersion);
    var allGroups = groups(spaceId);
    Group group = requireGroup(allGroups, groupId);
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
    lockGroups(spaceId, siblings);
    jdbc.sql("delete from chat_space_group where space_id = :space and id = :id")
        .param("space", spaceId)
        .param("id", groupId)
        .update();
    siblings.remove(groupId);
    reorderGroups(spaceId, group.parentId(), siblings);
    return spaces.advanceTree(spaceId);
  }

  /** Moves an existing placement without changing any session, environment, or cwd data. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long moveSession(
      UUID actor,
      UUID spaceId,
      UUID sessionId,
      @Nullable UUID requestedGroup,
      int position,
      long expectedTreeVersion) {
    var space = spaces.lockMember(actor, spaceId);
    requireTreeVersion(space, expectedTreeVersion);
    UUID groupId = ChatSpaceGroups.resolve(jdbc, spaceId, requestedGroup);
    var allSessions = sessions(spaceId);
    Session source = requireSession(allSessions, sessionId);
    boolean sameGroup = Objects.equals(source.groupId(), groupId);
    var sourceSessions = siblingSessions(allSessions, source.groupId());
    var destinationSessions = sameGroup ? sourceSessions : siblingSessions(allSessions, groupId);
    int destinationSize = destinationSessions.size() - (sameGroup ? 1 : 0);
    requirePosition(position, destinationSize);
    if (sameGroup && source.position() == position) {
      return space.treeVersion();
    }

    if (!sameGroup && groupId != null) {
      lockGroups(spaceId, List.of(groupId));
    }
    var affected = new ArrayList<>(sourceSessions);
    if (!sameGroup) {
      affected.addAll(destinationSessions);
    }
    jdbc.sql(
            "select session_id from chat_space_session where space_id = :space and session_id in (:ids) order by session_id for update")
        .param("space", spaceId)
        .param("ids", affected)
        .query(UUID.class)
        .list();
    sourceSessions.remove(sessionId);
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
    return spaces.advanceTree(spaceId);
  }

  private List<Group> groups(UUID spaceId) {
    return jdbc.sql(
            "select id, parent_group_id, name, position from chat_space_group where space_id = :space and kind = 'NORMAL' order by parent_group_id, position, id")
        .param("space", spaceId)
        .query(
            (rs, row) ->
                new Group(
                    rs.getObject("id", UUID.class),
                    rs.getObject("parent_group_id", UUID.class),
                    rs.getString("name"),
                    rs.getInt("position")))
        .list();
  }

  private List<Session> sessions(UUID spaceId) {
    return jdbc.sql(
            """
            select session_id, group_id, position, environment_id, workspace_mode, cwd,
                   created_by_user_id
            from chat_space_session where space_id = :space and group_id <> :trash
            order by group_id, position, session_id
            """)
        .param("trash", ChatSpaceGroups.trash(jdbc, spaceId))
        .param("space", spaceId)
        .query(
            (rs, row) ->
                new Session(
                    rs.getObject("session_id", UUID.class),
                    rs.getObject("group_id", UUID.class),
                    rs.getInt("position"),
                    rs.getObject("environment_id", UUID.class),
                    WorkspaceMode.valueOf(rs.getString("workspace_mode")),
                    rs.getString("cwd"),
                    rs.getObject("created_by_user_id", UUID.class)))
        .list();
  }

  private static Group requireGroup(List<Group> groups, UUID id) {
    return groups.stream()
        .filter(group -> group.id().equals(id))
        .findFirst()
        .orElseThrow(() -> notFound(GROUP_RESOURCE));
  }

  private static Session requireSession(List<Session> sessions, UUID id) {
    return sessions.stream()
        .filter(session -> session.id().equals(id))
        .findFirst()
        .orElseThrow(() -> notFound(SESSION_RESOURCE));
  }

  private static void requireAcyclic(List<Group> groups, UUID groupId, @Nullable UUID parentId) {
    var parents = new HashMap<UUID, @Nullable UUID>();
    for (Group group : groups) {
      parents.put(group.id(), group.parentId());
    }
    for (UUID ancestor = parentId; ancestor != null; ancestor = parents.get(ancestor)) {
      if (ancestor.equals(groupId)) {
        throw DomainException.conflict("GROUP_CYCLE", "A group cannot be moved below itself");
      }
    }
  }

  private static List<UUID> siblingGroups(List<Group> groups, @Nullable UUID parentId) {
    var ids = new ArrayList<UUID>();
    for (Group group : groups) {
      if (Objects.equals(parentId, group.parentId())) {
        ids.add(group.id());
      }
    }
    return ids;
  }

  private static List<UUID> siblingSessions(List<Session> sessions, @Nullable UUID groupId) {
    var ids = new ArrayList<UUID>();
    for (Session session : sessions) {
      if (Objects.equals(groupId, session.groupId())) {
        ids.add(session.id());
      }
    }
    return ids;
  }

  private void lockGroups(UUID spaceId, List<UUID> ids) {
    jdbc.sql(
            "select id from chat_space_group where space_id = :space and id in (:ids) order by id for update")
        .param("space", spaceId)
        .param("ids", ids)
        .query(UUID.class)
        .list();
  }

  private void reorderGroups(UUID spaceId, @Nullable UUID parentId, List<UUID> ids) {
    if (ids.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            update chat_space_group g set updated_at = current_timestamp, position = o.ordinal - 1
            from unnest(:ids::uuid[]) with ordinality as o(id, ordinal)
            where g.space_id = :space and g.parent_group_id is not distinct from :parent
                and g.id = o.id
            """)
        .param("space", spaceId)
        .param("parent", parentId)
        .param("ids", new SqlArrayValue("uuid", ids.toArray(UUID[]::new)))
        .update();
  }

  private void reorderSessions(UUID spaceId, @Nullable UUID groupId, List<UUID> ids) {
    if (ids.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            update chat_space_session i set updated_at = current_timestamp, position = o.ordinal - 1
            from unnest(:ids::uuid[]) with ordinality as o(id, ordinal)
            where i.space_id = :space and i.group_id is not distinct from :group
                and i.session_id = o.id
            """)
        .param("space", spaceId)
        .param("group", groupId)
        .param("ids", new SqlArrayValue("uuid", ids.toArray(UUID[]::new)))
        .update();
  }

  private static void requirePosition(int position, int siblingCountAfterRemoval) {
    if (position < 0 || position > siblingCountAfterRemoval) {
      throw DomainException.validation("position", "Position is outside the sibling list");
    }
  }

  private static void requireTreeVersion(ChatSpaceService.Space space, long expected) {
    if (space.treeVersion() != expected) {
      throw DomainException.versionConflict("chat-space-tree", expected, space.treeVersion());
    }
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
