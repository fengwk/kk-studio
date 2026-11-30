package fun.fengwk.kkstudio.workspace;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService.UserSummary;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.StudioUserLock.Access;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** Workspace configuration, membership management, and the structure mutation lock boundary. */
@Service
public class WorkspaceService {
  private static final String SELECT_SPACE =
      """
      select w.id, w.title, w.archived_at, w.version, w.tree_version, w.default_agent_name,
             w.default_environment_id, w.default_yolo_enabled
      from workspace w
      """;
  private static final String MEMBER =
      """
      exists (select 1 from workspace_member m where m.workspace_id = w.id and m.user_id = :user)
      """;
  private static final String LIST_ORDER = " order by w.archived_at nulls first, w.title_key, w.id";

  private final JdbcClient jdbc;
  private final StudioUserLock userLock;
  private final StudioAccountService accounts;
  private final WorkspaceScheduleSuspension suspension;

  public WorkspaceService(
      JdbcClient jdbc,
      StudioUserLock userLock,
      StudioAccountService accounts,
      WorkspaceScheduleSuspension suspension) {
    this.jdbc = jdbc;
    this.userLock = userLock;
    this.accounts = accounts;
    this.suspension = suspension;
  }

  public record Space(
      UUID id,
      String title,
      OffsetDateTime archivedAt,
      long version,
      long treeVersion,
      String defaultAgentName,
      UUID defaultEnvironmentId,
      boolean defaultYoloEnabled) {}

  public record Create(
      String title,
      String rootFolderName,
      String defaultAgentName,
      UUID defaultEnvironmentId,
      boolean defaultYoloEnabled) {}

  /** A null change leaves the field untouched; a change with a null value clears it. */
  public record Change<T>(T value) {}

  public record Patch(
      long expectedVersion,
      String title,
      Boolean archived,
      Change<String> defaultAgentName,
      Change<UUID> defaultEnvironmentId,
      Boolean defaultYoloEnabled) {}

  public List<Space> list(StudioPrincipal actor) {
    return jdbc.sql(SELECT_SPACE + " where " + MEMBER + LIST_ORDER)
        .param("user", actor.userId())
        .query(Space.class)
        .list();
  }

  @Transactional
  public List<Space> adminList(StudioPrincipal actor) {
    requireAdmin(userLock.shareAccess(actor.userId()));
    return jdbc.sql(SELECT_SPACE + LIST_ORDER).query(Space.class).list();
  }

  @Transactional
  public Space create(StudioPrincipal actor, UUID idempotencyKey, Create request) {
    requireAdmin(userLock.shareAccess(actor.userId()));
    if (idempotencyKey == null || request == null) {
      throw DomainException.validationReason(
          "INVALID_ARGUMENT", "Idempotency key and request are required");
    }
    UUID id = derivedId("workspace", actor.userId(), idempotencyKey);
    String hash = Sha256.hex(StrictJson.standard().write(request, "workspace creation"));
    String title = name(request.title(), "title");
    String root = name(request.rootFolderName(), "rootFolderName");
    int inserted;
    try {
      inserted =
          jdbc.sql(
                  """
          insert into workspace (id, title, title_key, default_agent_name,
              default_environment_id, default_yolo_enabled, create_request_hash)
          values (:id, :title, :key, :agent, :environment, :yolo, :hash)
          on conflict do nothing
          """)
              .param("id", id)
              .param("title", title)
              .param("key", nameKey(title))
              .param("agent", request.defaultAgentName())
              .param("environment", request.defaultEnvironmentId())
              .param("yolo", request.defaultYoloEnabled())
              .param("hash", hash)
              .update();
    } catch (DataIntegrityViolationException ex) {
      throw invalidDefaults();
    }
    if (inserted == 0) {
      String originalHash =
          jdbc.sql("select create_request_hash from workspace where id = :id")
              .param("id", id)
              .query(String.class)
              .optional()
              .orElseThrow(WorkspaceService::titleExists);
      if (!originalHash.equals(hash)) {
        throw DomainException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Creation key already used for a different request");
      }
    } else {
      jdbc.sql(
              """
          insert into workspace_folder (id, workspace_id, name, name_key, position)
          values (:folder, :space, :name, :key, 0)
          """)
          .param("folder", derivedId("root-folder", id, idempotencyKey))
          .param("space", id)
          .param("name", root)
          .param("key", nameKey(root))
          .update();
    }
    // Reconstruct the original response, not the subsequently edited space.
    return new Space(
        id,
        title,
        null,
        0,
        0,
        request.defaultAgentName(),
        request.defaultEnvironmentId(),
        request.defaultYoloEnabled());
  }

