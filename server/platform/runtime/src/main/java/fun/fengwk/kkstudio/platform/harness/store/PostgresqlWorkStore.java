package fun.fengwk.kkstudio.platform.harness.store;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentWorkRoutes;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;
import fun.fengwk.kkstudio.work.DurableWork;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.ServiceableRoutes;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Harness 的 Work 视图：锁阶梯、目标存在性与环境等待通知留在本类，{@code durable_work} SQL 与调度跃迁全部委托 {@link
 * DurableWorkStore}。
 *
 * <p>每种 target type 一个 Store 实例，共享本事务的连接与数据库时间。claim 仍要求本事务尚未持有 Work 行锁；request / delete 仍要求 owning
 * Thread 已锁定。
 */
@Slf4j
final class PostgresqlWorkStore implements WorkStore {

  private static final int MAX_ORPHAN_CLEANUPS_PER_CLAIM = 64;

  private final PostgresqlHarnessTransaction tx;
  private final PostgresqlDurableWorkJdbc jdbc;
  private final Map<WorkTargetType, DurableWorkStore> stores = new HashMap<>();

  PostgresqlWorkStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
    this.jdbc = new PostgresqlDurableWorkJdbc(tx);
  }

  @Override
  public Optional<Work> find(WorkTarget target) {
    tx.checkOpen();
    return store(target).find(target.id()).map(work -> toWork(target, work));
  }

  /**
   * 按锁阶梯获取单个 Work 的排他行级锁（{@code FOR UPDATE}）。
   *
   * <p>必须遵守 {@code (targetType.ordinal(), targetId)} 升序排序。
   */
  @Override
  public Optional<Work> lock(WorkTarget target) {
    tx.checkOpen();
    tx.requireCanLockWork(target);
    Optional<Work> work = store(target).lock(target.id()).map(row -> toWork(target, row));
    work.ifPresent(ignored -> tx.recordWorkLock(target));
    return work;
  }

  /**
   * 按锁阶梯获取 lease token 匹配的 Work 行排他锁，并用获取锁后的数据库时间校验租约。
   *
   * <p>令牌不匹配时不锁行；令牌匹配但租约已到期时返回空，并保留锁至事务结束。
   */
  @Override
  public Optional<Work> lockOwnedBy(WorkTarget target, UUID leaseToken) {
    tx.checkOpen();
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(leaseToken, "leaseToken");
    tx.requireCanLockWork(target);
    return store(target)
        .lockClaimed(target.id(), leaseToken, () -> tx.recordWorkLock(target))
        .map(row -> toWork(target, row));
  }

  @Override
  public Optional<Work> lockClaimed(ClaimedWork claim) {
    tx.checkOpen();
    Objects.requireNonNull(claim, "claim");
    return lockOwnedBy(claim.target(), claim.leaseToken());
  }

  /** 删除指定 Work。要求必须已持有其属主实体的行级锁。 */
  @Override
  public boolean delete(WorkTarget target) {
    tx.checkOpen();
    Optional<Work> existing = find(target);
    if (existing.isEmpty()) {
      return false;
    }
    requireWorkOwnerLocked(target);
    Optional<Work> locked = lock(target);
    if (locked.isEmpty()) {
      return false;
    }
    if (!store(target).delete(target.id())) {
      return false;
    }
    tx.notifyWorkChanged(target, locked.get().requiredEnvironmentId());
    return true;
  }

  @Override
  public void request(WorkTarget target) {
    request(target, null);
  }

  /**
   * 登记或唤醒指定 Work。
   *
   * <p>必须在已锁定属主 Thread 的事务内调用。委托中央 Store 计算立即 wake：不存在则新建，已存在则提前 due 并递增
   * wakeVersion，已冻结的环境亲和性冲突被拒绝。
   */
  @Override
  public void request(WorkTarget target, EnvironmentId requiredEnvironmentId) {
    tx.checkOpen();
    Objects.requireNonNull(target, "target");
    if (requiredEnvironmentId != null && !target.type().environmentAffinity()) {
      throw new IllegalArgumentException(
          "requiredEnvironmentId must be null for target type " + target.type());
    }
    requireWorkOwnerLocked(target);
    tx.requireCanLockWork(target);
    DurableWork written =
        store(target)
            .request(
                target.id(), requiredEnvironmentId == null ? null : requiredEnvironmentId.value());
    Work work = toWork(target, written);
    tx.recordWorkLock(work.target());
    tx.notifyWorkChanged(target, work.requiredEnvironmentId());
  }

  /**
   * Work claim-only：由中央 Store 以 {@code FOR UPDATE SKIP LOCKED} 与 READY owner 路由围栏选取单条候选并签发租约。
   *
   * <p>本方法在同一持锁事务内核实目标业务主键存在：若业务目标确不存在（孤立 Work），直接安全删除该孤立行并记告警日志，继续尝试认领下一条，避免单条孤立行毒化整条队列；
   * 任何数据库故障原样向上抛出回滚，绝不将查询失败或不可路由行误判为孤立行。
   */
  @Override
  public Optional<ClaimedWork> claimNext(
      WorkTargetType targetType, UUID leaseToken, Duration leaseDuration, UUID nodeInstanceId) {
    tx.checkOpen();
    Objects.requireNonNull(targetType, "targetType");
    MillisecondTime.requireWholeMillisecondDuration(leaseDuration, "leaseDuration");
    tx.requireCanClaimWork();
    DurableWorkStore workStore = store(targetType);
    ServiceableRoutes routes = cachedRoutes(nodeInstanceId);
    for (int cleaned = 0; ; ) {
      Optional<WorkClaim> claimed = workStore.claimNext(leaseToken, leaseDuration, routes);
      if (claimed.isEmpty()) {
        return Optional.empty();
      }
      WorkClaim claim = claimed.get();
      WorkTarget target = new WorkTarget(targetType, claim.targetId());
      if (!targetExists(target)) {
        workStore.delete(claim.targetId());
        log.warn(
            "Deleted orphaned durable_work row while claiming: targetType={}, targetId={}, routeKey={}",
            targetType,
            claim.targetId(),
            claim.routeKey());
        cleaned++;
        if (cleaned >= MAX_ORPHAN_CLEANUPS_PER_CLAIM) {
          tx.notifyChannel(DurableWorkStore.CHANNEL, targetType.value());
          return Optional.empty();
        }
        continue;
      }
      tx.recordWorkLock(target);
      tx.notifyWorkChanged(
          target, claim.routeKey() == null ? null : EnvironmentId.of(claim.routeKey()));
      return Optional.of(toClaimedWork(target, claim));
    }
  }

  /**
   * 延长 claim 的 lease，使其至少覆盖数据库时间加上 {@code leaseDuration}。
   *
   * <p>有效性与新 deadline 都在数据库时间域内计算；已覆盖目标的更长 lease 不会被缩短。
   */
  @Override
  public boolean renew(ClaimedWork claim, Duration leaseDuration) {
    tx.checkOpen();
    Objects.requireNonNull(claim, "claim");
    MillisecondTime.requireWholeMillisecondDuration(leaseDuration, "leaseDuration");
    tx.requireCanLockWork(claim.target());
    boolean renewed = store(claim.target()).renew(toClaim(claim), leaseDuration);
    tx.recordWorkLock(claim.target());
    return renewed;
  }

  /**
   * Final Work Fence：完成工作并校验 wakeVersion。
   *
   * <p>若 claimed wakeVersion 仍为最新，则直接删除该 Work 行；若处理期间有新 wake 请求导致版本递增，则清除租约保留该行
   * 并发送唤醒通知待后续调度；若租约丢失则抛错回滚事务。
   */
  @Override
  public Optional<Work> complete(ClaimedWork claim) {
    tx.checkOpen();
    Objects.requireNonNull(claim, "claim");
    tx.requireCanLockWork(claim.target());
    Optional<DurableWork> next = store(claim.target()).complete(toClaim(claim));
    tx.recordWorkLock(claim.target());
    tx.notifyWorkChanged(claim.target(), claim.requiredEnvironmentId());
    return next.map(work -> toWork(claim.target(), work));
  }

  /**
   * 重排 Work 调度时间：清除租约，并把 availableAt 设为数据库权威时间加上 {@code delay}，保留当前 wakeVersion。
   *
   * <p>{@code delay} 必须是非负整毫秒 Duration（零表示立即）；due 由数据库时间加 delay 计算。
   */
  @Override
  public void reschedule(ClaimedWork claim, Duration delay) {
    tx.checkOpen();
    Objects.requireNonNull(claim, "claim");
    MillisecondTime.requireNonNegativeWholeMillisecondDuration(delay, "delay");
    tx.requireCanLockWork(claim.target());
    store(claim.target()).reschedule(toClaim(claim), delay);
    tx.recordWorkLock(claim.target());
    tx.notifyWorkChanged(claim.target(), claim.requiredEnvironmentId());
  }

  @Override
  public boolean release(ClaimedWork claim) {
    tx.checkOpen();
    Objects.requireNonNull(claim, "claim");
    tx.requireCanLockWork(claim.target());
    boolean released = store(claim.target()).release(toClaim(claim));
    tx.recordWorkLock(claim.target());
    if (released) {
      tx.notifyWorkChanged(claim.target(), claim.requiredEnvironmentId());
    }
    return released;
  }

  @Override
  public void requestAt(WorkTarget target, Instant dueAt) {
    tx.checkOpen();
    requireWorkOwnerLocked(target);
    tx.requireCanLockWork(target);
    var work = toWork(target, store(target).requestAt(target.id(), dueAt));
    tx.recordWorkLock(target);
    tx.notifyWorkChanged(target, work.requiredEnvironmentId());
  }

  @Override
  public Optional<JobWait> findJobWait(Long threadId) {
    tx.checkOpen();
    return tx.queryOne(
        "select turn_start_entry_id, control_id, started_at from harness_job_wait where thread_id = ?",
        (rs, row) ->
            new JobWait(
                rs.getObject(1, Long.class),
                rs.getObject(2, Long.class),
                rs.getTimestamp(3).toInstant()),
        threadId);
  }

  @Override
  public void putJobWait(Long threadId, JobWait wait) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(threadId));
    tx.updateJdbc(
        """
        insert into harness_job_wait (thread_id, turn_start_entry_id, control_id, started_at)
        values (?, ?, ?, ?)
        on conflict (thread_id) do update set turn_start_entry_id = excluded.turn_start_entry_id,
          control_id = excluded.control_id, started_at = excluded.started_at, updated_at = statement_timestamp()
        """,
        threadId,
        wait.turnStartEntryId(),
        wait.controlId(),
        PostgresqlHarnessRows.timestamp(wait.startedAt()));
  }

  private DurableWorkStore store(WorkTarget target) {
    Objects.requireNonNull(target, "target");
    return store(target.type());
  }

  private DurableWorkStore store(WorkTargetType targetType) {
    Objects.requireNonNull(targetType, "targetType");
    return stores.computeIfAbsent(
        targetType, type -> new DurableWorkStore(type.value(), jdbc, tx::notifyChannel));
  }

  private void requireWorkOwnerLocked(WorkTarget target) {
    Long threadId;
    if (WorkTargetType.THREAD.equals(target.type())
        || WorkTargetType.JOB_WAIT.equals(target.type())) {
      threadId =
          tx.threads()
              .find(target.id())
              .orElseThrow(
                  () -> new IllegalArgumentException("work target does not exist: " + target))
              .id();
    } else if (WorkTargetType.TOOL.equals(target.type())) {
      ToolInvocation tool =
          tx.tools()
              .find(target.id())
              .orElseThrow(
                  () -> new IllegalArgumentException("work target does not exist: " + target));
      threadId = tool.threadId();
    } else if (WorkTargetType.JOB.equals(target.type())) {
      threadId = tx.shellJobs().find(target.id()).orElseThrow().threadId();
    } else {
      threadId =
          tx.driverWorkStorage(target.type())
              .workOwner(target.id())
              .orElseThrow(
                  () -> new IllegalArgumentException("work target does not exist: " + target));
    }
    tx.requireLocked(LockKey.thread(threadId));
  }

  private ServiceableRoutes cachedRoutes(UUID nodeInstanceId) {
    EnvironmentWorkRoutes delegate = new EnvironmentWorkRoutes(jdbc, nodeInstanceId);
    return new ServiceableRoutes() {
      private Long[] cached;

      @Override
      public Long[] find() {
        if (cached == null) {
          cached = delegate.find();
        }
        return cached;
      }
    };
  }

  private boolean targetExists(WorkTarget target) {
    if (WorkTargetType.THREAD.equals(target.type())
        || WorkTargetType.JOB_WAIT.equals(target.type())) {
      return tx.queryExists(
          "select exists (select 1 from harness_thread where id = ?)", target.id());
    }
    if (WorkTargetType.TOOL.equals(target.type())) {
      return tx.queryExists(
          "select exists (select 1 from harness_tool_invocation where id = ?)", target.id());
    }
    if (WorkTargetType.JOB.equals(target.type())) {
      return tx.queryExists(
          "select exists (select 1 from harness_shell_job where id = ?)", target.id());
    }
    return tx.driverWorkStorage(target.type()).workTargetExists(target.id());
  }

  private static Work toWork(WorkTarget target, DurableWork work) {
    return Work.from(target, work.state());
  }

  private static ClaimedWork toClaimedWork(WorkTarget target, WorkClaim claim) {
    return new ClaimedWork(
        target,
        claim.claimedWakeVersion(),
        claim.leaseToken(),
        claim.leaseUntil(),
        claim.routeKey() == null ? null : EnvironmentId.of(claim.routeKey()));
  }

  private static WorkClaim toClaim(ClaimedWork claim) {
    return new WorkClaim(
        claim.target().id(),
        claim.claimedWakeVersion(),
        claim.leaseToken(),
        claim.leaseUntil(),
        claim.requiredEnvironmentId() == null ? null : claim.requiredEnvironmentId().value());
  }
}
