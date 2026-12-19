package fun.fengwk.kkstudio.work;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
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
 * <p>时间域：due、lease 签发与有效性一律使用数据库 {@code statement_timestamp()} 截断到毫秒；调用方只提供相对 {@link
 * Duration}。环境路由只影响 claim：{@code required_environment_id} 非空时，要求传入的 {@code nodeInstanceId} 在 {@code
 * environment_connection} 中持有 READY 且未过期的租约。
 */
public final class DurableWorkStore {

  /** 全部 Durable Work 共用的 NOTIFY channel；payload 是 target type。 */
  public static final String CHANNEL = "durable_work";

  private static final String NOW = "date_trunc('milliseconds', statement_timestamp())";

  private static final String COLUMNS =
      "target_id, available_at, wake_version, lease_token, lease_until, required_environment_id";

  private static final RowMapper<DurableWork> WORK_MAPPER =
      (resultSet, rowNumber) ->
          new DurableWork(
              resultSet.getObject("target_id", UUID.class),
              new WorkState(
                  instant(resultSet.getTimestamp("available_at")),
                  resultSet.getLong("wake_version"),
                  resultSet.getObject("lease_token", UUID.class),
                  instant(resultSet.getTimestamp("lease_until")),
                  resultSet.getObject("required_environment_id", UUID.class)));

  private static final RowMapper<Row> ROW_MAPPER =
      (resultSet, rowNumber) ->
          new Row(
              new DurableWork(
                  resultSet.getObject("target_id", UUID.class),
                  new WorkState(
                      instant(resultSet.getTimestamp("available_at")),
                      resultSet.getLong("wake_version"),
                      resultSet.getObject("lease_token", UUID.class),
                      instant(resultSet.getTimestamp("lease_until")),
                      resultSet.getObject("required_environment_id", UUID.class))),
              instant(resultSet.getTimestamp("database_now")));

  private static final String SELECT_WORK =
      "select " + COLUMNS + " from durable_work where target_type = ? and target_id = ?";

  private static final String SELECT_ROW_FOR_UPDATE =
      "select "
          + COLUMNS
          + ", "
          + NOW
          + " as database_now from durable_work"
          + " where target_type = ? and target_id = ? for update";

  private static final String SELECT_OWNED_ROW_FOR_UPDATE =
      "select "
          + COLUMNS
          + ", "
          + NOW
          + " as database_now from durable_work"
          + " where target_type = ? and target_id = ? and lease_token = ?"
          + " and lease_until > statement_timestamp() for update";

  private static final String INSERT_WORK =
      "insert into durable_work (target_type, target_id, available_at, wake_version,"
          + " lease_token, lease_until, required_environment_id)"
          + " values (?, ?, ?, ?, null, null, ?)"
          + " on conflict (target_type, target_id) do nothing"
          + " returning "
          + COLUMNS;

  private static final String UPDATE_WORK =
      "update durable_work set available_at = ?, wake_version = ?, lease_token = ?,"
          + " lease_until = ? where target_type = ? and target_id = ?";

  private static final String DELETE_WORK =
      "delete from durable_work where target_type = ? and target_id = ?";