  @Transactional
  public Space patch(StudioPrincipal actor, UUID id, Patch patch) {
    requireAdmin(userLock.shareAccess(actor.userId()));
    Space old = lockWorkspace(id);
    if (old.version() != patch.expectedVersion()) {
      throw DomainException.versionConflict("workspace", patch.expectedVersion(), old.version());
    }
    String title = patch.title() == null ? old.title() : name(patch.title(), "title");
    OffsetDateTime archivedAt = old.archivedAt();
    if (Boolean.TRUE.equals(patch.archived()) && archivedAt == null) {
      archivedAt = jdbc.sql("select current_timestamp(3)").query(OffsetDateTime.class).single();
    } else if (Boolean.FALSE.equals(patch.archived())) {
      archivedAt = null;
    }
    String agent =
        patch.defaultAgentName() == null
            ? old.defaultAgentName()
            : patch.defaultAgentName().value();
    UUID environment =
        patch.defaultEnvironmentId() == null
            ? old.defaultEnvironmentId()
            : patch.defaultEnvironmentId().value();
    boolean yolo =
        patch.defaultYoloEnabled() == null ? old.defaultYoloEnabled() : patch.defaultYoloEnabled();
    Space updated;
    try {
      updated =
          jdbc.sql(
                  """
          update workspace set title = :title, title_key = :key, archived_at = :archived,
              default_agent_name = :agent, default_environment_id = :environment,
              default_yolo_enabled = :yolo, version = version + 1
          where id = :id
          returning id, title, archived_at, version, tree_version, default_agent_name,
                    default_environment_id, default_yolo_enabled
          """)
              .param("title", title)
              .param("key", nameKey(title))
              .param("archived", archivedAt)
              .param("agent", agent)
              .param("environment", environment)
              .param("yolo", yolo)
              .param("id", id)
              .query(Space.class)
              .single();
    } catch (DuplicateKeyException ex) {
      throw titleExists();
    } catch (DataIntegrityViolationException ex) {
      throw invalidDefaults();
    }
    WorkspaceNotifications.notify(jdbc, id, "workspace", updated.version());
    WorkspaceNotifications.notifyMembers(jdbc, id);
    return updated;
  }

  @Transactional
  public List<UserSummary> members(StudioPrincipal actor, UUID workspaceId) {
    requireAdmin(userLock.shareAccess(actor.userId()));
    List<UUID> ids =
        jdbc.sql(
                """
        select m.user_id from workspace w left join workspace_member m on m.workspace_id = w.id
        where w.id = :workspace
        """)
            .param("workspace", workspaceId)
            .query((row, index) -> row.getObject("user_id", UUID.class))
            .list();
    if (ids.isEmpty()) {
      throw notFound();
    }
    return accounts.summaries(ids.stream().filter(Objects::nonNull).toList());
  }

  @Transactional
  public void addMember(StudioPrincipal actor, UUID workspaceId, UUID userId) {
    Access target = lockMembershipAccounts(actor, userId);
    lockWorkspace(workspaceId);
    if (target == null) {
      throw DomainException.notFound("user");
    }
    if (!target.enabled()) {
      if (isMember(workspaceId, userId)) {
        return;
      }
      throw DomainException.conflict("USER_DISABLED", "Account is disabled");
    }
    int inserted =
        jdbc.sql(
                """
        insert into workspace_member (workspace_id, user_id) values (:workspace, :user)
        on conflict do nothing
        """)
            .param("workspace", workspaceId)
            .param("user", userId)
            .update();
    if (inserted != 0) {
      WorkspaceNotifications.notifyMembership(jdbc, workspaceId, userId, false);
    }
  }

  @Transactional
  public void removeMember(StudioPrincipal actor, UUID workspaceId, UUID userId) {
    lockMembershipAccounts(actor, userId);
    lockWorkspace(workspaceId);
    int removed =
        jdbc.sql("delete from workspace_member where workspace_id = :workspace and user_id = :user")
            .param("workspace", workspaceId)
            .param("user", userId)
            .update();
    if (removed != 0) {
      suspension.suspendInWorkspace(workspaceId, userId);
      WorkspaceNotifications.notifyMembership(jdbc, workspaceId, userId, true);
    }
  }

