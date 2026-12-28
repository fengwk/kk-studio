package fun.fengwk.kkstudio.harness.runtime.execution;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.UnconfirmedExecution;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 用户显式放弃一次执行代次退出确认的事务主体。
 *
 * <p>锁序为执行树 → Thread；放弃是独立事实，不冒充物理退出，也不取消任何执行。状态判断顺序固定为：目标 Thread 存在 → 执行事实存在 → 事实属于该 Thread → 已放弃
 * / 已确认即 replay → Thread 必须 STOPPED → expectedVersion 匹配 → 落账并推进祖先结算。
 */
public final class ExecutionExitAbandonment {

  private final HarnessStore store;
  private final Supplier<DriverRegistry> drivers;

  public ExecutionExitAbandonment(HarnessStore store, Supplier<DriverRegistry> drivers) {
    this.drivers = Objects.requireNonNull(drivers);
    this.store = Objects.requireNonNull(store, "store");
  }

  /** Immutable authorization basis; the platform must requalify it before entering Harness. */
  public record Target(UUID rootThreadId, UUID turnStartEntryId, TurnIdentity identity) {}

  public Optional<Target> findTarget(UUID threadId, UUID executionId) {
    return store.readSnapshot(
        tx ->
            tx.threads()
                .find(threadId)
                .flatMap(
                    thread ->
                        tx.exits()
                            .find(executionId)
                            .filter(exit -> exit.threadId().equals(threadId))
                            .flatMap(exit -> target(tx, thread, exit))));
  }

  private static Optional<Target> target(
      HarnessStore.Transaction tx, ThreadState thread, ExecutionExitFact exit) {
    if (exit.turnStartEntryId() == null) {
      return Optional.empty();
    }
    return tx.entries()
        .find(exit.turnStartEntryId())
        .flatMap(
            entry -> {
              if (!entry.sessionId().equals(thread.sessionId())
                  || !(entry.payload() instanceof HistoryStartPayload start)
                  || !thread.id().equals(start.ownerThreadId())
                  || start.identity() == null) {
                return Optional.empty();
              }
              return Optional.of(new Target(thread.rootThreadId(), entry.id(), start.identity()));
            });
  }

  /**
   * Projects the same immutable ownership used by abandonment, without exposing authorization
   * facts.
   */
  public static UnconfirmedExecution summarize(
      HarnessStore.Transaction tx, ThreadState thread, ExecutionExitFact exit) {
    TurnIdentity identity = target(tx, thread, exit).map(Target::identity).orElse(null);
    return new UnconfirmedExecution(
        exit.executionId(),
        exit.kind(),
        exit.registeredAt(),
        identity == null ? null : identity.turnId(),
        identity == null ? null : identity.actorId(),
        thread.version());
  }

  /** 执行一次放弃；原 Actor 与精确目标在锁内重验，重放也不能绕过。 */
  public void abandon(
      UUID threadId, UUID executionId, UUID actorId, Target authorized, long expectedVersion) {
    store.transaction(
        tx -> {
          ExecutionExitLedger.lockAncestorChain(tx, threadId);
          ThreadState thread = tx.threads().lock(threadId).orElse(null);
          if (thread == null) {
            throw DomainException.notFound("thread", "thread " + threadId + " does not exist");
          }
          ExecutionExitFact stored = tx.exits().find(executionId).orElse(null);
          if (stored == null) {
            throw DomainException.notFound(
                "execution", "execution " + executionId + " does not exist");
          }
          if (!stored.threadId().equals(threadId)) {
            throw conflict(
                HarnessConflictReason.EXIT_ABANDON_NOT_APPLICABLE,
                "execution " + executionId + " does not belong to thread " + threadId);
          }
          Target actual = target(tx, thread, stored).orElse(null);
          if (actual == null
              || !actual.identity().actorId().equals(actorId)
              || !actual.equals(authorized)) {
            throw DomainException.notFound("execution", "Execution authorization is unavailable");
          }
          if (stored.state() == ExecutionExitState.ABANDONED || stored.state().confirmed()) {
            return null;
          }
          if (!thread.executionControl().isStopped()) {
            throw conflict(
                HarnessConflictReason.EXIT_ABANDON_NOT_APPLICABLE,
                "thread " + threadId + " must be STOPPED before an exit can be abandoned");
          }
          if (thread.version() != expectedVersion) {
            throw conflict(
                HarnessConflictReason.STALE_VERSION,
                "thread "
                    + threadId
                    + " version is "
                    + thread.version()
                    + ", expected "
                    + expectedVersion);
          }
          ExecutionExitLedger.Confirmation confirmation =
              ExecutionExitLedger.abandon(tx, stored, tx.now())
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "execution " + executionId + " remains unconfirmed"));
          ExecutionExitLedger.advanceAfterConfirmation(tx, threadId, confirmation, drivers.get());
          return null;
        });
  }

  private static DomainException conflict(HarnessConflictReason reason, String message) {
    return DomainException.conflict(reason.name(), message);
  }
}
