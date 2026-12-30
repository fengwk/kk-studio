package fun.fengwk.kkstudio.studio;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.PlatformAccountCreatedEvent;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.ScopeAccessChanged;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.List;
import java.util.stream.Stream;

@Service
public class ChatSpaceService {
  static final String CHANGED_TOPIC = "space_changed";
  private static final String COLUMNS = "id, title, owner_user_id, version";

  public record Space(Long id, String title, Long ownerUserId, long version) {}

  public record Member(Long userId) {}

  private final ApplicationEventPublisher events;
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
      ApplicationEventPublisher events,
      IdGenerator ids) {
    this.jdbc = jdbc;
    this.ids = ids;
    this.users = users;
    this.relations = relations;
    this.access = access;
    this.revocations = revocations;
    this.notifications = notifications;
    this.events = events;
  }

  @EventListener
  @Transactional(propagation = Propagation.MANDATORY)
  public void initializeSpace(PlatformAccountCreatedEvent event) {
    insertSpace(event.userId(), "My Space");
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Space> openWorkbench(Long actor) {
    lockEnabled(actor);
    return listMemberSpaces(actor);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Space create(Long actor, String requestedTitle) {
    lockEnabled(actor);
    return insertSpace(actor, title(requestedTitle));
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
    return lockSpace(actor, spaceId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Member> members(Long actor, Long spaceId) {
    requireMember(actor, spaceId);
    return jdbc.sql("select user_id from space_member where space_id = :space order by user_id")
        .param("space", spaceId)
        .query(Member.class)
        .list();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Space rename(Long actor, Long spaceId, long expectedVersion, String requestedTitle) {
    lockEnabled(actor);
    Space current = lockOwner(actor, spaceId);
    requireVersion(current, expectedVersion);
    String nextTitle = title(requestedTitle);
    if (!current.title().equals(nextTitle)) {
      jdbc.sql(
              "update space set updated_at = current_timestamp, title = :title, version = version + 1 where id = :space")
          .param("title", nextTitle)
          .param("space", spaceId)
          .update();
      changed(spaceId);
    }
    return space(spaceId);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  Space lockTransfer(Long actor, Long spaceId, Long userId, long expectedVersion) {
    boolean enabled = lockMemberAccounts(actor, userId);
    Space current = lockOwner(actor, spaceId);
    requireVersion(current, expectedVersion);
    if (actor.equals(userId)) {
      throw DomainException.validation("userId", "Choose another member");
    }
    if (!enabled || !relations.membership(spaceId, userId)) {
      throw DomainException.notFound("user");
    }
    return current;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Space transfer(Long actor, Long spaceId, Long userId, long expectedVersion) {
    lockTransfer(actor, spaceId, userId, expectedVersion);
    jdbc.sql(
            """
        update space set owner_user_id = :user, updated_at = current_timestamp,
          version = version + 1 where id = :space
        """)
        .param("user", userId)
        .param("space", spaceId)
        .update();
    changed(spaceId);
    return space(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(Long actor, Long spaceId, long expectedVersion, String name) {
    lockEnabled(actor);
    Space current = lockOwner(actor, spaceId);
    requireVersion(current, expectedVersion);
    if (!current.title().equals(name)) {
      throw DomainException.validation("name", "Enter the exact space name");
    }
    requireEmpty(spaceId);
    deleteEmptySpace(spaceId);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  Space lockDeletion(Long actor, Long spaceId, long expectedVersion) {
    lockEnabled(actor);
    Space current = lockOwner(actor, spaceId);
    requireVersion(current, expectedVersion);
    requireEmpty(spaceId);
    return current;
  }

  private void requireEmpty(Long spaceId) {
    boolean occupied =
        jdbc.sql(
                """
        select exists(select 1 from space_folder where space_id = :space)
            or exists(select 1 from space_session where space_id = :space)
            or exists(select 1 from space_creation where space_id = :space
                      and state not in ('ABORTED', 'DELETED'))
        """)
            .param("space", spaceId)
            .query(Boolean.class)
            .single();
    if (occupied) {
      throw DomainException.conflict("SPACE_NOT_EMPTY", "The space is not empty");
    }
  }

  private void deleteEmptySpace(Long spaceId) {
    events.publishEvent(new SpaceTargetDeleting(spaceId, null));
    jdbc.sql(
            "delete from space_creation where space_id = :space and state in ('ABORTED','DELETED')")
        .param("space", spaceId)
        .update();
    jdbc.sql("delete from space where id = :space").param("space", spaceId).update();
    changed(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void putMember(Long actor, Long spaceId, Long member) {
    boolean targetEnabled = lockMemberAccounts(actor, member);
    lockOwner(actor, spaceId);
    if (!targetEnabled) {
      throw DomainException.notFound("user");
    }
    int inserted =
        jdbc.sql(
                """
        insert into space_member (space_id, user_id) values (:space, :user)
        on conflict (space_id, user_id) do nothing
        """)
            .param("space", spaceId)
            .param("user", member)
            .update();
    if (inserted != 0) {
      changed(spaceId);
    }
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void removeMember(Long actor, Long spaceId, Long member) {
    lockMemberAccounts(actor, member);
    Space current = lockSpace(actor, spaceId);
    if (!actor.equals(member)) {
      requireOwner(current, actor);
    }
    if (current.ownerUserId().equals(member)) {
      throw DomainException.conflict(
          "OWNER_TRANSFER_REQUIRED", "Transfer ownership before leaving");
    }
    int removed =
        jdbc.sql("delete from space_member where space_id = :space and user_id = :user")
            .param("space", spaceId)
            .param("user", member)
            .update();
    if (removed == 0) {
      throw notFound();
    }
    revocations.removedMember(spaceId, member);
    events.publishEvent(new ScopeAccessChanged(spaceId, member));
    changed(spaceId);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void directoryChanged(Long spaceId) {
    changed(spaceId);
  }

  private Space insertSpace(Long actor, String title) {
    Long id = ids.nextId();
    Space result =
        jdbc.sql(
                "insert into space (id, title, owner_user_id) values (:id, :title, :actor) returning "
                    + COLUMNS)
            .param("id", id)
            .param("title", title)
            .param("actor", actor)
            .query(Space.class)
            .single();
    jdbc.sql("insert into space_member (space_id, user_id) values (:space, :actor)")
        .param("space", id)
        .param("actor", actor)
        .update();
    changed(id);
    return result;
  }

  private List<Space> listMemberSpaces(Long actor) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from space where exists (select 1 from space_member"
                + " where space_id = space.id and user_id = :actor) order by title, id")
        .param("actor", actor)
        .query(Space.class)
        .list();
  }

  private Space space(Long spaceId) {
    return jdbc.sql("select " + COLUMNS + " from space where id = :id")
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

  private Space lockSpace(Long actor, Long spaceId) {
    if (!relations.lockMembership(spaceId, actor, true)) {
      throw notFound();
    }
    return space(spaceId);
  }

  private Space lockOwner(Long actor, Long spaceId) {
    Space current = lockSpace(actor, spaceId);
    requireOwner(current, actor);
    return current;
  }

  private void changed(Long spaceId) {
    notifications.publish(CHANGED_TOPIC, spaceId.toString());
  }

  private static void requireVersion(Space space, long expected) {
    if (space.version() != expected) {
      throw DomainException.versionConflict("chat-space", expected, space.version());
    }
  }

  static void requireOwner(Space current, Long actor) {
    if (!current.ownerUserId().equals(actor)) {
      throw DomainException.forbidden(
          "CHAT_SPACE_OWNER_REQUIRED", "ChatSpace ownership is required");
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
