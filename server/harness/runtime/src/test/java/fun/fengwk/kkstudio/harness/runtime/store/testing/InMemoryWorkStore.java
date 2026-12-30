package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.common.work.WorkState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Work 调度原语：claim / renew / complete / reschedule 内部先锁定目标行，request 与删除要求 owning Thread 已锁定。
 *
 * <p>{@code claimNext} 必须是本事务第一个 Work 行锁；同层多行 Work 按 {@code (type, id)} 升序。frozen {@code
 * requiredEnvironmentId} 只允许出现在 TOOL Work 上，是否可 claim 由路由谓词判定。线程与 driver row 的 owner 关联用于 反查 Work
 * 所属 Thread。
 */
final class InMemoryWorkStore implements WorkStore {

  private final InMemoryHarnessTransaction tx;
  private final InMemoryState state;

  InMemoryWorkStore(InMemoryHarnessTransaction tx) {
    this.tx = tx;
    this.state = tx.state();
  }

  @Override
  public Optional<Work> find(WorkTarget target) {
    tx.checkOpen();
    Objects.requireNonNull(target, "target");
    return Optional.ofNullable(state.works.get(target));
  }

  @Override
  public Optional<Work> lock(WorkTarget target) {
    tx.checkOpen();
    Objects.requireNonNull(target, "target");
    tx.locks().requireCanLockWork(target);
    Work work = state.works.get(target);
    if (work != null) {
      tx.locks().recordWorkLock(target);
    }
    return Optional.ofNullable(work);
  }

  @Override
  public Optional<Work> lockOwnedBy(WorkTarget target, UUID leaseToken) {
    tx.checkOpen();
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(leaseToken, "leaseToken");
    tx.locks().requireCanLockWork(target);
    Work work = state.works.get(target);
    if (work == null || !leaseToken.equals(work.leaseToken())) {
      return Optional.empty();
    }
    tx.locks().recordWorkLock(target);
    Instant now = tx.now();
    if (work.leaseUntil() == null || !work.leaseUntil().isAfter(now)) {
      return Optional.empty();
    }
    return Optional.of(work);
  }

  @Override
  public Optional<Work> lockClaimed(ClaimedWork claim) {
    tx.checkOpen();
    Objects.requireNonNull(claim, "claim");
    return lockOwnedBy(claim.target(), claim.leaseToken());
  }

  @Override
  public boolean delete(WorkTarget target) {
    tx.checkOpen();
    Objects.requireNonNull(target, "target");
    if (!state.works.containsKey(target)) {
      return false;
    }
    requireWorkOwnerLocked(target);
    tx.locks().requireCanLockWork(target);
    state.works.remove(target);
    tx.locks().recordWorkLock(target);
    return true;
  }

  @Override
  public void request(WorkTarget target) {
    request(target, null);
  }

  @Override
  public void request(WorkTarget target, EnvironmentId requiredEnvironmentId) {
    requestAt(target, requiredEnvironmentId, tx.now());
  }

  @Override
  public void requestAt(WorkTarget target, Instant dueAt) {
    requestAt(target, null, dueAt);
  }

  private void requestAt(WorkTarget target, EnvironmentId requiredEnvironmentId, Instant now) {
    tx.checkOpen();
    Objects.requireNonNull(target, "target");
    if (requiredEnvironmentId != null && !target.type().environmentAffinity()) {
      throw new IllegalArgumentException(
          "requiredEnvironmentId must be null for target type " + target.type());
    }
    requireWorkOwnerLocked(target);
    tx.locks().requireCanLockWork(target);
    Work existing = state.works.get(target);
    Work next =
        existing == null
            ? Work.from(
                target,
                WorkState.initial(
                    now, requiredEnvironmentId == null ? null : requiredEnvironmentId.value()))
            : Work.from(
                target,
                stateOf(existing)
                    .request(
                        now, requiredEnvironmentId == null ? null : requiredEnvironmentId.value()));
    state.works.put(target, next);
    tx.locks().recordWorkLock(target);
  }

