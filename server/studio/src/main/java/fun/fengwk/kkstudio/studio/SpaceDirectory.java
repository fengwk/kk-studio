package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

/** Reads and mutates the raw Space directory without consulting Harness state. */
@Service
public class SpaceDirectory {

  private static final String FOLDER_RESOURCE = "space-folder";
  private static final String SESSION_RESOURCE = "session";

  private final SpaceService spaces;
  private final ApplicationEventPublisher events;
  private final IdGenerator ids;
  private final JdbcClient jdbc;

  public SpaceDirectory(
      SpaceService spaces, JdbcClient jdbc, IdGenerator ids, ApplicationEventPublisher events) {
    this.events = events;
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.ids = ids;
  }

  public record Folder(Long id, @Nullable Long parentId, String name, int position) {}

  public record Session(
      Long id,
      @Nullable Long folderId,
      int position,
      Long environmentId,
      WorkspaceMode workspaceMode,
      @Nullable String cwd,
      Long createdByUserId) {}

  public record Directory(List<Folder> folders, List<Session> sessions) {}

  public record CreateFolder(@Nullable Long parentId, String name) {}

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
    return new Directory(folders(spaceId), sessions(spaceId));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Folder createFolder(Long actor, Long spaceId, CreateFolder request) {
    spaces.lockMember(actor, spaceId);
    requireRequest(request);
    Long parent = SpaceFolders.resolve(jdbc, spaceId, request.parentId());
    var allFolders = folders(spaceId);
    String name = validName(request.name());
    Long id = ids.nextId();
    int position = siblingFolders(allFolders, parent).size();
    try {
      jdbc.sql(
              """
              insert into space_folder (id, space_id, parent_id, name, position)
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
    return new Folder(id, request.parentId(), name, position);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void renameFolder(Long actor, Long spaceId, Rename command) {
    spaces.lockMember(actor, spaceId);
    Long folderId = command.id();
    if (command.expectedValue() == null) {
      throw DomainException.validation("expectedName", "Original name is required");
    }
    Folder folder = requireFolder(folders(spaceId), folderId);
    String name = validName(command.value());
    if (folder.name().equals(name)) {
      return;
    }
    requireOriginal(folder.name(), command.expectedValue());
    try {
      jdbc.sql(
              "update space_folder set updated_at = current_timestamp, name = :name where space_id = :space and id = :id")
          .param("name", name)
          .param("space", spaceId)
          .param("id", folderId)
          .update();
    } catch (DuplicateKeyException ex) {
      throw nameExists(ex);
    }
    spaces.directoryChanged(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void moveFolder(Long actor, Long spaceId, Move command) {
    spaces.lockMember(actor, spaceId);
    Long folderId = command.id();
    Long expected = SpaceFolders.resolve(jdbc, spaceId, command.expectedParentId());
    Long parentId = SpaceFolders.resolve(jdbc, spaceId, command.parentId());
    boolean sameParent = Objects.equals(expected, parentId);
    var allFolders = folders(spaceId);
    Folder source = requireFolder(allFolders, folderId);
    requireOriginal(source.parentId(), expected);
    if (!sameParent) {
      requireAcyclic(allFolders, folderId, parentId);
    }
    var sourceSiblings = siblingFolders(allFolders, expected);
    var destinationSiblings = sameParent ? sourceSiblings : siblingFolders(allFolders, parentId);
    sourceSiblings.remove(folderId);
    int position = destinationPosition(command, destinationSiblings);
    if (sameParent && source.position() == position) {
      return;
    }
    destinationSiblings.add(position, folderId);
    if (!sameParent) {
      try {
        jdbc.sql(
                "update space_folder set updated_at = current_timestamp, parent_id = :parent where space_id = :space and id = :id")
            .param("parent", parentId)
            .param("space", spaceId)
            .param("id", folderId)
            .update();
      } catch (DuplicateKeyException ex) {
        throw nameExists(ex);
      }
      reorderFolders(spaceId, source.parentId(), sourceSiblings);
    }
    reorderFolders(spaceId, parentId, destinationSiblings);
    spaces.directoryChanged(spaceId);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  String lockFolderDeletion(Long actor, Long spaceId, Long folderId) {
    return lockEmptyFolder(actor, spaceId, folderId).folder().name();
  }

  private record EmptyFolder(Folder folder, List<Folder> allFolders) {}

  private EmptyFolder lockEmptyFolder(Long actor, Long spaceId, Long folderId) {
    spaces.lockMember(actor, spaceId);
    var allFolders = folders(spaceId);
    Folder folder = requireFolder(allFolders, folderId);
    boolean hasChildren = allFolders.stream().anyMatch(child -> folderId.equals(child.parentId()));
    boolean hasSessions =
        jdbc.sql(
                "select exists(select 1 from space_session where space_id = :space and folder_id = :folder)")
            .param("space", spaceId)
            .param("folder", folderId)
            .query(Boolean.class)
            .single();
    if (hasChildren || hasSessions) {
      throw DomainException.conflict(
          "FOLDER_NOT_EMPTY", "The folder still contains directory entries");
    }
    return new EmptyFolder(folder, allFolders);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void deleteFolder(Long actor, Long spaceId, Long folderId) {
    var empty = lockEmptyFolder(actor, spaceId, folderId);
    var folder = empty.folder();
    events.publishEvent(new SpaceTargetDeleting(spaceId, folderId));
    var siblings = siblingFolders(empty.allFolders(), folder.parentId());
    jdbc.sql("delete from space_folder where space_id = :space and id = :id")
        .param("space", spaceId)
        .param("id", folderId)
        .update();
    siblings.remove(folderId);
    reorderFolders(spaceId, folder.parentId(), siblings);
    spaces.directoryChanged(spaceId);
  }

  /** Moves an existing placement without changing any session, environment, or cwd data. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void moveSession(Long actor, Long spaceId, Move command) {
    spaces.lockMember(actor, spaceId);
    Long sessionId = command.id();
    Long expected = SpaceFolders.resolve(jdbc, spaceId, command.expectedParentId());
    Long folderId = SpaceFolders.resolve(jdbc, spaceId, command.parentId());
    var allSessions = sessions(spaceId);
    Session source = requireSession(allSessions, sessionId);
    requireOriginal(source.folderId(), expected);
    boolean sameFolder = Objects.equals(expected, folderId);
    var sourceSessions = siblingSessions(allSessions, expected);
    var destinationSessions = sameFolder ? sourceSessions : siblingSessions(allSessions, folderId);
    sourceSessions.remove(sessionId);
    int position = destinationPosition(command, destinationSessions);
    if (sameFolder && source.position() == position) {
      return;
    }
    destinationSessions.add(position, sessionId);
    if (!sameFolder) {
      jdbc.sql(
              "update space_session set updated_at = current_timestamp, folder_id = :folder where space_id = :space and session_id = :id")
          .param("folder", folderId)
          .param("space", spaceId)
          .param("id", sessionId)
          .update();
      reorderSessions(spaceId, source.folderId(), sourceSessions);
    }
    reorderSessions(spaceId, folderId, destinationSessions);
    spaces.directoryChanged(spaceId);
  }

  private List<Folder> folders(Long spaceId) {
    return jdbc.sql(
            "select id, parent_id, name, position from space_folder where space_id = :space order by parent_id nulls first, position, id")
        .param("space", spaceId)
        .query(
            (rs, row) ->
                new Folder(
                    rs.getObject("id", Long.class),
                    rs.getObject("parent_id", Long.class),
                    rs.getString("name"),
                    rs.getInt("position")))
        .list();
  }

  private List<Session> sessions(Long spaceId) {
    return jdbc.sql(
            """
            select session_id, folder_id, position, environment_id, workspace_mode, cwd,
                   created_by_user_id
            from space_session where space_id = :space
            order by folder_id nulls first, position, session_id
            """)
        .param("space", spaceId)
        .query(
            (rs, row) ->
                new Session(
                    rs.getObject("session_id", Long.class),
                    rs.getObject("folder_id", Long.class),
                    rs.getInt("position"),
                    rs.getObject("environment_id", Long.class),
                    WorkspaceMode.valueOf(rs.getString("workspace_mode")),
                    rs.getString("cwd"),
                    rs.getObject("created_by_user_id", Long.class)))
        .list();
  }

  private static Folder requireFolder(List<Folder> folders, Long id) {
    return folders.stream()
        .filter(folder -> folder.id().equals(id))
        .findFirst()
        .orElseThrow(() -> notFound(FOLDER_RESOURCE));
  }

  private static Session requireSession(List<Session> sessions, Long id) {
    return sessions.stream()
        .filter(session -> session.id().equals(id))
        .findFirst()
        .orElseThrow(() -> notFound(SESSION_RESOURCE));
  }

  private static void requireAcyclic(List<Folder> folders, Long folderId, @Nullable Long parentId) {
    var parents = new HashMap<Long, @Nullable Long>();
    for (Folder folder : folders) {
      parents.put(folder.id(), folder.parentId());
    }
    for (Long ancestor = parentId; ancestor != null; ancestor = parents.get(ancestor)) {
      if (ancestor.equals(folderId)) {
        throw DomainException.conflict("FOLDER_CYCLE", "A folder cannot be moved below itself");
      }
    }
  }

  private static List<Long> siblingFolders(List<Folder> folders, @Nullable Long parentId) {
    var ids = new ArrayList<Long>();
    for (Folder folder : folders) {
      if (Objects.equals(parentId, folder.parentId())) {
        ids.add(folder.id());
      }
    }
    return ids;
  }

  private static List<Long> siblingSessions(List<Session> sessions, @Nullable Long folderId) {
    var ids = new ArrayList<Long>();
    for (Session session : sessions) {
      if (Objects.equals(folderId, session.folderId())) {
        ids.add(session.id());
      }
    }
    return ids;
  }

  private void reorderFolders(Long spaceId, @Nullable Long parentId, List<Long> ids) {
    if (ids.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            update space_folder g set updated_at = current_timestamp, position = o.ordinal - 1
            from unnest(:ids::bigint[]) with ordinality as o(id, ordinal)
            where g.space_id = :space and g.parent_id is not distinct from :parent
                and g.id = o.id and g.position <> o.ordinal - 1
            """)
        .param("space", spaceId)
        .param("parent", parentId)
        .param("ids", new SqlArrayValue("bigint", ids.toArray()))
        .update();
  }

  private void reorderSessions(Long spaceId, @Nullable Long folderId, List<Long> ids) {
    if (ids.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            update space_session i set updated_at = current_timestamp, position = o.ordinal - 1
            from unnest(:ids::bigint[]) with ordinality as o(id, ordinal)
            where i.space_id = :space and i.folder_id is not distinct from :folder
                and i.session_id = o.id and i.position <> o.ordinal - 1
            """)
        .param("space", spaceId)
        .param("folder", folderId)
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

  private static void requireRequest(@Nullable CreateFolder request) {
    if (request == null) {
      throw DomainException.validation("request", "A folder creation request is required");
    }
  }

  private static DomainException nameExists(Throwable cause) {
    return DomainException.duplicate(
        FOLDER_RESOURCE, "A folder with this sibling name already exists", cause);
  }

  private static DomainException notFound(String resource) {
    return DomainException.notFound(resource, "RESOURCE_NOT_FOUND", "Resource not found");
  }
}