  private Access lockMembershipAccounts(StudioPrincipal actor, UUID targetId) {
    UUID adminId = actor.userId();
    if (adminId.compareTo(targetId) > 0) {
      Access target = userLock.shareAccess(targetId);
      requireAdmin(userLock.shareAccess(adminId));
      return target;
    }
    Access admin = userLock.shareAccess(adminId);
    requireAdmin(admin);
    return adminId.equals(targetId) ? admin : userLock.shareAccess(targetId);
  }

  private static void requireAdmin(Access access) {
    if (access == null || !access.enabled() || access.role() != StudioRole.ADMIN) {
      throw DomainException.forbidden("ADMIN_REQUIRED", "Administrator required");
    }
  }

  public boolean allows(StudioPrincipal actor, UUID id) {
    return isMember(id, actor.userId());
  }

  private boolean isMember(UUID id, UUID userId) {
    return jdbc.sql(
            "select exists(select 1 from workspace_member where workspace_id = :id and user_id = :user)")
        .param("id", id)
        .param("user", userId)
        .query(Boolean.class)
        .single();
  }

  Space get(StudioPrincipal actor, UUID id) {
    return jdbc.sql(SELECT_SPACE + " where w.id = :id and " + MEMBER)
        .param("id", id)
        .param("user", actor.userId())
        .query(Space.class)
        .optional()
        .orElseThrow(WorkspaceService::notFound);
  }

  Space lock(StudioPrincipal actor, UUID id) {
    if (!userLock.shareEnabled(actor.userId()) || !allows(actor, id)) {
      throw notFound();
    }
    Space space = lockWorkspace(id);
    if (!lockMember(id, actor.userId())) {
      throw notFound();
    }
    return space;
  }

  Space lockWorkspace(UUID id) {
    return jdbc.sql(SELECT_SPACE + " where w.id = :id for update")
        .param("id", id)
        .query(Space.class)
        .optional()
        .orElseThrow(WorkspaceService::notFound);
  }

  boolean lockMember(UUID workspaceId, UUID userId) {
    return jdbc.sql(
            "select user_id from workspace_member where workspace_id = :workspace and user_id = :user for share")
        .param("workspace", workspaceId)
        .param("user", userId)
        .query(UUID.class)
        .optional()
        .isPresent();
  }

  long advance(UUID spaceId) {
    long version =
        jdbc.sql(
                "update workspace set tree_version = tree_version + 1 where id = :id returning tree_version")
            .param("id", spaceId)
            .query(Long.class)
            .single();
    WorkspaceNotifications.notify(jdbc, spaceId, "tree", version);
    return version;
  }

  static void requireTreeVersion(Space space, long expected) {
    if (space.treeVersion() != expected) {
      throw DomainException.versionConflict("workspace-tree", expected, space.treeVersion());
    }
  }

  static DomainException resourceNotFound() {
    return DomainException.notFound("resource", "RESOURCE_NOT_FOUND", "Resource not found");
  }

  static String name(String value, String field) {
    String normalized = value == null ? "" : value.strip();
    if (normalized.isEmpty()
        || normalized.length() > 256
        || normalized.chars().anyMatch(Character::isISOControl)) {
      throw DomainException.validation(
          field, "Expected a nonblank name of at most 256 characters without controls");
    }
    return normalized;
  }

  static String nameKey(String value) {
    return value.toLowerCase(Locale.ROOT);
  }

  static UUID derivedId(String kind, UUID scope, UUID key) {
    return UUID.nameUUIDFromBytes(
        (kind + ":" + scope + ":" + key).getBytes(StandardCharsets.UTF_8));
  }

  private static DomainException notFound() {
    return DomainException.notFound("workspace", "WORKSPACE_NOT_FOUND", "Workspace not found");
  }

  private static DomainException titleExists() {
    return DomainException.conflict(
        "WORKSPACE_TITLE_EXISTS", "A workspace already uses this title");
  }

  private static DomainException invalidDefaults() {
    return DomainException.validationReason(
        "INVALID_ARGUMENT", "The default agent or environment does not exist");
  }
}
