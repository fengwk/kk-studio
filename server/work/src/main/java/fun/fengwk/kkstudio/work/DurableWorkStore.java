package fun.fengwk.kkstudio.work;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.common.work.WorkState;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * {@code durable_work} 的唯一 SQL 实现。
 *
 * <p>每个实例绑定一种 target type。所有跃迁先由 {@link WorkState} 计算，本类只负责在调用方物理事务中读取/锁定行、写回下一状态并发送 {@code
 * durable_work} 提示。没有外层事务时 {@link DurableWorkJdbc#inTransaction} 开启短事务；绝不使用 {@code
 * REQUIRES_NEW}，也绝不吞掉底层 JDBC 异常。
 *
 * <p>相对期限、租约签发与有效性判断以数据库 {@code statement_timestamp()} 截断到毫秒为准。调用方提供毫秒精度的相对 {@link Duration} 或绝对到期点
 * {@link Instant}。持有者操作用锁行之后的独立语句读取数据库时间，并用同一时间计算新的相对期限。路由只影响 claim：{@code route_key} 是不透明数字
 * 路由键，非空时要求事务内提供的可服务路由键集合包含该值；其业务含义完全由平台适配器决定。
 */
public final class DurableWorkStore {

  /** 全部 Durable Work 共用的 NOTIFY channel；payload 是 target type。 */
  public static final String CHANNEL = "durable_work";

  private static final String NOW = "date_trunc('milliseconds', statement_timestamp())";

  private static final String COLUMNS =
      "target_id, available_at, wake_version, lease_token, lease_until, route_key";

  private static final RowMapper<DurableWork> WORK_MAPPER =
      (resultSet, rowNumber) ->
          new DurableWork(
              resultSet.getObject("target_id", Long.class),
              new WorkState(
                  instant(resultSet.getTimestamp("available_at")),
                  resultSet.getLong("wake_version"),
                  resultSet.getObject("lease_token", UUID.class),
                  instant(resultSet.getTimestamp("lease_until")),
                  resultSet.getObject("route_key", Long.class)));

  private static final RowMapper<Row> ROW_MAPPER =
      (resultSet, rowNumber) ->
          new Row(
              WORK_MAPPER.mapRow(resultSet, rowNumber),
              instant(resultSet.getTimestamp("database_now")));

  private static final String SELECT_WORK =
      "select " + COLUMNS + " from durable_work where target_kind = ? and target_id = ?";

  private static final String SELECT_ROW_FOR_UPDATE = SELECT_WORK + " for update";

  private static final String SELECT_OWNED_ROW_FOR_UPDATE =
      SELECT_WORK + " and lease_token = ? for update";

  private static final String INSERT_WORK =
      "insert into durable_work (target_kind, target_id, available_at, wake_version,"
          + " lease_token, lease_until, route_key)"
          + " values (?, ?, ?, ?, null, null, ?)"
          + " on conflict (target_kind, target_id) do nothing"
          + " returning "
          + COLUMNS;

  private static final String UPDATE_WORK =
      "update durable_work set updated_at = current_timestamp, available_at = ?, wake_version = ?, lease_token = ?,"
          + " lease_until = ? where target_kind = ? and target_id = ?";

  private static final String DELETE_WORK =
      "delete from durable_work where target_kind = ? and target_id = ?";

  /**
   * claim 候选：目标类型、到期、无有效租约；路由过滤只比较可服务路由键集合。
   *
   * <p>无路由键及各可服务路由键分别按索引取首条，只对全局最早者尝试加锁。遇锁或行已变化时，在同一语句快照内从该排序键之后继续，避免锁住其他队首或遗漏同一路由后续行。
   */
  private static final String CLAIM_NEXT =
      """
      with recursive due as not materialized (
          select target_kind, target_id, available_at, route_key
          from durable_work
          where target_kind = ? and available_at <= statement_timestamp()
            and (lease_until is null or lease_until <= statement_timestamp())
      ), attempts(last_due, last_id, locked) as (
          select '-infinity'::timestamptz, 0::bigint, null::durable_work
          union all
          select head.available_at, head.target_id, taken.work
          from attempts a
          cross join lateral (
              (select * from due
               where route_key is null
                 and (available_at, target_id) > (a.last_due, a.last_id)
               order by available_at, target_id limit 1)
              union all
              select routed.* from unnest(cast(? as bigint[])) route(key)
              cross join lateral (
                  select * from due
                  where route_key = route.key
                    and (available_at, target_id) > (a.last_due, a.last_id)
                  order by available_at, target_id limit 1
              ) routed
              order by available_at, target_id limit 1
          ) head
          left join lateral (
              select w as work from durable_work w
              where w.target_kind = head.target_kind and w.target_id = head.target_id
                and w.available_at = head.available_at
                and w.route_key is not distinct from head.route_key
                and (w.lease_until is null or w.lease_until <= statement_timestamp())
              for update skip locked
          ) taken on true
          where (a.locked).target_id is null
      )
      select (locked).*, date_trunc('milliseconds', statement_timestamp()) as database_now
      from attempts where (locked).target_id is not null
      """;