  @Override
  public Optional<JobWait> findJobWait(UUID threadId) {
    return Optional.ofNullable(state.jobWaits.get(threadId));
  }

  @Override
  public void putJobWait(UUID threadId, JobWait wait) {
    tx.locks().requireLocked(InMemoryHarnessLocks.LockKey.thread(threadId));
    state.jobWaits.put(threadId, wait);
  }

  private void requireWorkOwnerLocked(WorkTarget target) {
    UUID threadId;
    if (WorkTargetType.THREAD.equals(target.type())
        || WorkTargetType.JOB_WAIT.equals(target.type())) {
      if (!state.threads.containsKey(target.id())) {
        throw new IllegalArgumentException("work target does not exist: " + target);
      }
      threadId = target.id();
    } else if (WorkTargetType.TOOL.equals(target.type())) {
      ToolInvocation tool = state.toolInvocations.get(target.id());
      if (tool == null) {
        throw new IllegalArgumentException("work target does not exist: " + target);
      }
      threadId = tool.threadId();
    } else if (WorkTargetType.JOB.equals(target.type())) {
      threadId = tx.shellJobs().find(target.id()).orElseThrow().threadId();
    } else {
      UUID ownerThreadId = state.driverRowOwners.get(target.id());
      if (!state.driverRows.containsKey(target.id()) || ownerThreadId == null) {
        throw new IllegalArgumentException("work target does not exist: " + target);
      }
      threadId = ownerThreadId;
    }
    tx.locks().requireLocked(InMemoryHarnessLocks.LockKey.thread(threadId));
  }

  private void requireTargetExists(WorkTarget target) {
    boolean exists;
    if (WorkTargetType.THREAD.equals(target.type())
        || WorkTargetType.JOB_WAIT.equals(target.type())) {
      exists = state.threads.containsKey(target.id());
    } else if (WorkTargetType.TOOL.equals(target.type())) {
      exists = state.toolInvocations.containsKey(target.id());
    } else if (WorkTargetType.JOB.equals(target.type())) {
      exists = tx.shellJobs().find(target.id()).isPresent();
    } else {
      exists = state.driverRows.containsKey(target.id());
    }
    if (!exists) {
      throw new IllegalArgumentException("work target does not exist: " + target);
    }
  }

  @Override
  public Optional<ClaimedWork> claimNext(
      WorkTargetType targetType, UUID leaseToken, Duration leaseDuration, UUID nodeInstanceId) {
    tx.checkOpen();
    Instant now = tx.now();
    Objects.requireNonNull(targetType, "targetType");
    Objects.requireNonNull(leaseToken, "leaseToken");
    MillisecondTime.requireWholeMillisecondDuration(leaseDuration, "leaseDuration");
    Instant leaseUntil = now.plus(leaseDuration);
    tx.locks().requireCanClaimWork();
    List<Work> due =
        state.works.values().stream()
            .filter(work -> work.target().type().equals(targetType))
            .filter(work -> !work.availableAt().isAfter(now))
            .filter(work -> work.leaseToken() == null || !work.leaseUntil().isAfter(now))
            .filter(
                work ->
                    work.requiredEnvironmentId() == null
                        || tx.isRouteReady(nodeInstanceId, work.requiredEnvironmentId(), now))
            .sorted(
                Comparator.comparing(Work::availableAt)
                    .thenComparing(work -> work.target().id(), UuidOrder.COMPARATOR))
            .toList();
    if (due.isEmpty()) {
      return Optional.empty();
    }
    Work candidate = due.get(0);
    requireTargetExists(candidate.target());
    Work claimed =
        Work.from(candidate.target(), stateOf(candidate).claim(now, leaseToken, leaseUntil));
    tx.locks().requireCanLockWork(claimed.target());
    state.works.put(claimed.target(), claimed);
    tx.locks().recordWorkLock(claimed.target());
    return Optional.of(
        new ClaimedWork(
            claimed.target(),
            claimed.wakeVersion(),
            claimed.leaseToken(),
            claimed.leaseUntil(),
            claimed.requiredEnvironmentId()));
  }

