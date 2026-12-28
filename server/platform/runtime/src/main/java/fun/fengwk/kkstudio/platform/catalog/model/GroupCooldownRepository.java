package fun.fengwk.kkstudio.platform.catalog.model;

import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** PostgreSQL group cooldowns keyed by owner-scoped group and member model identities. */
public final class GroupCooldownRepository {

  public boolean isCooling(
      UUID ownerUserId,
      Sql sql,
      UUID groupModelId,
      long groupVersion,
      UUID memberModelId,
      String memberVariant) {
    sql.checkOpen();
    return sql.queryOne(
            """
            select exists (
                select 1 from model_group_cooldown c
                join model g on g.id = c.group_model_id and g.owner_user_id = ? and g.kind = 'GROUP'
                join model m on m.id = c.member_model_id and m.owner_user_id = ? and m.kind = 'MODEL'
                where c.group_model_id = ? and c.member_model_id = ?
                  and c.variant = ? and c.group_version = ?
                  and g.version = ? and c.cooldown_until > ?
            )
            """,
            (rs, rowNumber) -> rs.getBoolean(1),
            ownerUserId,
            ownerUserId,
            groupModelId,
            memberModelId,
            memberVariant,
            groupVersion,
            groupVersion,
            Timestamp.from(sql.now()))
        .orElse(false);
  }

  public Optional<Guard> lock(
      UUID ownerUserId,
      Sql sql,
      UUID groupModelId,
      long groupVersion,
      UUID memberModelId,
      String memberVariant) {
    sql.checkOpen();
    Long currentVersion =
        sql.queryOne(
                "select version from model where owner_user_id = ? and id = ? and kind = 'GROUP' for share",
                (rs, rowNumber) -> rs.getLong(1),
                ownerUserId,
                groupModelId)
            .orElse(null);
    if (currentVersion == null || currentVersion.longValue() != groupVersion) {
      return Optional.empty();
    }
    boolean memberExists =
        sql.queryOne(
                "select 1 from model_group_member gm"
                    + " join model m on m.id = gm.member_model_id and m.owner_user_id = ? and m.kind = 'MODEL'"
                    + " where gm.group_model_id = ? and gm.owner_user_id = ?"
                    + " and gm.member_model_id = ? and gm.variant = ? for key share of gm",
                (rs, rowNumber) -> true,
                ownerUserId,
                groupModelId,
                ownerUserId,
                memberModelId,
                memberVariant)
            .orElse(false);
    if (!memberExists) {
      throw new IllegalStateException("current model group version has no matching member");
    }
    return Optional.of(
        cooldownUntil -> {
          sql.checkOpen();
          sql.update(
              """
              insert into model_group_cooldown (
                  group_model_id, member_model_id, variant, group_version, cooldown_until
              ) values (?, ?, ?, ?, ?)
              on conflict (group_model_id, member_model_id, variant) do update
              set cooldown_until = case
                      when model_group_cooldown.group_version = excluded.group_version
                          then greatest(model_group_cooldown.cooldown_until, excluded.cooldown_until)
                      else excluded.cooldown_until
                  end,
                  group_version = excluded.group_version, updated_at = current_timestamp
              """,
              groupModelId,
              memberModelId,
              memberVariant,
              groupVersion,
              Timestamp.from(cooldownUntil));
        });
  }

  public interface Guard {
    void freeze(Instant cooldownUntil);
  }

  /**
   * Narrow SQL boundary supplied by the transaction adapter; database errors remain
   * transaction-poisoning.
   */
  public interface Sql {
    void checkOpen();

    Instant now();

    <T> Optional<T> queryOne(String statement, RowMapper<T> mapper, Object... arguments);

    int update(String statement, Object... arguments);
  }
}
