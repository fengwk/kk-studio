package fun.fengwk.kkstudio.platform.storage.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

/**
 * {@code storage_object_cleanup} 的 JdbcClient 仓库：带硬写入截止（{@code retirable_at}）的对象清理墓碑。
 *
 * <p>插入与重复入队以 key 为主键原子 upsert（{@code on conflict (key) do update}）：{@code retirable_at} 取 {@code
 * greatest(existing, incoming)}，{@code next_attempt_at} 取 {@code least(existing,
 * statement_timestamp())}，必须与「移除该对象最后一个数据库事实」的变更在同一事务内提交。
 *
 * <p>清扫按数据库时间 {@code statement_timestamp()} 原子认领到期批次：若认领时刻仍早于 {@code retirable_at}，把下次扫描安排在 {@code
 * least(now + interval, greatest(retirable_at, now + retryDelay))} 并保留墓碑；若认领时刻已达到或超过 {@code
 * retirable_at}，调用方在事务外完成一次确认性 S3 DELETE 后按 {@code retirable_at <= claimedRetireAfter} 的 CAS
 * 条件删除墓碑行，避免并发重新入队推迟截止时误删。
 */
@Repository
public class StorageObjectCleanupRepository {

  private static final String UPSERT_AT_INSTANT_SQL =
      """
      insert into storage_object_cleanup (key, next_attempt_at, retirable_at)
      values (
          :key,
          date_trunc('milliseconds', statement_timestamp()),
          :retireAfter
      )
      on conflict (key) do update
      set updated_at = current_timestamp,
          retirable_at = greatest(storage_object_cleanup.retirable_at, excluded.retirable_at),
          next_attempt_at = least(storage_object_cleanup.next_attempt_at, excluded.next_attempt_at)
      """;

  private static final String UPSERT_AFTER_DELAY_SQL =
      """
      insert into storage_object_cleanup (key, next_attempt_at, retirable_at)
      values (
          :key,
          date_trunc('milliseconds', statement_timestamp()),
          date_trunc('milliseconds', statement_timestamp())
              + (:retireAfterDelayMillis::double precision * interval '1 millisecond')
      )
      on conflict (key) do update
      set updated_at = current_timestamp,
          retirable_at = greatest(storage_object_cleanup.retirable_at, excluded.retirable_at),
          next_attempt_at = least(storage_object_cleanup.next_attempt_at, excluded.next_attempt_at)
      """;

  private static final String CLAIM_DUE_SQL =
      """
      with due as (
          select key
          from storage_object_cleanup
          where next_attempt_at <= date_trunc('milliseconds', statement_timestamp())
          order by next_attempt_at, key
          limit :limit
          for update skip locked
      )
      update storage_object_cleanup c
      set updated_at = current_timestamp,
          next_attempt_at = case
          when c.retirable_at <= date_trunc('milliseconds', statement_timestamp()) then
              date_trunc('milliseconds', statement_timestamp())
                  + (:intervalMillis::double precision * interval '1 millisecond')
          else
              least(
                  date_trunc('milliseconds', statement_timestamp())
                      + (:intervalMillis::double precision * interval '1 millisecond'),
                  greatest(
                      c.retirable_at,
                      date_trunc('milliseconds', statement_timestamp())
                          + (:retryDelayMillis::double precision * interval '1 millisecond')))
      end
      from due
      where c.key = due.key
      returning c.key,
                c.retirable_at,
                (c.retirable_at <= date_trunc('milliseconds', statement_timestamp()))
                    as retire_eligible
      """;

  private final JdbcClient jdbcClient;

  public StorageObjectCleanupRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  /**
   * 幂等登记或延长对象清理墓碑（绝对 UTC 退休边界，用于已签发预签名 PUT 等携带固定绝对过期时刻的对象）。 重复入队时 {@code retirable_at} 单调取大，并推进
   * {@code next_attempt_at} 到不晚于当前数据库时刻。
   */
  public void upsert(String key, Instant retireAfter) {
    Objects.requireNonNull(retireAfter, "retireAfter");
    jdbcClient
        .sql(UPSERT_AT_INSTANT_SQL)
        .param("key", key)
        .param("retireAfter", PostgresJdbcTypes.toOffsetDateTime(ceilToMillis(retireAfter)))
        .update();
  }