  /**
   * claim 候选：目标类型、到期、无有效租约；环境亲和性通过 EXISTS 要求当前节点持有 READY 路由租约。
   *
   * <p>{@code FOR UPDATE SKIP LOCKED} 与行锁、应用层 lease token 围栏分属不同层次，互不替代。{@code cast(? as uuid)}
   * 在无路由 节点时绑定 null，因此带环境亲和性的行不会被任何无节点 claim 领取。
   */
  private static final String CLAIM_NEXT =
      """
      with candidate as (
          select target_id, available_at, wake_version, lease_token, lease_until,
                 required_environment_id, date_trunc('milliseconds', statement_timestamp()) as database_now
          from durable_work
          where target_type = ?
            and available_at <= statement_timestamp()
            and (lease_until is null or lease_until <= statement_timestamp())
            and (
                required_environment_id is null
                or exists (
                    select 1
                    from environment_connection ec
                    where ec.environment_id = durable_work.required_environment_id
                      and ec.owner_node_id = cast(? as uuid)
                      and ec.status = 'READY'
                      and ec.lease_until > statement_timestamp()
                      and exists (
                          select 1 from environment e join studio_user u on u.id = e.owner_user_id
                          where e.id = ec.environment_id and e.deleted_at is null
                            and u.disabled_at is null
                            and u.reenabled_at is not distinct from ec.owner_reenabled_at
                      )
                )
            )
          order by available_at, target_id
          for update skip locked
          limit 1
      )
      select target_id, available_at, wake_version, lease_token, lease_until,
             required_environment_id, database_now
      from candidate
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
  public DurableWork requestAt(UUID targetId, Instant dueAt) {
    Instant due = MillisecondTime.requireMillisecondPrecision(dueAt, "dueAt");
    return request(targetId, () -> due, null);
  }

  /** 请求一次立即 wake：新行 wakeVersion=1；已有行递增 wakeVersion、due 取更早值并保留当前租约。 */
  public DurableWork request(UUID targetId) {
    return request(targetId, Duration.ZERO, null);
  }

  /** 请求一次可延迟的 wake。新行 due 为数据库此刻加 {@code delay}；已有行递增 wakeVersion，due 取更早值并保留当前租约。 */
  public DurableWork request(UUID targetId, Duration delay) {
    return request(targetId, delay, null);
  }

  /** 请求一次立即 wake，并可选携带环境亲和性；已冻结的亲和性只允许传 null（不改变）或相同值。 */
  public DurableWork request(UUID targetId, UUID requiredEnvironmentId) {
    return request(targetId, Duration.ZERO, requiredEnvironmentId);
  }

  /**
   * 请求一次可延迟的 wake，并可选携带环境亲和性。
   *
   * <p>插入使用 {@code on conflict do nothing}，冲突后的更新在行锁下由 {@link WorkState#request} 计算，避免在 SQL 中复制跃迁。
   * {@code delay} 只作用于本次请求的 due，不改变已有更早的 due。
   */
  public DurableWork request(UUID targetId, Duration delay, UUID requiredEnvironmentId) {
    Duration delayValue =
        MillisecondTime.requireNonNegativeWholeMillisecondDuration(delay, "delay");
    return request(targetId, () -> databaseNow().plus(delayValue), requiredEnvironmentId);
  }

  private DurableWork request(
      UUID targetId, Supplier<Instant> resolveDue, UUID requiredEnvironmentId) {
    Objects.requireNonNull(targetId, "targetId");
    return jdbc.inTransaction(
        () -> {
          while (true) {
            Instant due = resolveDue.get();
            WorkState initial = WorkState.initial(due, requiredEnvironmentId);
            Optional<DurableWork> inserted =
                jdbc.queryOne(
                    INSERT_WORK,
                    WORK_MAPPER,
                    targetType,
                    targetId,
                    Timestamp.from(initial.availableAt()),
                    initial.wakeVersion(),
                    requiredEnvironmentId);
            if (inserted.isPresent()) {
              notifyIfClaimable(targetId);
              return inserted.get();
            }
            Optional<Row> existing =
                jdbc.queryOne(SELECT_ROW_FOR_UPDATE, ROW_MAPPER, targetType, targetId);
            if (existing.isEmpty()) {
              // 竞争事务在 insert 冲突与 select 之间删除了行：按新建重试。
              continue;
            }
            WorkState requested = existing.get().work().state().request(due, requiredEnvironmentId);
            update(targetId, requested);
            notifyIfClaimable(targetId);
            return new DurableWork(targetId, requested);
          }
        });
  }

  public Optional<DurableWork> find(UUID targetId) {
    return jdbc.queryOne(
        SELECT_WORK, WORK_MAPPER, targetType, Objects.requireNonNull(targetId, "targetId"));
  }

  /** 锁定 Work 行；要求调用方已有活动事务，锁保持到事务结束。 */
  public Optional<DurableWork> lock(UUID targetId) {
    requireActiveTransaction();
    return jdbc.queryOne(
        SELECT_ROW_FOR_UPDATE,
        (resultSet, rowNumber) -> ROW_MAPPER.mapRow(resultSet, rowNumber).work(),
        targetType,
        Objects.requireNonNull(targetId, "targetId"));
  }

  /** 在已有事务中锁定仍由 {@code claim} 持有且租约有效的 Work 行；失权返回空且不产生锁。 */
  public Optional<DurableWork> lockClaimed(WorkClaim claim) {
    Objects.requireNonNull(claim, "claim");
    requireActiveTransaction();
    return jdbc.queryOne(
        SELECT_OWNED_ROW_FOR_UPDATE,
        (resultSet, rowNumber) -> ROW_MAPPER.mapRow(resultSet, rowNumber).work(),
        targetType,
        claim.targetId(),
        claim.leaseToken());
  }

  /** 领取下一条到期且无有效租约的 Work（无节点路由围栏）。 */
  public Optional<WorkClaim> claimNext(UUID leaseToken, Duration leaseDuration) {
    return claimNext(leaseToken, leaseDuration, null);
  }

  /** 领取下一条到期且无有效租约的 Work；带环境亲和性的行只由 {@code nodeInstanceId} 持有 READY 路由租约时可见。 */
  public Optional<WorkClaim> claimNext(
      UUID leaseToken, Duration leaseDuration, UUID nodeInstanceId) {
    UUID token = WorkState.requireLeaseToken(leaseToken);
    Duration lease =
        MillisecondTime.requireWholeMillisecondDuration(leaseDuration, "leaseDuration");
    return jdbc.inTransaction(
        () -> {
          Optional<Row> candidate =
              jdbc.queryOne(CLAIM_NEXT, ROW_MAPPER, targetType, nodeInstanceId);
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
                  claimed.requiredEnvironmentId()));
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
          Instant now = databaseNow();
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

  /** 按精确绝对时间归还 claim；租约所有权在锁行后用新数据库时间复验。 */
  public void rescheduleAt(WorkClaim claim, Instant dueAt) {
    Objects.requireNonNull(claim, "claim");
    Instant due = MillisecondTime.requireMillisecondPrecision(dueAt, "dueAt");
    jdbc.inTransaction(
        () -> {
          Row row = lockRow(claim.targetId());
          Instant now = databaseNow();
          WorkState next =
              row.work()
                  .state()
                  .reschedule(claim.leaseToken(), claim.claimedWakeVersion(), now, due);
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
              Optional<Row> candidate =
                  jdbc.queryOne(SELECT_ROW_FOR_UPDATE, ROW_MAPPER, targetType, claim.targetId());
              if (candidate.isEmpty()) {
                return false;
              }
              Row row = candidate.get();
              WorkState state = row.work().state();
              if (state.leaseToken() == null
                  || !state.leaseToken().equals(claim.leaseToken())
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
              Optional<Row> candidate =
                  jdbc.queryOne(SELECT_ROW_FOR_UPDATE, ROW_MAPPER, targetType, claim.targetId());
              if (candidate.isEmpty()) {
                return false;
              }
              Row row = candidate.get();
              Instant now = databaseNow();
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
          WorkState state = lockRow(claim.targetId()).work().state();
          Instant now = databaseNow();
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
  public boolean delete(UUID targetId) {
    return jdbc.update(DELETE_WORK, targetType, Objects.requireNonNull(targetId, "targetId")) == 1;
  }

  private Row lockRow(UUID targetId) {
    return jdbc.queryOne(SELECT_ROW_FOR_UPDATE, ROW_MAPPER, targetType, targetId)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "work does not exist for target " + targetId + " (lost ownership)"));
  }

  private Instant databaseNow() {
    return jdbc.queryOne(
            "select " + NOW + " as database_now",
            (resultSet, rowNumber) -> instant(resultSet.getTimestamp("database_now")))
        .orElseThrow(() -> new IllegalStateException("statement_timestamp returned no row"));
  }

  private void update(UUID targetId, WorkState state) {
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
  private void notifyIfClaimable(UUID targetId) {
    Optional<String> claimableType =
        jdbc.queryOne(
            "select target_type from durable_work"
                + " where target_type = ? and target_id = ?"
                + " and available_at <= clock_timestamp()",
            (resultSet, rowNumber) -> resultSet.getString("target_type"),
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