  private final String targetType;
  private final DurableWorkJdbc jdbc;
  private final BiConsumer<String, String> publication;

  /** 生产构造：JDBC 写入加入调用方事务，通知由共享总线按事务提交发布。 */
  public DurableWorkStore(
      String targetType,
      JdbcClient jdbc,
      PlatformTransactionManager transactionManager,
      NotificationBus notificationBus) {
    this(
        targetType,
        new JdbcDurableWorkJdbc(jdbc, transactionManager),
        Objects.requireNonNull(notificationBus, "notificationBus")::publish);
  }

  /** Harness 等自有事务核心的构造：SQL 与事务状态由调用方提供的钩子承载。 */
  public DurableWorkStore(
      String targetType, DurableWorkJdbc jdbc, BiConsumer<String, String> publication) {
    if (targetType == null || !targetType.matches("[A-Z][A-Z0-9_]{0,15}")) {
      throw new IllegalArgumentException("targetType must match [A-Z][A-Z0-9_]{0,15}");
    }
    this.targetType = targetType;
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.publication = Objects.requireNonNull(publication, "publication");
  }

  /** 请求绝对时点的 wake；已有行保留较早的 due。 */
  public DurableWork requestAt(Long targetId, Instant dueAt) {
    Instant due = MillisecondTime.requireMillisecondPrecision(dueAt, "dueAt");
    return request(targetId, () -> due, null);
  }

  /** 请求一次立即 wake：新行 wakeVersion=1；已有行递增 wakeVersion、due 取更早值并保留当前租约。 */
  public DurableWork request(Long targetId) {
    return request(targetId, Duration.ZERO, null);
  }

  /** 请求一次立即 wake，并可选携带不透明路由键；已冻结的路由键只允许传 null（不改变）或相同值。 */
  public DurableWork request(Long targetId, Long routeKey) {
    return request(targetId, Duration.ZERO, routeKey);
  }

  /**
   * 请求一次可延迟的 wake，并可选携带不透明路由键。
   *
   * <p>插入使用 {@code on conflict do nothing}，冲突后的更新在行锁下由 {@link WorkState#request} 计算，避免在 SQL 中复制跃迁。
   * {@code delay} 只作用于本次请求的 due，不改变已有更早的 due。
   */
  public DurableWork request(Long targetId, Duration delay, Long routeKey) {
    Duration delayValue =
        MillisecondTime.requireNonNegativeWholeMillisecondDuration(delay, "delay");
    return request(targetId, () -> databaseNow().plus(delayValue), routeKey);
  }

  private DurableWork request(Long targetId, Supplier<Instant> resolveDue, Long routeKey) {
    DecimalLongs.requirePositive(targetId, "targetId");
    return jdbc.inTransaction(
        () -> {
          while (true) {
            Instant due = resolveDue.get();
            WorkState initial = WorkState.initial(due, routeKey);
            Optional<DurableWork> inserted =
                jdbc.queryOne(
                    INSERT_WORK,
                    WORK_MAPPER,
                    targetType,
                    targetId,
                    Timestamp.from(initial.availableAt()),
                    initial.wakeVersion(),
                    routeKey);
            if (inserted.isPresent()) {
              notifyIfClaimable(targetId);
              return inserted.get();
            }
            Optional<DurableWork> existing =
                jdbc.queryOne(SELECT_ROW_FOR_UPDATE, WORK_MAPPER, targetType, targetId);
            if (existing.isEmpty()) {
              // 竞争事务在 insert 冲突与 select 之间删除了行：按新建重试。
              continue;
            }
            WorkState requested = existing.get().state().request(due, routeKey);
            update(targetId, requested);
            notifyIfClaimable(targetId);
            return new DurableWork(targetId, requested);
          }
        });
  }

