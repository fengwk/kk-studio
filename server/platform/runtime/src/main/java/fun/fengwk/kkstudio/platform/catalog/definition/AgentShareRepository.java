package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.AllArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.DirectShareRepository;
import fun.fengwk.kkstudio.platform.account.dto.ShareRecipientDTO;

import java.util.List;
import java.util.Set;

@Repository
@AllArgsConstructor
public class AgentShareRepository implements DirectShareRepository {
  private static final String GRANTS =
      """
      select a.id, s.user_id from agent a join agent_share s on s.agent_id = a.id
      join user_account o on o.id = a.owner_user_id and o.disabled_at is null
      join user_account u on u.id = s.user_id and u.disabled_at is null
      where a.deleted_at is null
      """;
  private final JdbcClient jdbc;

  @Override
  public Long lockAsset(Long id) {
    return jdbc.sql(
            "select owner_user_id from agent where id = ? and deleted_at is null for update")
        .param(id)
        .query(Long.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("agent"));
  }

  @Override
  public List<ShareRecipientDTO> list(Long id) {
    return jdbc.sql(
            """
        select u.id, u.username, u.disabled_at is not null as disabled
        from agent_share s join user_account u on u.id = s.user_id
        where s.agent_id = ? order by u.username, u.id
        """)
        .param(id)
        .query(
            (rs, row) ->
                new ShareRecipientDTO(
                    rs.getString("id"), rs.getString("username"), rs.getBoolean("disabled")))
        .list();
  }

  @Override
  public List<Long> recipientIds(Long id) {
    return jdbc.sql("select user_id from agent_share where agent_id = ?")
        .param(id)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> removeAll(Long id) {
    return jdbc.sql("delete from agent_share where agent_id = ? returning user_id")
        .param(id)
        .query(Long.class)
        .list();
  }

  @Override
  public boolean insert(Long id, Long userId) {
    return jdbc.sql(
                "insert into agent_share (agent_id,user_id) values (?,?) on conflict do nothing")
            .params(id, userId)
            .update()
        == 1;
  }

  @Override
  public boolean remove(Long id, Long userId) {
    return jdbc.sql("delete from agent_share where agent_id = ? and user_id = ?")
            .params(id, userId)
            .update()
        == 1;
  }

  @Override
  public Set<Grant> currentGrants(Set<Grant> requested) {
    if (requested.isEmpty()) {
      return Set.of();
    }
    var pairs = List.copyOf(requested);
    return jdbc.sql(GRANTS + " and (s.user_id,a.id) in (select * from unnest(?, ?))")
        .params(
            new SqlArrayValue("bigint", pairs.stream().map(Grant::userId).toArray()),
            new SqlArrayValue("bigint", pairs.stream().map(Grant::assetId).toArray()))
        .query((rs, row) -> new Grant(rs.getLong(2), rs.getLong(1)))
        .set();
  }

  @Override
  public Set<Long> currentGrants(Long userId, Set<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    return jdbc.sql(GRANTS + " and s.user_id = ? and a.id = any(?)")
        .params(userId, new SqlArrayValue("bigint", ids.toArray()))
        .query((rs, row) -> rs.getLong(1))
        .set();
  }

  @Override
  public List<Long> borrowedIds(Long userId) {
    return jdbc.sql(GRANTS + " and s.user_id = ? order by a.id")
        .param(userId)
        .query((rs, row) -> rs.getLong(1))
        .list();
  }

  @Override
  public boolean lockGrant(Long userId, Long id) {
    return jdbc.sql(GRANTS + " and s.user_id = ? and a.id = ? for share of s")
        .params(userId, id)
        .query((rs, row) -> rs.getLong(1))
        .optional()
        .isPresent();
  }

  Long shareOwner(Long userId, Long id) {
    return jdbc.sql("select owner_user_id from agent where id = ? and owner_user_id <> ?")
        .params(id, userId)
        .query(Long.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("share"));
  }

  void updateCli(Long userId, Long id, List<String> permissions) {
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
  }

  List<String> effectiveCli(Long userId, Long id, boolean requireShell) {
    return jdbc.sql(
            """
        select p.permission from agent a
        join user_account o on o.id = a.owner_user_id and o.disabled_at is null
        join user_account u on u.id = :user and u.disabled_at is null
        left join agent_share s on s.agent_id = a.id and s.user_id = u.id
        cross join lateral unnest(a.cli_permissions) with ordinality p(permission,position)
        where a.id = :id and a.deleted_at is null
          and (a.owner_user_id = u.id or p.permission = any(s.cli_permissions))
          and (not :requireShell or a.driver = 'local'
               or (a.driver = 'builtin' and 'shell' = any(a.tools)))
        order by p.position
        """)
        .param("requireShell", requireShell)
        .param("id", id)
        .param("user", userId)
        .query(String.class)
        .list();
  }
}
