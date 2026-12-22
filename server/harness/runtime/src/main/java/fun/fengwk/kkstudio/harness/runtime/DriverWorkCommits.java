package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** 绑定 Driver 与已认领 Work 的短事务。不开放公共 Store、head 更新或任意 Work 写入。 */
public final class DriverWorkCommits {
  private final HarnessStore store;
  private final String driverId;
  private final WorkTargetType workType;

  public DriverWorkCommits(HarnessStore store, String driverId, WorkTargetType workType) {
    this.store = Objects.requireNonNull(store);
    this.driverId = Objects.requireNonNull(driverId);
    this.workType = Objects.requireNonNull(workType);
    if (workType.equals(WorkTargetType.THREAD)
        || workType.equals(WorkTargetType.TOOL)
        || workType.equals(WorkTargetType.JOB)) {
      throw new IllegalArgumentException("Driver cannot commit core Work types");
    }
  }

  public <T> T transaction(ClaimedWork claim, Function<Commit, T> action) {
    if (!workType.equals(claim.target().type())) {
      throw new IllegalArgumentException("Unexpected Driver Work type");
    }
    return store.transaction(tx -> action.apply(new Commit(tx, driverId, claim)));
  }

  public static final class Commit implements DriverStorage {
    private final HarnessStore.Transaction tx;
    private final String driverId;
    private final ClaimedWork claim;
    private ThreadState thread;
    private boolean owned;

    private Commit(HarnessStore.Transaction tx, String driverId, ClaimedWork claim) {
      this.tx = tx;
      this.driverId = driverId;
      this.claim = claim;
    }

    public Instant now() {
      return tx.now();
    }

    @Override
    public <T> T privateStorage(Class<T> type) {
      return tx.driverStorage(driverId, type);
    }

    public Optional<ThreadState> lockThread(UUID id) {
      if (thread != null && !thread.id().equals(id)) {
        throw new IllegalStateException("Driver Work commit can lock only one Thread");
      }
      var found = tx.threads().lock(id);
      thread = found.orElse(null);
      return found;
    }

    public Optional<Entry> findEntry(UUID id) {
      return tx.entries().find(id);
    }

    public EntryPath loadPath(UUID head) {
      return tx.entries().loadPath(head);
    }

    public boolean isOwnerSettledJoin() {
      return tx.joins().loadIncomplete(requireThread().id()).stream()
          .anyMatch(join -> join.delivery() == JoinDelivery.SETTLE_OWNER_TURN);
    }

    public boolean lockClaim() {
      owned = tx.work().lockClaimed(claim).isPresent();
      return owned;
    }

    /** THREAD wake must precede the MODEL lock; a failed fence rolls the wake back. */
    public void lockClaimForCompletion(boolean wakeThread) {
      if (wakeThread) {
        tx.work().request(new WorkTarget(WorkTargetType.THREAD, requireThread().id()));
      }
      if (!lockClaim()) {
        throw new ClaimLostSignal();
      }
    }

    public void touchThread() {
      requireOwned();
      thread = requireThread().touchVersion(now());
      tx.threads().update(thread);
    }

    public void renew(Duration duration) {
      requireOwned();
      tx.work().renew(claim, duration);
    }

    public void complete() {
      requireOwned();
      tx.work().complete(claim);
      owned = false;
    }

    public void reschedule(Duration delay) {
      requireOwned();
      tx.work().reschedule(claim, delay);
      owned = false;
    }

    public ExecutionExitFact registerExecution(
        UUID executionId, int attempt, UUID turnStartEntryId) {
      requireOwned();
      return ExecutionExitLedger.register(
          tx,
          executionId,
          requireThread().id(),
          claim.target().id(),
          attempt,
          claim.leaseToken(),
          ExecutionExitKind.DRIVER,
          null,
          null,
          turnStartEntryId);
    }

    private ThreadState requireThread() {
      if (thread == null) {
        throw new IllegalStateException("Driver Work commit requires a locked Thread");
      }
      return thread;
    }

    private void requireOwned() {
      if (!owned) {
        throw new IllegalStateException("Driver Work commit requires a locked claim");
      }
    }
  }
}