  public Optional<DurableWork> find(Long targetId) {
    return jdbc.queryOne(
        SELECT_WORK, WORK_MAPPER, targetType, DecimalLongs.requirePositive(targetId, "targetId"));
  }

  /** 锁定 Work 行；要求调用方已有活动事务，锁保持到事务结束。 */
  public Optional<DurableWork> lock(Long targetId) {
    requireActiveTransaction();
    return jdbc.queryOne(
        SELECT_ROW_FOR_UPDATE,
        WORK_MAPPER,
        targetType,
        DecimalLongs.requirePositive(targetId, "targetId"));
  }

  /** 在已有事务中锁定令牌匹配的 Work 行，并用锁后读取的数据库时间检查租约。 行不存在、令牌不匹配或租约已到期时返回空；即使拿到锁时租约已到期，行锁也保留到事务结束。 */
  public Optional<DurableWork> lockClaimed(WorkClaim claim) {
    Objects.requireNonNull(claim, "claim");
    return lockClaimed(claim.targetId(), claim.leaseToken(), () -> {});
  }

  /** 同 {@link #lockClaimed(WorkClaim)}；调用方通过 {@code onLocked} 登记已取得的行锁，即使租约到期也登记。 */
  public Optional<DurableWork> lockClaimed(Long targetId, UUID leaseToken, Runnable onLocked) {
    requireActiveTransaction();
    DecimalLongs.requirePositive(targetId, "targetId");
    Objects.requireNonNull(leaseToken, "leaseToken");
    Objects.requireNonNull(onLocked, "onLocked");
    Optional<Row> locked = lockForLeaseCheck(targetId, leaseToken);
    if (locked.isPresent()) {
      onLocked.run();
    }
    return locked.filter(row -> row.work().state().hasActiveLeaseAt(row.now())).map(Row::work);
  }

  /** 领取下一条无路由键、到期且无有效租约的 Work（不做节点路由匹配）。 */
  public Optional<WorkClaim> claimNext(UUID leaseToken, Duration leaseDuration) {
    return claimNext(leaseToken, leaseDuration, () -> new Long[0]);
  }

  /** 领取下一条到期且无有效租约的 Work；带路由键的行只在事务内查询的可服务路由键集合内可见。 */
  public Optional<WorkClaim> claimNext(
      UUID leaseToken, Duration leaseDuration, ServiceableRoutes routes) {
    UUID token = WorkState.requireLeaseToken(leaseToken);
    Duration lease =
        MillisecondTime.requireWholeMillisecondDuration(leaseDuration, "leaseDuration");
    return jdbc.inTransaction(
        () -> {
          Long[] routeKeys = routes.find();
          for (Long routeKey : routeKeys) {
            DecimalLongs.requirePositive(routeKey, "routeKey");
          }
          Optional<Row> candidate =
              jdbc.queryOne(
                  CLAIM_NEXT,
                  ROW_MAPPER,
                  targetType,
                  new SqlArrayValue("bigint", (Object[]) routeKeys));
          if (candidate.isEmpty()) {
            return Optional.empty();
          }
          Row row = candidate.get();
          WorkState claimed = row.work().state().claim(row.now(), token, row.now().plus(lease));
          update(row.work().targetId(), claimed);
          return Optional.of(
              new WorkClaim(
                  row.work().targetId(),
                  claimed.wakeVersion(),
                  claimed.leaseToken(),
                  claimed.leaseUntil(),
                  claimed.routeKey()));
        });
  }

  /**
   * 延长仍由 {@code claim} 持有的租约；已覆盖目标时点返回 false 且不写。行不存在抛 {@link IllegalStateException}，token
   * 不匹配或租约过期抛 {@link IllegalArgumentException}。
   */
  public boolean renew(WorkClaim claim, Duration leaseDuration) {
    Objects.requireNonNull(claim, "claim");
    Duration lease =
        MillisecondTime.requireWholeMillisecondDuration(leaseDuration, "leaseDuration");
    return jdbc.inTransaction(
        () -> {
          Row row = lockRow(claim.targetId());
          WorkState state = row.work().state();
          state.requireActiveLease(claim.leaseToken(), row.now());
          Instant target = row.now().plus(lease);
          if (!target.isAfter(state.leaseUntil())) {
            return false;
          }
          update(claim.targetId(), state.renew(claim.leaseToken(), row.now(), target));
          return true;
        });
  }