  /**
   * 幂等登记或延长对象清理墓碑（按数据库当前时间加非负毫秒延后换算 {@code retirable_at}，用于服务端硬超时写入路径）。 重复入队时 {@code retirable_at}
   * 单调取大，并推进 {@code next_attempt_at} 到不晚于当前数据库时刻。
   */
  public void upsertAfterDelay(String key, long retireAfterDelayMillis) {
    if (retireAfterDelayMillis < 0L) {
      throw new IllegalArgumentException("retireAfterDelayMillis must not be negative");
    }
    jdbcClient
        .sql(UPSERT_AFTER_DELAY_SQL)
        .param("key", key)
        .param("retireAfterDelayMillis", retireAfterDelayMillis)
        .update();
  }

  /**
   * 原子认领到期批次：按数据库当前时间选出至多 {@code limit} 条到期记录（{@code for update skip locked} 与其他节点互斥）， 提前推进 {@code
   * next_attempt_at}，并返回每条记录的 {@code retirable_at} 及在本次 S3 DELETE 发起之前是否已到达退休时刻。
   */
  public List<ClaimedCleanup> claimDue(int limit, long intervalMillis, long retryDelayMillis) {
    return jdbcClient
        .sql(CLAIM_DUE_SQL)
        .param("limit", limit)
        .param("intervalMillis", intervalMillis)
        .param("retryDelayMillis", retryDelayMillis)
        .query(
            (rs, rowNum) ->
                new ClaimedCleanup(
                    rs.getString("key"),
                    PostgresJdbcTypes.toInstant(rs.getObject("retirable_at", OffsetDateTime.class)),
                    rs.getBoolean("retire_eligible")))
        .list();
  }

  /**
   * 确认性 S3 DELETE 在 {@code retirable_at} 之后成功后，条件删除墓碑行。 仅当当前行的 {@code retirable_at <=
   * claimedRetireAfter} 时删除；并发重新入队拉长 {@code retirable_at} 时保留行并返回 {@code false}。
   */
  public boolean retireIfUnchanged(String key, Instant claimedRetireAfter) {
    Objects.requireNonNull(claimedRetireAfter, "claimedRetireAfter");
    return jdbcClient
            .sql(
                """
                delete from storage_object_cleanup
                where key = :key
                  and retirable_at <= :claimedRetireAfter
                """)
            .param("key", key)
            .param(
                "claimedRetireAfter",
                PostgresJdbcTypes.toOffsetDateTime(ceilToMillis(claimedRetireAfter)))
            .update()
        == 1;
  }

  /** 认领后的对象删除失败：保留墓碑行，并把 {@code next_attempt_at} 改到「数据库当前时间 + {@code delayMillis} 毫秒」。 */
  public boolean reschedule(String key, long delayMillis) {
    return jdbcClient
            .sql(
                """
                update storage_object_cleanup
                set updated_at = current_timestamp,
                    next_attempt_at = date_trunc('milliseconds', statement_timestamp())
                    + (:delayMillis::double precision * interval '1 millisecond')
                where key = :key
                """)
            .param("key", key)
            .param("delayMillis", delayMillis)
            .update()
        == 1;
  }

  /** 向上取整到毫秒边界，匹配 {@code timestamptz(3)} 且绝不把退休时刻提前。 */
  private static Instant ceilToMillis(Instant value) {
    int subMilliNanos = value.getNano() % 1_000_000;
    if (subMilliNanos == 0) {
      return value;
    }
    return value.truncatedTo(ChronoUnit.MILLIS).plusMillis(1L);
  }

  /** 一次到期认领返回的墓碑快照：{@code retireEligible} 在数据库侧早于对象删除求值。 */
  public record ClaimedCleanup(String key, Instant retireAfter, boolean retireEligible) {}
}
