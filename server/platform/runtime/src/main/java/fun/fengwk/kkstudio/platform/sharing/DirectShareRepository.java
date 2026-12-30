package fun.fengwk.kkstudio.platform.sharing;

import lombok.AllArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.sharing.dto.ShareRecipientDTO;

import java.util.List;
import java.util.Locale;
import java.util.Set;

@Repository
@AllArgsConstructor
public class DirectShareRepository {
  private final JdbcClient jdbc;
  private final ApplicationEventPublisher events;
  private final NotificationBus notifications;

  private static String table(AssetType type) {
    return type.name().toLowerCase(Locale.ROOT);
  }

  void lockEnabled(Set<Long> ids) {
    var enabled =
        jdbc.sql(
                "select id from user_account where id in (:ids) and disabled_at is null order by id for share")
            .param("ids", ids)
            .query(Long.class)
            .set();
    if (!enabled.equals(ids)) {
      throw DomainException.forbidden("ACCOUNT_UNAVAILABLE", "Enabled accounts required");
    }
  }

  Long lockAsset(AssetType type, Long id) {
    return jdbc.sql(
            "select owner_user_id from "
                + table(type)
                + " where id = ? and deleted_at is null for update")
        .param(id)
        .query(Long.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound(table(type)));
  }

  List<ShareRecipientDTO> list(AssetType type, Long id) {
    return jdbc.sql(
            """
        select u.id, u.username, u.disabled_at is not null as disabled
        from %1$s_share s join user_account u on u.id = s.user_id
        where s.%1$s_id = ? order by u.username, u.id
        """
                .formatted(table(type)))
        .param(id)
        .query(
            (rs, row) ->
                new ShareRecipientDTO(
                    rs.getString("id"), rs.getString("username"), rs.getBoolean("disabled")))
        .list();
  }

  void insert(AssetType type, Long id, Long userId) {
    int inserted =
        jdbc.sql(
                "insert into %1$s_share (%1$s_id,user_id) values (?,?) on conflict do nothing"
                    .formatted(table(type)))
            .params(id, userId)
            .update();
    if (inserted == 0) {
      throw DomainException.conflict("ALREADY_SHARED", "Already shared with this user");
    }
    changed(type, id);
  }

  void remove(AssetType type, Long id, Long owner, Long userId) {
    int removed =
        jdbc.sql("delete from %1$s_share where %1$s_id = ? and user_id = ?".formatted(table(type)))
            .params(id, userId)
            .update();
    if (removed == 0) {
      throw DomainException.notFound("share");
    }
    events.publishEvent(new DirectShareRevoked(type, id, owner, userId));
    changed(type, id);
  }

  private void changed(AssetType type, Long id) {
    notifications.publish("space_access", "share:" + table(type) + ":" + id);
  }

  Set<Long> currentGrants(AssetType type, Long userId, Set<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    return jdbc.sql(
            """
        select a.id from %1$s a join %1$s_share s on s.%1$s_id = a.id
        join user_account o on o.id = a.owner_user_id and o.disabled_at is null
        join user_account u on u.id = s.user_id and u.disabled_at is null
        where s.user_id = ? and a.deleted_at is null and a.id = any(?)
        """
                .formatted(table(type)))
        .params(userId, new SqlArrayValue("bigint", ids.toArray()))
        .query(Long.class)
        .set();
  }

  public void updateCli(Long userId, Long id, List<String> permissions) {
    Long owner =
        jdbc.sql("select owner_user_id from agent where id = ? and owner_user_id <> ?")
            .params(id, userId)
            .query(Long.class)
            .optional()
            .orElseThrow(() -> DomainException.notFound("share"));
    lockEnabled(Set.of(owner, userId));
    lockAsset(AssetType.AGENT, id);
    int count =
        jdbc.sql(
                """
        update agent_share s set cli_permissions = :permissions, updated_at = statement_timestamp()
        from agent a
        where s.agent_id = a.id and a.id = :id and s.user_id = :user
          and :permissions <@ a.cli_permissions
        """)
            .param("permissions", new SqlArrayValue("text", permissions.toArray()))
            .param("id", id)
            .param("user", userId)
            .update();
    if (count == 0) {
      throw DomainException.forbidden(
          "CLI_NOT_GRANTED", "Requires a current share and allowed CLI permissions");
    }
    changed(AssetType.AGENT, id);
  }

  public List<String> effectiveCli(Long userId, Long id) {
    return jdbc.sql(
            """
        select p.permission from agent a
        join user_account o on o.id = a.owner_user_id and o.disabled_at is null
        join user_account u on u.id = :user and u.disabled_at is null
        left join agent_share s on s.agent_id = a.id and s.user_id = u.id
        cross join lateral unnest(a.cli_permissions) with ordinality p(permission,position)
        where a.id = :id and a.deleted_at is null
          and (a.owner_user_id = u.id or p.permission = any(s.cli_permissions))
        order by p.position
        """)
        .param("id", id)
        .param("user", userId)
        .query(String.class)
        .list();
  }
}