  /**
   * 完成 claim：wakeVersion 未变则删除行并返回空；处理期间到达新 wake 则清除租约、保留行并返回新状态。
   *
   * <p>行不存在抛 {@link IllegalStateException}，token 不匹配或租约过期抛 {@link IllegalArgumentException}。
   */
  public Optional<DurableWork> complete(WorkClaim claim) {
    Objects.requireNonNull(claim, "claim");
    return jdbc.inTransaction(
        () -> {
          Row row = lockRow(claim.targetId());
          Instant now = row.now();
          Optional<WorkState> next =
              row.work().state().complete(claim.leaseToken(), claim.claimedWakeVersion(), now);
          if (next.isEmpty()) {
            int deleted = jdbc.update(DELETE_WORK, targetType, claim.targetId());
            if (deleted != 1) {
              throw new IllegalStateException(
                  "work does not exist for target " + claim.targetId() + " (lost ownership)");
            }
            return Optional.empty();
          }
          update(claim.targetId(), next.get());
          notifyIfClaimable(claim.targetId());
          return Optional.of(new DurableWork(claim.targetId(), next.get()));
        });
  }

  /**
   * 归还 claim 并把下一次处理推迟 {@code delay}；处理期间到达的新 wake 保留更早的 due。
   *
   * <p>行不存在抛 {@link IllegalStateException}，token 不匹配或租约过期抛 {@link IllegalArgumentException}。
   */
  public void reschedule(WorkClaim claim, Duration delay) {
    Objects.requireNonNull(claim, "claim");
    Duration delayValue =
        MillisecondTime.requireNonNegativeWholeMillisecondDuration(delay, "delay");
    jdbc.inTransaction(
        () -> {
          Row row = lockRow(claim.targetId());
          WorkState next =
              row.work()
                  .state()
                  .reschedule(
                      claim.leaseToken(),
                      claim.claimedWakeVersion(),
                      row.now(),
                      row.now().plus(delayValue));
          update(claim.targetId(), next);
          notifyIfClaimable(claim.targetId());
          return null;
        });
  }

  /**
   * 释放仍由 {@code claim} 持有的租约，使 Work 立即可被认领。
   *
   * <p>在 claim 仍被持有（token 与未过期租约都匹配）的前提下，让 Work 立即可被认领，不改变 Work 状态，也不增加 wake version；claim
   * 已失效（行不存在、token 不匹配或租约过期）时返回 false。
   */
  public boolean release(WorkClaim claim) {
    Objects.requireNonNull(claim, "claim");
    return Boolean.TRUE.equals(
        jdbc.inTransaction(
            () -> {
              Optional<Row> candidate = lockForLeaseCheck(claim.targetId(), null);
              if (candidate.isEmpty()) {
                return false;
              }
              Row row = candidate.get();
              WorkState state = row.work().state();
              if (!Objects.equals(state.leaseToken(), claim.leaseToken())
                  || !state.hasActiveLeaseAt(row.now())) {
                return false;
              }
              WorkState released = state.release(claim.leaseToken(), row.now());
              update(claim.targetId(), released);
              notifyIfClaimable(claim.targetId());
              return true;
            }));
  }

  /**
   * 归还尚未处理的精确 claim：只释放租约，保留 availableAt 和 wakeVersion。
   *
   * <p>先锁定 Work 行，再读取数据库时间；只有 token、claimed wakeVersion 与未过期租约全部精确匹配时才释放。失权返回 false。
   */
  public boolean releasePreservingDue(WorkClaim claim) {
    Objects.requireNonNull(claim, "claim");
    return Boolean.TRUE.equals(
        jdbc.inTransaction(
            () -> {
              Optional<Row> candidate = lockForLeaseCheck(claim.targetId(), null);
              if (candidate.isEmpty()) {
                return false;
              }
              Row row = candidate.get();
              Instant now = row.now();
              WorkState state = row.work().state();
              if (!Objects.equals(state.leaseToken(), claim.leaseToken())
                  || state.wakeVersion() != claim.claimedWakeVersion()
                  || !state.hasActiveLeaseAt(now)) {
                return false;
              }
              WorkState released =
                  state.releasePreservingDue(claim.leaseToken(), claim.claimedWakeVersion(), now);
              update(claim.targetId(), released);
              notifyIfClaimable(claim.targetId());
              return true;
            }));
  }

