package fun.fengwk.kkstudio.platform.environment;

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
public class EnvironmentShareRepository implements DirectShareRepository {
  private static final String GRANTS =
      """
      select a.id, s.user_id from environment a join environment_share s on s.environment_id = a.id
      join user_account o on o.id = a.owner_user_id and o.disabled_at is null
      join user_account u on u.id = s.user_id and u.disabled_at is null
      where a.deleted_at is null
      """;
  private final JdbcClient jdbc;

  @Override
  public Long lockAsset(Long id) {
    return jdbc.sql(
            "select owner_user_id from environment where id = ? and deleted_at is null for update")
        .param(id)
        .query(Long.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("environment"));
  }

  @Override
  public List<ShareRecipientDTO> list(Long id) {
    return jdbc.sql(
            """
        select u.id, u.username, u.disabled_at is not null as disabled
        from environment_share s join user_account u on u.id = s.user_id
        where s.environment_id = ? order by u.username, u.id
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
    return jdbc.sql("select user_id from environment_share where environment_id = ?")
        .param(id)
        .query(Long.class)
        .list();
  }

  @Override
  public List<Long> removeAll(Long id) {
    return jdbc.sql("delete from environment_share where environment_id = ? returning user_id")
        .param(id)
        .query(Long.class)
        .list();
  }

  @Override
  public boolean insert(Long id, Long userId) {
    return jdbc.sql(
                "insert into environment_share (environment_id,user_id) values (?,?) on conflict do nothing")
            .params(id, userId)
            .update()
        == 1;
  }

  @Override
  public boolean remove(Long id, Long userId) {
    return jdbc.sql("delete from environment_share where environment_id = ? and user_id = ?")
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
}
