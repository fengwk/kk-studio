package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

@Service
public class ChatSpaceService {
  static final String CHANGED_TOPIC = "chat_space_changed";
  private static final String COLUMNS = "id, title, default_for_user_id, archived_at, version";

  public record Space(
      Long id,
      String title,
      @Nullable Long defaultForUserId,
      @Nullable Instant archivedAt,
      long version) {}

  public record Member(Long userId, Role role) {}

  private final IdGenerator ids;
  private final JdbcClient jdbc;
  private final StudioUserLock users;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final ChatSpaceRevocations revocations;
  private final NotificationBus notifications;

  public ChatSpaceService(
      JdbcClient jdbc,
      StudioUserLock users,
      SpaceRelations relations,
      SpaceAccess access,
      ChatSpaceRevocations revocations,
      NotificationBus notifications,
      IdGenerator ids) {
    this.jdbc = jdbc;
    this.ids = ids;
    this.users = users;
    this.relations = relations;
    this.access = access;
    this.revocations = revocations;
    this.notifications = notifications;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Space> openWorkbench(Long actor, String defaultTitle) {
    lockEnabled(actor);
    if (!hasDefault(actor)) {
      // A concurrent insert may win; the subsequent list uses a fresh statement snapshot.
      insertSpace(actor, title(defaultTitle), actor);
    }
    return listMemberSpaces(actor);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Space create(Long actor, String requestedTitle) {
    lockEnabled(actor);
    return insertSpace(actor, title(requestedTitle), null).orElseThrow();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Space requireMember(Long actor, Long spaceId) {
    if (!access.isMember(actor, spaceId)) {
      throw notFound();
    }
    return space(spaceId);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Space lockMember(Long actor, Long spaceId) {
    lockEnabled(actor);
    lockRole(actor, spaceId);
    return space(spaceId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Member> members(Long actor, Long spaceId) {
    requireMember(actor, spaceId);
    return jdbc.sql(
            "select user_id, role from chat_space_member where space_id = :space order by user_id")
        .param("space", spaceId)
        .query(Member.class)
        .list();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Space rename(Long actor, Long spaceId, long expectedVersion, String requestedTitle) {
    lockEnabled(actor);
    requireOwner(lockRole(actor, spaceId));
    Space current = space(spaceId);
    requireVersion(current, expectedVersion);
    String nextTitle = title(requestedTitle);
    if (!current.title().equals(nextTitle)) {
      jdbc.sql(
              "update chat_space set updated_at = current_timestamp, title = :title, version = version + 1 where id = :space")
          .param("title", nextTitle)
          .param("space", spaceId)
          .update();
      changed(spaceId);
    }
    return space(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Space setArchived(Long actor, Long spaceId, long expectedVersion, boolean archived) {
    lockEnabled(actor);
    requireOwner(lockAnyRole(actor, spaceId));
    Space current = space(spaceId);
    requireVersion(current, expectedVersion);
    if (archived && current.defaultForUserId() != null) {
      throw DomainException.conflict("DEFAULT_SPACE", "The default ChatSpace cannot be archived");
    }
    if (archived != (current.archivedAt() != null)) {
      jdbc.sql(
              """
              update chat_space set updated_at = current_timestamp, archived_at = case when :archive then statement_timestamp() else null end,
                unarchived_at = case when :archive then unarchived_at else statement_timestamp() end,
                version = version + 1 where id = :space
              """)
          .param("archive", archived)
          .param("space", spaceId)
          .update();
      revocations.sharingChanged(spaceId);
      changed(spaceId);
    }
    return space(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void putMember(Long actor, Long spaceId, Long member, Role role) {
    boolean targetEnabled = lockMemberAccounts(actor, member);
    requireOwner(lockRole(actor, spaceId));
    if (role == null) {
      throw DomainException.validation("role", "A ChatSpace member role is required");
    }
    if (!targetEnabled) {
      throw DomainException.notFound("user");
    }
    var previous = relations.membership(spaceId, member);
    if (previous.orElse(null) == role) {
      return;
    }
    if (previous.orElse(null) == Role.OWNER) {
      requireOtherOwner(spaceId, member);
      jdbc.sql(
              "delete from chat_space_trash_confirmation where space_id = :space and actor_id = :actor")
          .param("space", spaceId)
          .param("actor", member)
          .update();
    }
    jdbc.sql(
            """
            insert into chat_space_member (space_id, user_id, role) values (:space, :user, :role)
            on conflict (space_id, user_id) do update set updated_at = current_timestamp, role = excluded.role
            """)
        .param("space", spaceId)
        .param("user", member)
        .param("role", role.name())
        .update();
    if (previous.isEmpty()) {
      revocations.sharingChanged(spaceId);
    }
    changed(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void removeMember(Long actor, Long spaceId, Long member) {
    lockMemberAccounts(actor, member);
    Role actorRole = lockRole(actor, spaceId);
    if (!actor.equals(member)) {
      requireOwner(actorRole);
    }
    var current = relations.membership(spaceId, member).orElseThrow(ChatSpaceService::notFound);
    if (current == Role.OWNER) {
      requireOtherOwner(spaceId, member);
    }
    var environments = sharedAssets(spaceId, member, SpaceRelations.AssetKind.ENVIRONMENT);
    var agents = sharedAssets(spaceId, member, SpaceRelations.AssetKind.AGENT);
    jdbc.sql("delete from chat_space_member where space_id = :space and user_id = :user")
        .param("space", spaceId)
        .param("user", member)
        .update();
    revocations.removedMember(spaceId, member, environments, agents);
    changed(spaceId);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void directoryChanged(Long spaceId) {
    changed(spaceId);
  }

  private boolean hasDefault(Long actor) {
    return jdbc.sql("select exists(select 1 from chat_space where default_for_user_id = :actor)")
        .param("actor", actor)
        .query(Boolean.class)
        .single();
  }

  private Optional<Space> insertSpace(Long actor, String title, @Nullable Long defaultFor) {
    Long id = ids.nextId();
    var result =
        jdbc.sql(
                """
            insert into chat_space (id, title, default_for_user_id) values (:id, :title, :defaultFor)
            on conflict (default_for_user_id) do nothing returning
            """
                    + COLUMNS)
            .param("id", id)
            .param("title", title)
            .param("defaultFor", defaultFor)
            .query(Space.class)
            .optional();
    if (result.isPresent()) {
      jdbc.sql(
              "insert into chat_space_member (space_id, user_id, role) values (:space, :actor, 'OWNER')")
          .param("space", id)
          .param("actor", actor)
          .update();
      jdbc.sql(
              """
          insert into chat_space_group (id, space_id, kind, name)
          values (:root, :space, 'ROOT', 'ROOT'), (:trash, :space, 'TRASH', 'TRASH')
          """)
          .param("root", ids.nextId())
          .param("trash", ids.nextId())
          .param("space", id)
          .update();
      changed(id);
    }
    return result;
  }

  private List<Space> listMemberSpaces(Long actor) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from chat_space where exists (select 1 from chat_space_member"
                + " where space_id = chat_space.id and user_id = :actor) order by archived_at nulls first, title, id")
        .param("actor", actor)
        .query(Space.class)
        .list();
  }

  private Space space(Long spaceId) {
    return jdbc.sql("select " + COLUMNS + " from chat_space where id = :id")
        .param("id", spaceId)
        .query(Space.class)
        .optional()
        .orElseThrow(ChatSpaceService::notFound);
  }

  private void lockEnabled(Long userId) {
    if (!users.shareEnabled(userId)) {
      throw notFound();
    }
  }

  private boolean lockMemberAccounts(Long actor, Long target) {
    boolean enabled = false;
    for (Long id : Stream.of(actor, target).distinct().sorted().toList()) {
      boolean current = users.shareEnabled(id);
      if (id.equals(actor) && !current) {
        throw notFound();
      }
      if (id.equals(target)) {
        enabled = current;
      }
    }
    return enabled;
  }

  void lockDirectoryMember(Long actor, Long spaceId) {
    lockEnabled(actor);
    lockRole(actor, spaceId, false);
  }

  void requireTrashOwner(Long actor, Long spaceId) {
    requireMember(actor, spaceId);
    requireOwner(relations.membership(spaceId, actor).orElseThrow(ChatSpaceService::notFound));
  }

  void lockTrashOwner(Long actor, Long spaceId) {
    lockEnabled(actor);
    requireOwner(lockRole(actor, spaceId, false));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void trashChanged(Long spaceId) {
    notifications.publish("chat_space_trash_changed", spaceId.toString());
  }

  private Role lockRole(Long actor, Long spaceId) {
    return lockRole(actor, spaceId, true);
  }

  private Role lockRole(Long actor, Long spaceId, boolean exclusive) {
    var membership =
        relations.lockMembership(spaceId, actor, exclusive).orElseThrow(ChatSpaceService::notFound);
    if (membership.archived()) {
      throw SpaceAccess.spaceArchived();
    }
    return membership.role();
  }

  private Role lockAnyRole(Long actor, Long spaceId) {
    return relations
        .lockMembership(spaceId, actor, true)
        .orElseThrow(ChatSpaceService::notFound)
        .role();
  }

  private void requireOtherOwner(Long space, Long member) {
    boolean another =
        jdbc.sql(
                """
            select exists(select 1 from chat_space_member where space_id = :space
              and user_id <> :member and role = 'OWNER')
            """)
            .param("space", space)
            .param("member", member)
            .query(Boolean.class)
            .single();
    if (!another) {
      throw DomainException.conflict("LAST_OWNER", "A ChatSpace must have at least one owner");
    }
  }

  private List<Long> sharedAssets(Long spaceId, Long owner, SpaceRelations.AssetKind kind) {
    return jdbc.sql(
            "select "
                + ChatSpaceJdbcRelations.assetColumn(kind)
                + " from "
                + ChatSpaceJdbcRelations.shareTable(kind)
                + " where space_id = :space and shared_by_user_id = :owner")
        .param("space", spaceId)
        .param("owner", owner)
        .query(Long.class)
        .list();
  }

  private void changed(Long spaceId) {
    notifications.publish(CHANGED_TOPIC, spaceId.toString());
  }

  private static void requireVersion(Space space, long expected) {
    if (space.version() != expected) {
      throw DomainException.versionConflict("chat-space", expected, space.version());
    }
  }

  private static void requireOwner(Role role) {
    if (role != Role.OWNER) {
      throw DomainException.forbidden(
          "CHAT_SPACE_OWNER_REQUIRED", "ChatSpace owner role is required");
    }
  }

  private static String title(String value) {
    String title = value == null ? "" : value.strip();
    if (title.isEmpty()
        || title.codePointCount(0, title.length()) > 256
        || title.chars().anyMatch(Character::isISOControl)) {
      throw DomainException.validation(
          "title", "Expected a nonblank title of at most 256 characters without controls");
    }
    return title;
  }

  static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }
}