  /**
   * Delete or reschedule only the exact claimed wake; lost ownership rolls back the caller's write.
   */
  public void finishUnchangedClaim(WorkClaim claim, @Nullable Instant following) {
    Objects.requireNonNull(claim, "claim");
    jdbc.inTransaction(
        () -> {
          Row row = lockRow(claim.targetId());
          WorkState state = row.work().state();
          Instant now = row.now();
          if (state.wakeVersion() != claim.claimedWakeVersion()) {
            throw new IllegalArgumentException("claimed wakeVersion does not match current");
          }
          state.requireActiveLease(claim.leaseToken(), now);
          if (following == null) {
            if (!delete(claim.targetId())) {
              throw new IllegalStateException("Work disappeared after locking");
            }
          } else {
            Instant due = MillisecondTime.requireMillisecondPrecision(following, "following");
            update(
                claim.targetId(),
                state.reschedule(claim.leaseToken(), claim.claimedWakeVersion(), now, due));
            notifyIfClaimable(claim.targetId());
          }
          return null;
        });
  }

  /** 无条件删除 target 的 mailbox 行；返回是否实际删除。 */
  public boolean delete(Long targetId) {
    return jdbc.update(DELETE_WORK, targetType, DecimalLongs.requirePositive(targetId, "targetId"))
        == 1;
  }

  private Row lockRow(Long targetId) {
    return lockForLeaseCheck(targetId, null)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "work does not exist for target " + targetId + " (lost ownership)"));
  }

  private Optional<Row> lockForLeaseCheck(Long targetId, @Nullable UUID token) {
    Optional<DurableWork> locked =
        token == null
            ? jdbc.queryOne(SELECT_ROW_FOR_UPDATE, WORK_MAPPER, targetType, targetId)
            : jdbc.queryOne(SELECT_OWNED_ROW_FOR_UPDATE, WORK_MAPPER, targetType, targetId, token);
    // statement_timestamp() from the locking SELECT may predate a lock wait.
    return locked.map(work -> new Row(work, databaseNow()));
  }

  private Instant databaseNow() {
    return jdbc.queryOne(
            "select " + NOW + " as database_now",
            (resultSet, rowNumber) -> instant(resultSet.getTimestamp("database_now")))
        .orElseThrow(() -> new IllegalStateException("statement_timestamp returned no row"));
  }

  private void update(Long targetId, WorkState state) {
    int updated =
        jdbc.update(
            UPDATE_WORK,
            Timestamp.from(state.availableAt()),
            state.wakeVersion(),
            state.leaseToken(),
            timestamp(state.leaseUntil()),
            targetType,
            targetId);
    if (updated != 1) {
      throw new IllegalStateException(
          "work does not exist for target " + targetId + " (lost ownership)");
    }
  }

  /** due 已到时发送提示；新 wake 即使到达有效租约期间也必须可见，未来 due 留给轮询。 */
  private void notifyIfClaimable(Long targetId) {
    Optional<String> claimableType =
        jdbc.queryOne(
            "select target_kind from durable_work"
                + " where target_kind = ? and target_id = ?"
                + " and available_at <= clock_timestamp()",
            (resultSet, rowNumber) -> resultSet.getString("target_kind"),
            targetType,
            targetId);
    claimableType.ifPresent(type -> publication.accept(CHANNEL, type));
  }

  private void requireActiveTransaction() {
    if (!jdbc.transactionActive()) {
      throw new IllegalStateException("work row locking requires an active transaction");
    }
  }

  private static Instant instant(Timestamp value) {
    return value == null ? null : value.toInstant();
  }

  private static Timestamp timestamp(Instant value) {
    return value == null ? null : Timestamp.from(value);
  }

  private record Row(DurableWork work, Instant now) {}
}
