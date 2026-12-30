package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Work 调度原语的事务内视图。
 *
 * <p>Work 的最外层锁级位于 Tool 之后；业务事务必须先锁 owning Thread，dispatcher claim / heartbeat 除外。时间统一取事务权威时钟。
 */
public interface WorkStore {

  /** 按 target 读取 Work。 */
  Optional<Work> find(WorkTarget target);

  /** 锁定 Work 行；不存在返回空且不产生锁。 */
  Optional<Work> lock(WorkTarget target);

  /**
   * 按 target 和 lease token 锁定 Work 行，用锁后时间校验租约。
   *
   * <p>行不存在或令牌不匹配时返回空且不锁行；令牌匹配但租约已过期时返回空，并保留行锁至事务结束。
   */
  Optional<Work> lockOwnedBy(WorkTarget target, UUID leaseToken);

  /** 按 {@link #lockOwnedBy(WorkTarget, UUID)} 锁定 claim 对应的 Work。 */
  Optional<Work> lockClaimed(ClaimedWork claim);

  /** 强制锁定并删除 Work 行，返回是否存在；要求 owning Thread 已锁定。 */
  boolean delete(WorkTarget target);

  /** 请求一次立即可处理的 wake；要求 owning Thread 已锁定。 */
  void request(WorkTarget target);

  /** 请求一次 wake；仅当目标类型声明 {@code environmentAffinity()} 时可指定所需环境。 */
  void request(WorkTarget target, EnvironmentId requiredEnvironmentId);

  /** First scheduled wake, or an earlier deadline for an existing wake; owning Thread locked. */
  void requestAt(WorkTarget target, Instant dueAt);

  record JobWait(Long turnStartEntryId, Long controlId, Instant startedAt) {}

  Optional<JobWait> findJobWait(Long threadId);

  /** Store the reservation snapshot while holding the owning Thread lock. */
  void putJobWait(Long threadId, JobWait wait);

  /** 领取下一个满足环境亲和性的 due Work。 */
  Optional<ClaimedWork> claimNext(
      WorkTargetType targetType, UUID leaseToken, Duration leaseDuration, UUID nodeInstanceId);

  /** 延长 claim lease，返回是否实际延长。 */
  boolean renew(ClaimedWork claim, Duration leaseDuration);

  /** 完成 claim；返回空表示删除匹配当前 wake 的行。 */
  Optional<Work> complete(ClaimedWork claim);

  /** 释放 claim lease，使 Work 立即可被认领；失权时返回 false。 */
  boolean release(ClaimedWork claim);

  /** 重排 claim 的 Work 到权威时间加延迟。 */
  void reschedule(ClaimedWork claim, Duration delay);
}
