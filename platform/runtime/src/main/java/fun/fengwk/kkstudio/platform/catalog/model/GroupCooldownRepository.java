package fun.fengwk.kkstudio.platform.catalog.model;

import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/** PostgreSQL group cooldowns keyed by stable owner-scoped model identities. */
public final class GroupCooldownRepository {

  public boolean isCooling(
      UUID ownerUserId,
      HarnessStore.Transaction transaction,
      UUID groupModelId,
      long groupVersion,
      UUID memberModelId,
      String memberVariant) {
    PostgresqlHarnessTransaction tx = requireTransaction(transaction);
    return tx.queryOne(
            """
            select exists (
                select 1 from model_group_cooldown c
                join model g on g.id = c.group_model_id and g.owner_user_id = ?
                where c.group_model_id = ? and c.member_model_id = ?
                  and c.variant = ? and c.group_version = ?
                  and g.version = ? and c.cooldown_until > ?
            )
            """,
            (rs, rowNumber) -> rs.getBoolean(1),
            ownerUserId,
            groupModelId,
            memberModelId,
            memberVariant,
            groupVersion,
            groupVersion,
            Timestamp.from(tx.now()))
        .orElse(false);
  }

  public void freeze(
      UUID ownerUserId,
      HarnessStore.Transaction transaction,
      UUID groupModelId,
      long groupVersion,
      UUID memberModelId,
      String memberVariant,
      Instant cooldownUntil) {
    PostgresqlHarnessTransaction tx = requireTransaction(transaction);
    Instant now = tx.now();
    Long currentVersion =
        tx.queryOne(
                "select version from model where owner_user_id = ? and id = ? and kind = 'GROUP' for share",
                (rs, rowNumber) -> rs.getLong(1),
                ownerUserId,
                groupModelId)
            .orElse(null);
    if (currentVersion == null || currentVersion.longValue() != groupVersion) {
      return;
    }
    tx.updateJdbc(
        """
        insert into model_group_cooldown (
            group_model_id, member_model_id, variant, group_version, cooldown_until,
            created_at, updated_at
        ) values (?, ?, ?, ?, ?, ?, ?)
        on conflict (group_model_id, member_model_id, variant) do update
        set cooldown_until = case
                when model_group_cooldown.group_version = excluded.group_version
                    then greatest(model_group_cooldown.cooldown_until, excluded.cooldown_until)
                else excluded.cooldown_until
            end,
            group_version = excluded.group_version, updated_at = excluded.updated_at
        """,
        groupModelId,
        memberModelId,
        memberVariant,
        groupVersion,
        Timestamp.from(cooldownUntil),
        Timestamp.from(now),
        Timestamp.from(now));
  }

  private static PostgresqlHarnessTransaction requireTransaction(HarnessStore.Transaction tx) {
    if (!(tx instanceof PostgresqlHarnessTransaction transaction)) {
      throw new IllegalArgumentException("cooldown requires a PostgreSQL Harness transaction");
    }
    transaction.checkOpen();
    return transaction;
  }
}