  @Override
  public boolean renew(ClaimedWork claim, Duration leaseDuration) {
    tx.checkOpen();
    Instant now = tx.now();
    Objects.requireNonNull(claim, "claim");
    MillisecondTime.requireWholeMillisecondDuration(leaseDuration, "leaseDuration");
    Work work = lockedWork(claim.target());
    stateOf(work).requireActiveLease(claim.leaseToken(), now);
    Instant target = now.plus(leaseDuration);
    if (!target.isAfter(work.leaseUntil())) {
      // 现有 lease 已覆盖目标 margin：保持不变，避免把更长的 lease 缩短。
      return false;
    }
    Work renewed = Work.from(work.target(), stateOf(work).renew(claim.leaseToken(), now, target));
    state.works.put(renewed.target(), renewed);
    return true;
  }

  @Override
  public Optional<Work> complete(ClaimedWork claim) {
    tx.checkOpen();
    Instant now = tx.now();
    Objects.requireNonNull(claim, "claim");
    Work work = state.works.get(claim.target());
    if (work == null) {
      // 行不存在意味着没有可验证的 lease：completed 的 ownership 已丢失，不能幂等吞掉终态。
      throw new IllegalStateException(
          "work does not exist for target " + claim.target() + " (lost ownership)");
    }
    tx.locks().requireCanLockWork(claim.target());
    tx.locks().recordWorkLock(claim.target());
    Optional<Work> next =
        stateOf(work)
            .complete(claim.leaseToken(), claim.claimedWakeVersion(), now)
            .map(nextState -> Work.from(work.target(), nextState));
    if (next.isEmpty()) {
      state.works.remove(claim.target());
    } else {
      state.works.put(claim.target(), next.get());
    }
    return next;
  }

  @Override
  public boolean release(ClaimedWork claim) {
    tx.checkOpen();
    Instant now = tx.now();
    Objects.requireNonNull(claim, "claim");
    tx.locks().requireCanLockWork(claim.target());
    Work work = state.works.get(claim.target());
    if (work == null
        || !claim.leaseToken().equals(work.leaseToken())
        || work.leaseUntil() == null
        || !work.leaseUntil().isAfter(now)) {
      return false;
    }
    tx.locks().recordWorkLock(claim.target());
    Work released = Work.from(work.target(), stateOf(work).release(claim.leaseToken(), now));
    state.works.put(released.target(), released);
    return true;
  }

  @Override
  public void reschedule(ClaimedWork claim, Duration delay) {
    tx.checkOpen();
    Instant now = tx.now();
    Objects.requireNonNull(claim, "claim");
    MillisecondTime.requireNonNegativeWholeMillisecondDuration(delay, "delay");
    Work work = lockedWork(claim.target());
    Work next =
        Work.from(
            work.target(),
            stateOf(work)
                .reschedule(claim.leaseToken(), claim.claimedWakeVersion(), now, now.plus(delay)));
    state.works.put(next.target(), next);
  }

  private Work lockedWork(WorkTarget target) {
    tx.locks().requireCanLockWork(target);
    tx.locks().recordWorkLock(target);
    Work work = state.works.get(target);
    if (work == null) {
      throw new IllegalStateException("work does not exist for target " + target);
    }
    return work;
  }

  private static WorkState stateOf(Work work) {
    return new WorkState(
        work.availableAt(),
        work.wakeVersion(),
        work.leaseToken(),
        work.leaseUntil(),
        work.requiredEnvironmentId() == null ? null : work.requiredEnvironmentId().value());
  }
}
